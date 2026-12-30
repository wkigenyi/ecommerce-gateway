package com.mobilemoney.gateway.reconciliation;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.BookedPayments;

/**
 * Provider statements against the gateway (docs/accounting-design.md section 7, legs 1 and 3), live, for the
 * reconciliation report:
 *
 * <ul>
 *   <li>statement lines that are not a payment we know of, or are another amount (booked to suspense);</li>
 *   <li>LIVE aggregator mobile money payments missing from a statement that covers their day: the provider says it
 *       did not pay us;</li>
 *   <li>per wallet, the last statement's closing balance next to what the gateway has put in that wallet's account
 *       up to the same day. Payments the provider dated differently make a difference that is not a mistake, so it
 *       is a figure to read, not an issue.</li>
 * </ul>
 */
@Service
public class StatementReconciliation {

    private static final int MAX_LISTED = 200;

    public record LineIssue(UUID statementId, String provider, String transactionId, String externalId, String kind,
                            long amount, UUID paymentId, Long paymentAmount, String status, Instant occurredAt) {}

    public record MissingPayment(UUID paymentId, UUID merchantId, String provider, long amount, Instant completedAt) {}

    public record Wallet(String provider, LocalDate statementTo, long statementClosing, long gatewayExpected,
                         long difference) {}

    public record Statements(List<LineIssue> lines, List<MissingPayment> notOnStatement, List<Wallet> wallets) {
        public int issueCount() {
            return lines.size() + notOnStatement.size();
        }
    }

    private final JdbcClient jdbc;
    private final BookedPayments booked;

    public StatementReconciliation(JdbcClient jdbc, BookedPayments booked) {
        this.booked = booked;
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Statements now() {
        return new Statements(lines(), missing(), wallets());
    }

    private List<LineIssue> lines() {
        return jdbc.sql("""
                        select l.statement_id, l.provider, l.transaction_id, l.external_id, l.kind, l.amount,
                               l.payment_id, p.amount as payment_amount, l.status, l.occurred_at
                        from provider_statement_lines l left join payments p on p.id = l.payment_id
                        where l.status in ('UNMATCHED', 'AMOUNT_DIFFERS')
                        order by l.occurred_at desc limit
                        """ + " " + MAX_LISTED)
                .query((rs, n) -> new LineIssue(rs.getObject("statement_id", UUID.class), rs.getString("provider"),
                        rs.getString("transaction_id"), rs.getString("external_id"), rs.getString("kind"),
                        rs.getLong("amount"), rs.getObject("payment_id", UUID.class),
                        (Long) rs.getObject("payment_amount"), rs.getString("status"),
                        rs.getTimestamp("occurred_at").toInstant()))
                .list();
    }

    private List<MissingPayment> missing() {
        return jdbc.sql("""
                        select p.id, p.merchant_id, p.provider, p.amount, p.completed_at from payments p
                        where p.method = 'MOBILE_MONEY' and p.account_mode = 'AGGREGATOR' and p.status = 'SUCCESSFUL'
                          and
                        """ + " " + booked.sql("p") + " " + """
                          and exists (select 1 from provider_statements s
                                      where s.provider = p.provider
                                        and (p.completed_at at time zone 'Africa/Kampala')::date
                                            between s.period_from and s.period_to)
                          and not exists (select 1 from provider_statement_lines l where l.payment_id = p.id)
                        order by p.completed_at limit
                        """ + " " + MAX_LISTED)
                .query((rs, n) -> new MissingPayment(rs.getObject("id", UUID.class),
                        rs.getObject("merchant_id", UUID.class), rs.getString("provider"), rs.getLong("amount"),
                        rs.getTimestamp("completed_at").toInstant()))
                .list();
    }

    /**
     * Expected: the first statement's opening balance (money there before the gateway), plus every aggregator
     * payment booked into the wallet up to the last statement's end, plus what each statement booked to the wallet
     * itself (fees, transfers and suspense, net).
     */
    private List<Wallet> wallets() {
        return jdbc.sql("""
                        with last as (
                            select distinct on (provider) provider, period_to, closing_balance
                            from provider_statements order by provider, period_to desc, imported_at desc
                        ), first as (
                            select distinct on (provider) provider, opening_balance
                            from provider_statements order by provider, period_from, imported_at
                        ), statement_net as (
                            select l.provider,
                                   sum(case when l.status = 'UNMATCHED' and l.kind = 'CREDIT' then l.amount
                                            when l.status = 'UNMATCHED' then -l.amount
                                            when l.status = 'AMOUNT_DIFFERS' then l.amount - p.amount
                                            when l.kind in ('TRANSFER_OUT', 'FEE') then -l.amount
                                            else 0 end - l.fee) as net
                            from provider_statement_lines l left join payments p on p.id = l.payment_id
                            group by l.provider
                        )
                        select last.provider, last.period_to, last.closing_balance,
                               first.opening_balance
                               + coalesce((select sum(e.amount) from accounting_entries e
                                           where e.kind = 'AGGREGATOR_PAYMENT' and e.provider = last.provider
                                             and e.value_date <= last.period_to), 0)
                               + coalesce((select n.net from statement_net n where n.provider = last.provider), 0)
                                   as expected
                        from last join first on first.provider = last.provider
                        order by last.provider
                        """)
                .query((rs, n) -> new Wallet(rs.getString("provider"), rs.getDate("period_to").toLocalDate(),
                        rs.getLong("closing_balance"), rs.getLong("expected"),
                        rs.getLong("expected") - rs.getLong("closing_balance")))
                .list();
    }
}
