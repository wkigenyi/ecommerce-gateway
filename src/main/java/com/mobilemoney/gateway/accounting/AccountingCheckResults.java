package com.mobilemoney.gateway.accounting;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;

/**
 * Results of the gateway ↔ Fineract checks ({@link AccountingCheck}), and the checks that need only the gateway's
 * own tables (bookings stuck or DEAD, days never closed). Read by the reconciliation report.
 */
@Service
public class AccountingCheckResults {

    private static final int MAX_DETAIL = 500;
    private static final int MAX_LISTED = 200;

    public enum IssueKind {
        /** The booking is POSTED here but Fineract has no such transaction. */
        MISSING_IN_FINERACT,
        /** Fineract's transaction has another amount than the booking. */
        AMOUNT_MISMATCH,
        /** Fineract's transaction was reversed (undone) there. */
        REVERSED_IN_FINERACT,
        /** The booking's totals are not the sum of its payments. */
        TOTALS_MISMATCH,
        /** The Fineract balance is not what the gateway posted (e.g. something booked by hand). */
        BALANCE_MISMATCH,
        /** A POSTED booking whose merchant account is not OPEN here. */
        NO_ACCOUNT
    }

    /** {@code error}: the run stopped early, so it checked less than it should have. */
    public record CheckRun(LocalDate date, Instant startedAt, Instant finishedAt, int bookingsChecked,
                           int accountsChecked, String error, List<CheckIssue> issues) {}

    public record CheckIssue(IssueKind kind, UUID merchantId, SavingsProduct product, String bookingKey,
                             Long expected, Long actual, String detail) {}

    /** A booking that is not getting into Fineract: DEAD, or PENDING for too long. */
    public record BookingIssue(String key, UUID merchantId, SavingsProduct product, LocalDate valueDate,
                               AccountingBookings.Status status, int attempts, String lastError, Instant createdAt) {}

    /** Payments of a day that is over but was never turned into a booking (the booking job is not running). */
    public record OpenDay(UUID merchantId, SavingsProduct product, LocalDate valueDate, long payments) {}

    private final JdbcClient jdbc;
    private final Clock clock;

