package com.mobilemoney.gateway.reconciliation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.accounting.AccountingCheckResults;
import com.mobilemoney.gateway.accounting.CardReconciliation;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settings.PlatformSettings;

/**
 * Daily (UTC) summary of payments, plus anything that needs a human to look at it. Without provider
 * settlement statements this compares the gateway with itself (statuses, accounting entries, audit trail); a statement
 * import can be added as another issue list later.
 */
@Service
public class ReconciliationReportService {

    private static final int MAX_ISSUES = 200;

    public record Totals(String provider, String environment, String status, long count, long amount) {}

    public record Issue(UUID paymentId, UUID merchantId, String provider, String environment, String status,
                        long amount, String providerStatus, Instant createdAt, Instant at) {}

    /**
     * @param overduePending   unresolved and past the timeout: the reconciliation job is not keeping up
     * @param lateResults      EXPIRED payments that later got a final result (the merchant got two webhooks)
     * @param missingAccountingEntries successful LIVE payments that should be booked (aggregator, or direct with a
     *                         fee) but have no accounting entry
     * @param successfulWithoutProviderTransactionId successful real payments without the provider's id
     * @param accounting       gateway ↔ Fineract: the stored check for this day, and (live, whatever the day) bookings
     *                         that are stuck and days never booked
     * @param cards            card money (live, whatever the day): settlement lines that do not match, payments not
     *                         settled, releases left half-way, journal entries stuck, and the processor's balance
     * @param statements       MTN and Airtel statements (live): lines that are not our payments, payments missing
     *                         from a statement of their day, and each wallet's balance
     */
    public record Report(LocalDate date, long totalPayments, List<Totals> totals, List<Issue> overduePending,
                         List<Issue> lateResults, List<Issue> missingAccountingEntries,
                         List<Issue> successfulWithoutProviderTransactionId, Accounting accounting,
                         CardReconciliation.Cards cards, StatementReconciliation.Statements statements) {
        public int issueCount() {
            return overduePending.size() + missingAccountingEntries.size()
                    + successfulWithoutProviderTransactionId.size() + accounting.issueCount() + cards.issueCount()
                    + statements.issueCount();
        }
    }

    /**
     * @param enabled       false when this gateway has no Fineract: nothing else is filled in
     * @param check         the day's stored check, null when it has not run (it runs at 01:00 for the day before)
     * @param stuckBookings DEAD, or PENDING for more than {@link #STUCK_AFTER}
     * @param openDays      payments of a day that is over but never booked
     */
    public record Accounting(boolean enabled, AccountingCheckResults.CheckRun check,
                             List<AccountingCheckResults.BookingIssue> stuckBookings,
                             List<AccountingCheckResults.OpenDay> openDays) {
        static Accounting disabled() {
            return new Accounting(false, null, List.of(), List.of());
        }

        public int issueCount() {
            int fromCheck = check == null ? 0 : check.issues().size() + (check.error() == null ? 0 : 1);
            return fromCheck + stuckBookings.size() + openDays.size();
        }
    }

    static final Duration STUCK_AFTER = Duration.ofHours(2);
    /** A day is booked a few minutes after midnight; one not booked an hour later is late. */
    private static final Duration OPEN_DAY_AFTER = Duration.ofHours(1);

    private static final String ISSUE_COLUMNS = """
            p.id, p.merchant_id, p.provider, p.environment, p.status, p.amount, p.provider_status, p.created_at
            """;

    private final JdbcClient jdbc;
    private final GatewayProperties props;
    private final AccountingCheckResults checks;
    private final Clock clock;
    private final PlatformSettings settings;
    private final CardReconciliation cardReconciliation;
    private final StatementReconciliation statementReconciliation;

    private final BookedPayments booked;

    public ReconciliationReportService(JdbcClient jdbc, GatewayProperties props, AccountingCheckResults checks,
                                       Clock clock, PlatformSettings settings, CardReconciliation cardReconciliation,
                                       StatementReconciliation statementReconciliation,
                                       BookedPayments booked) {
        this.booked = booked;
        this.cardReconciliation = cardReconciliation;
        this.statementReconciliation = statementReconciliation;
        this.settings = settings;
        this.jdbc = jdbc;
        this.checks = checks;
        this.props = props;
        this.clock = clock;
    }

