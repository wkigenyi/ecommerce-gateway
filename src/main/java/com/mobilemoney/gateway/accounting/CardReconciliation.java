package com.mobilemoney.gateway.accounting;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Card money reconciled (docs/accounting-design.md 10.9), live, for the reconciliation report:
 *
 * <ol>
 *   <li><b>Flutterwave ↔ gateway:</b> every settlement line is a LIVE successful card payment of the same amount,
 *       settled once; and every LIVE successful card payment is in a settlement within {@link #SETTLE_WITHIN}.</li>
 *   <li><b>Gateway ↔ Fineract:</b> the bookings and journal entries are checked by {@link AccountingCheck}; here,
 *       journal entries stuck, and releases and covers left half-way (taken out of one account and not yet put in
 *       the other, so sitting in 1950).</li>
 *   <li><b>Fineract ↔ Flutterwave:</b> what the gateway has put in 1120 (card money collected, less refunds and
 *       chargebacks, plus chargebacks won, less settlements) against what Flutterwave last said it still held for
 *       us. Shown with the date it was said; payments and refunds since then make a difference that is not a
 *       mistake, so it is a figure to read, not an issue.</li>
 * </ol>
 */
@Service
public class CardReconciliation {

    /** Flutterwave settles card money the next day; three days is late. */
    static final Duration SETTLE_WITHIN = Duration.ofDays(3);
    static final Duration STUCK_AFTER = Duration.ofHours(2);
    private static final int MAX_LISTED = 200;

    /** A settlement line that does not match what the gateway has. */
    public record LineIssue(UUID settlementId, String processorSettlementId, String reference, long amount,
                            UUID paymentId, Long paymentAmount, String problem) {}

    /** A LIVE successful card payment no settlement has paid. */
    public record Unsettled(UUID paymentId, UUID merchantId, String reference, long amount, Instant completedAt) {}

    /** A release or cover whose withdrawal is in Fineract and whose deposit is not. */
    public record HalfWay(String key, UUID merchantId, String kind, long amount, Instant withdrawnAt) {}

    /**
     * A refund that needs somebody: {@code FAILED} at the processor and not made again since (listed for 30 days),
     * or {@code OVERDUE}, still not paid after 15 days. {@code note}: why the last check could not tell, if so.
     */
    public record RefundIssue(UUID refundId, UUID paymentId, UUID merchantId, long amount, String problem,
                              String processorReference, String processorStatus, String note, Instant createdAt) {}

    public record ProcessorBalance(long gatewayExpected, Long processorReported, LocalDate reportedOn,
                                   Long difference) {}

    public record Cards(List<LineIssue> settlementLines, List<Unsettled> unsettled, List<HalfWay> halfWay,
                        List<JournalPostings.Posting> stuckJournalEntries, List<RefundIssue> refunds,
                        ProcessorBalance processorBalance) {
        public int issueCount() {
            return settlementLines.size() + unsettled.size() + halfWay.size() + stuckJournalEntries.size()
                    + refunds.size();
        }
    }

    /** Flutterwave pays a card refund within 3 to 15 days. */
    private static final Duration REFUND_WITHIN = Duration.ofDays(15);
    private static final Duration FAILED_REFUND_LISTED = Duration.ofDays(30);

    private final JdbcClient jdbc;
    private final JournalPostings journals;
    private final Clock clock;
    private final BookedPayments booked;

    public CardReconciliation(JdbcClient jdbc, JournalPostings journals, Clock clock, BookedPayments booked) {
        this.booked = booked;
        this.jdbc = jdbc;
        this.journals = journals;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Cards now() {
        Instant now = clock.instant();
        return new Cards(lineIssues(), unsettled(now.minus(SETTLE_WITHIN)), halfWay(now.minus(STUCK_AFTER)),
                journals.stuck(now.minus(STUCK_AFTER)), refundIssues(now), processorBalance());
    }

    private List<LineIssue> lineIssues() {
        return jdbc.sql("""
                        select s.id as settlement_id, s.processor_settlement_id, l.reference, l.amount, l.payment_id,
                               p.amount as payment_amount,
                               case when l.payment_id is null then 'NO_SUCH_PAYMENT'
                                    when p.status <> 'SUCCESSFUL' then 'NOT_SUCCESSFUL'
                                    when not
                        """ + " " + booked.sql("p") + " " + """
                                         then 'NOT_LIVE'
                                    when p.amount <> l.amount then 'AMOUNT_DIFFERS'
                                    else 'SETTLED_TWICE' end as problem
                        from card_settlement_lines l
                        join card_settlements s on s.id = l.settlement_id
                        left join payments p on p.id = l.payment_id
                        where l.payment_id is null or p.status <> 'SUCCESSFUL' or not
                        """ + " " + booked.sql("p") + " " + """
                           or p.amount <> l.amount
                           or (select count(*) from card_settlement_lines o where o.payment_id = l.payment_id) > 1
                        order by s.settled_on desc, l.id limit
                        """ + " " + MAX_LISTED)
                .query((rs, n) -> new LineIssue(rs.getObject("settlement_id", UUID.class),
                        rs.getString("processor_settlement_id"), rs.getString("reference"), rs.getLong("amount"),
                        rs.getObject("payment_id", UUID.class), (Long) rs.getObject("payment_amount"),
                        rs.getString("problem")))
                .list();
    }

    private List<Unsettled> unsettled(Instant completedBefore) {
        return jdbc.sql("""
                        select p.id, p.merchant_id, p.provider_ref, p.amount, p.completed_at from payments p
                        where p.method = 'CARD' and p.status = 'SUCCESSFUL' and
                        """ + " " + booked.sql("p") + " " + """
                          and p.completed_at < :before
                          and not exists (select 1 from card_settlement_lines l where l.payment_id = p.id)
                        order by p.completed_at limit
                        """ + " " + MAX_LISTED)
                .param("before", Timestamp.from(completedBefore))
                .query((rs, n) -> new Unsettled(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                        rs.getString("provider_ref"), rs.getLong("amount"), rs.getTimestamp("completed_at").toInstant()))
                .list();
    }

    private List<HalfWay> halfWay(Instant postedBefore) {
        return jdbc.sql("""
                        select w.booking_key, w.merchant_id, w.kind, w.amount, w.posted_at
                        from accounting_bookings w
                        join accounting_bookings d on d.after_booking_id = w.id
                        where w.kind in ('CARD_RELEASE', 'CARD_COVER') and w.status = 'POSTED'
                          and d.status <> 'POSTED' and w.posted_at < :before
                        order by w.posted_at limit
                        """ + " " + MAX_LISTED)
                .param("before", Timestamp.from(postedBefore))
                .query((rs, n) -> new HalfWay(rs.getString("booking_key"), rs.getObject("merchant_id", UUID.class),
                        rs.getString("kind"), rs.getLong("amount"), rs.getTimestamp("posted_at").toInstant()))
                .list();
    }

    private List<RefundIssue> refundIssues(Instant now) {
        return jdbc.sql("""
                        select r.*, case when r.state = 'FAILED' then 'FAILED' else 'OVERDUE' end as problem
                        from card_refunds r join payments p on p.id = r.payment_id
                        where
                        """ + " " + booked.sql("p") + " " + """
                          and ((r.state = 'IN_PROGRESS' and r.created_at < :overdue)
                               or (r.state = 'FAILED' and r.finished_at > :recent
                                   and not exists (select 1 from card_refunds n
                                                   where n.payment_id = r.payment_id and n.state <> 'FAILED'
                                                     and n.created_at > r.finished_at)))
                        order by r.created_at limit
                        """ + " " + MAX_LISTED)
                .param("overdue", Timestamp.from(now.minus(REFUND_WITHIN)))
                .param("recent", Timestamp.from(now.minus(FAILED_REFUND_LISTED)))
                .query((rs, n) -> new RefundIssue(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
                        rs.getObject("merchant_id", UUID.class), rs.getLong("amount"), rs.getString("problem"),
                        rs.getString("processor_reference"), rs.getString("processor_status"),
                        rs.getString("check_note"), rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    private ProcessorBalance processorBalance() {
        long expected = jdbc.sql("""
                        select coalesce((select sum(case when kind in ('CARD_PAYMENT', 'CARD_REFUND_REVERSAL',
                                                                       'CHARGEBACK_REVERSAL') then amount
                                                         else -amount end)
                                         from accounting_bookings
                                         where kind in ('CARD_PAYMENT', 'CARD_REFUND', 'CARD_REFUND_REVERSAL', 'CHARGEBACK',
                                                        'CHARGEBACK_REVERSAL')), 0)
                             - coalesce((select sum(net + processor_fees + chargeback_fees) from card_settlements), 0)
                        """)
                .query(Long.class).single();
        var last = jdbc.sql("""
                        select unsettled_balance, settled_on from card_settlements where unsettled_balance is not null
                        order by settled_on desc, recorded_at desc limit 1
                        """)
                .query((rs, n) -> new ProcessorBalance(expected, rs.getLong("unsettled_balance"),
                        rs.getDate("settled_on").toLocalDate(), expected - rs.getLong("unsettled_balance")))
                .optional();
        return last.orElse(new ProcessorBalance(expected, null, null, null));
    }
}