    public AccountingCheckResults(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    // --- runs ---

    /** Starts the run for {@code date}, replacing an earlier one. */
    @Transactional
    public long startRun(LocalDate date) {
        jdbc.sql("delete from accounting_check_runs where check_date = :d").param("d", Date.valueOf(date)).update();
        return jdbc.sql("insert into accounting_check_runs (check_date, started_at) values (:d, :now) returning id")
                .param("d", Date.valueOf(date))
                .param("now", Timestamp.from(clock.instant()))
                .query(Long.class).single();
    }

    @Transactional
    public void addIssue(long runId, IssueKind kind, UUID merchantId, SavingsProduct product, String bookingKey,
                         Long expected, Long actual, String detail) {
        jdbc.sql("""
                        insert into accounting_check_issues (run_id, kind, merchant_id, product, booking_key,
                                                             expected, actual, detail)
                        values (:run, :kind, :m, :product, :key, :expected, :actual, :detail)
                        """)
                .param("run", runId).param("kind", kind.name()).param("m", merchantId)
                .param("product", product == null ? null : product.name()).param("key", bookingKey)
                .param("expected", expected).param("actual", actual)
                .param("detail", detail.length() <= MAX_DETAIL ? detail : detail.substring(0, MAX_DETAIL))
                .update();
    }

    @Transactional
    public void finishRun(long runId, int bookingsChecked, int accountsChecked, String error) {
        jdbc.sql("""
                        update accounting_check_runs
                        set finished_at = :now, bookings_checked = :b, accounts_checked = :a, error = :error
                        where id = :id
                        """)
                .param("now", Timestamp.from(clock.instant())).param("b", bookingsChecked)
                .param("a", accountsChecked)
                .param("error", error == null || error.length() <= MAX_DETAIL ? error : error.substring(0, MAX_DETAIL))
                .param("id", runId)
                .update();
    }

    @Transactional(readOnly = true)
    public Optional<CheckRun> forDate(LocalDate date) {
        return jdbc.sql("select * from accounting_check_runs where check_date = :d")
                .param("d", Date.valueOf(date))
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    Timestamp finished = rs.getTimestamp("finished_at");
                    return new CheckRun(rs.getDate("check_date").toLocalDate(),
                            rs.getTimestamp("started_at").toInstant(), finished == null ? null : finished.toInstant(),
                            rs.getInt("bookings_checked"), rs.getInt("accounts_checked"), rs.getString("error"),
                            issues(id));
                })
                .optional();
    }

    private List<CheckIssue> issues(long runId) {
        return jdbc.sql("select * from accounting_check_issues where run_id = :r order by id limit " + MAX_LISTED)
                .param("r", runId)
                .query((rs, n) -> new CheckIssue(IssueKind.valueOf(rs.getString("kind")),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("product") == null ? null : SavingsProduct.valueOf(rs.getString("product")),
                        rs.getString("booking_key"), (Long) rs.getObject("expected"), (Long) rs.getObject("actual"),
                        rs.getString("detail")))
                .list();
    }

    // --- what the runner checks ---

    /** POSTED bookings not verified yet, oldest first. */
    @Transactional(readOnly = true)
    public List<AccountingBookings.Booking> unverified(int limit) {
        return jdbc.sql("""
                        select * from accounting_bookings where status = 'POSTED' and verified_at is null
                        order by id limit :limit
                        """)
                .param("limit", limit)
                .query(AccountingBookings::row)
                .list();
    }

    /** The difference between a booking's totals and the sum of its payments, or empty when they agree. */
    @Transactional(readOnly = true)
    public Optional<String> totalsDifference(long bookingId) {
        return jdbc.sql("""
                        select b.payment_count, b.amount, b.fee, b.vat,
                               count(e.id) as n, coalesce(sum(e.amount), 0) as e_amount,
                               coalesce(sum(e.fee), 0) as e_fee, coalesce(sum(e.vat), 0) as e_vat
                        from accounting_bookings b left join accounting_entries e on e.booking_id = b.id
                        where b.id = :id
                        group by b.id
                        """)
                .param("id", bookingId)
                .query((rs, n) -> {
                    String booked = rs.getInt("payment_count") + " payments, amount " + rs.getLong("amount")
                            + ", fee " + rs.getLong("fee") + ", VAT " + rs.getLong("vat");
                    String summed = rs.getLong("n") + " payments, amount " + rs.getLong("e_amount")
                            + ", fee " + rs.getLong("e_fee") + ", VAT " + rs.getLong("e_vat");
                    return booked.equals(summed) ? null : "Booking has " + booked + "; its payments add up to " + summed;
                })
                .optional();
    }

    @Transactional
    public void markVerified(long bookingId) {
        jdbc.sql("update accounting_bookings set verified_at = :now where id = :id")
                .param("now", Timestamp.from(clock.instant())).param("id", bookingId)
                .update();
    }

    /** What the account's Fineract balance should be: the net of every booking posted to it. */
    @Transactional(readOnly = true)
    public long postedNet(UUID merchantId, SavingsProduct product) {
        return jdbc.sql("""
                        select coalesce(sum(case when kind in ('PAYOUT', 'CARD_RELEASE', 'CARD_COVER', 'CARD_REFUND',
                                                               'CHARGEBACK') then -amount
                                                 else amount - fee - vat end), 0)
                        from accounting_bookings
                        where merchant_id = :m and product = :p and status = 'POSTED'
                        """)
                .param("m", merchantId).param("p", product.name())
                .query(Long.class).single();
    }

    // --- checks on the gateway's own tables (live) ---

    @Transactional(readOnly = true)
    public List<BookingIssue> stuckBookings(Instant pendingBefore) {
        return jdbc.sql("""
                        select * from accounting_bookings
                        where status = 'DEAD' or (status = 'PENDING' and created_at < :before)
                        order by id limit
                        """ + " " + MAX_LISTED)
                .param("before", Timestamp.from(pendingBefore))
                .query((rs, n) -> {
                    var b = AccountingBookings.row(rs, n);
                    return new BookingIssue(b.key(), b.merchantId(), b.product(), b.valueDate(), b.status(),
                            b.attempts(), b.lastError(), b.createdAt());
                })
                .list();
    }

    @Transactional(readOnly = true)
    public List<OpenDay> openDays(LocalDate before) {
        return jdbc.sql("""
                        select merchant_id, product, value_date, count(*) as n from accounting_entries
                        where booking_id is null and value_date < :before
                        group by merchant_id, product, value_date order by value_date, merchant_id limit
                        """ + " " + MAX_LISTED)
                .param("before", Date.valueOf(before))
                .query((rs, n) -> new OpenDay(rs.getObject("merchant_id", UUID.class),
                        SavingsProduct.valueOf(rs.getString("product")), rs.getDate("value_date").toLocalDate(),
                        rs.getLong("n")))
                .list();
    }
}