    public Report forDay(LocalDate date) {
        Timestamp from = Timestamp.from(date.atStartOfDay(ZoneOffset.UTC).toInstant());
        Timestamp to = Timestamp.from(date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());

        List<Totals> totals = jdbc.sql("""
                        select provider, environment, status, count(*) as n, coalesce(sum(amount), 0) as amount
                        from payments where created_at >= :from and created_at < :to
                        group by provider, environment, status order by provider, environment, status
                        """)
                .param("from", from).param("to", to)
                .query((rs, i) -> new Totals(rs.getString("provider"), rs.getString("environment"),
                        rs.getString("status"), rs.getLong("n"), rs.getLong("amount")))
                .list();
        long total = totals.stream().mapToLong(Totals::count).sum();

        // Grace on top of the timeout: one or two job runs may legitimately be in flight.
        Duration grace = props.reconciliation().interval().multipliedBy(2);
        Instant overdueBefore = clock.instant().minus(props.payments().pendingTimeout()).minus(grace);
        // Card payments are given longer before they expire.
        Instant cardOverdueBefore = clock.instant().minus(settings.cardPendingTimeout()).minus(grace);
        List<Issue> overdue = jdbc.sql("select " + ISSUE_COLUMNS + ", p.updated_at as at from payments p "
                        + "where p.status in ('CREATED', 'PENDING') and p.created_at < "
                        + "case when p.method = 'CARD' then cast(:cardBefore as timestamptz) "
                        + "else cast(:before as timestamptz) end "
                        + "order by p.created_at limit " + MAX_ISSUES)
                .param("before", Timestamp.from(overdueBefore))
                .param("cardBefore", Timestamp.from(cardOverdueBefore))
                .query(ReconciliationReportService::issue).list();

        List<Issue> late = jdbc.sql("select " + ISSUE_COLUMNS + ", e.created_at as at from payment_events e "
                        + "join payments p on p.id = e.payment_id "
                        + "where e.type = 'STATE_CHANGE' and e.from_status = 'EXPIRED' "
                        + "and e.created_at >= :from and e.created_at < :to order by e.created_at limit " + MAX_ISSUES)
                .param("from", from).param("to", to)
                .query(ReconciliationReportService::issue).list();

        List<Issue> missingCredits = jdbc.sql("select " + ISSUE_COLUMNS + ", p.completed_at as at from payments p "
                        + "where p.status = 'SUCCESSFUL' and " + booked.sql("p") + " "
                        + "and p.completed_at >= :from and p.completed_at < :to "
                        + "and (p.account_mode = 'AGGREGATOR' or coalesce(p.fee_amount, 0) + coalesce(p.vat_amount, 0) > 0) "
                        + "and not exists (select 1 from accounting_entries e where e.payment_id = p.id) "
                        + "order by p.completed_at limit " + MAX_ISSUES)
                .param("from", from).param("to", to)
                .query(ReconciliationReportService::issue).list();

        List<Issue> noProviderId = jdbc.sql("select " + ISSUE_COLUMNS + ", p.completed_at as at from payments p "
                        + "where p.status = 'SUCCESSFUL' and not p.simulated and p.provider_transaction_id is null "
                        + "and p.completed_at >= :from and p.completed_at < :to "
                        + "order by p.completed_at limit " + MAX_ISSUES)
                .param("from", from).param("to", to)
                .query(ReconciliationReportService::issue).list();

        return new Report(date, total, totals, overdue, late, missingCredits, noProviderId, accounting(date),
                cardReconciliation.now(), statementReconciliation.now());
    }

    private Accounting accounting(LocalDate date) {
        GatewayProperties.Fineract f = props.fineract();
        if (f == null || !f.enabled()) {
            return Accounting.disabled();
        }
        ZoneId zone = f.tenantZone() == null ? ZoneId.of("Africa/Kampala") : f.tenantZone();
        Instant now = clock.instant();
        return new Accounting(true, checks.forDate(date).orElse(null), checks.stuckBookings(now.minus(STUCK_AFTER)),
                checks.openDays(now.minus(OPEN_DAY_AFTER).atZone(zone).toLocalDate()));
    }

    private static Issue issue(ResultSet rs, int i) throws SQLException {
        Timestamp at = rs.getTimestamp("at");
        return new Issue(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                rs.getString("provider"), rs.getString("environment"), rs.getString("status"), rs.getLong("amount"),
                rs.getString("provider_status"), rs.getTimestamp("created_at").toInstant(),
                at == null ? null : at.toInstant());
    }
}
