package com.mobilemoney.gateway.accounting;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.AccountingEntries.Kind;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.payment.CardProcessorSelector;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.card.CardProcessor;

/**
 * Card money that goes back (docs/accounting-design.md 10.6), recorded by an admin: a <b>refund</b> once it was
 * made at Flutterwave, and a <b>chargeback</b> (a cardholder's dispute) when Flutterwave reports it.
 *
 * <ul>
 *   <li>A refund takes its amount out of the merchant's card account. Our card fee is kept (C4).</li>
 *   <li>A dispute OPEN takes the disputed amount out at once, as Flutterwave holds it from us, and charges the
 *       chargeback fee, if any, as its own booking. WON puts the amount back (the fee is not returned); LOST and
 *       ACCEPTED leave it out.</li>
 * </ul>
 * Refunds and disputes not won together never exceed the payment. Everything books on the card account whatever
 * its balance: it may be overdrawn, and the daily cover and, failing that, a write-off deal with it
 * ({@link CardReleases}, {@link CardWriteOffs}). Only a LIVE, real payment is booked; TEST and simulated ones are
 * recorded the same way and never reach the books, except on a test installation ({@link BookedPayments}).
 */
@Service
public class CardDisputes {

    private static final Logger log = LoggerFactory.getLogger(CardDisputes.class);

    public enum DisputeStatus { OPEN, WON, LOST, ACCEPTED }

    /** {@code booked}: whether it goes to the books (a LIVE payment's). */
    public record Refund(UUID id, UUID paymentId, UUID merchantId, long amount, String currency, String reason,
                         String processorReference, boolean booked, String bookingStatus, String createdBy,
                         Instant createdAt, String processorStatus) {}

    /** A merchant's refund, and whether it is one already made under the same Idempotency-Key. */
    public record MerchantRefund(Refund refund, boolean replayed) {}

    /** {@code environment}: the payment's; {@code booked} does not tell it (see {@link BookedPayments}). */
    public record Dispute(UUID id, UUID paymentId, UUID merchantId, String merchantReference, long amount,
                          long chargebackFee, String currency, String reason, String processorReference,
                          LocalDate respondBy, DisputeStatus status, String note, boolean booked, String openedBy,
                          Instant openedAt, String resolvedBy, Instant resolvedAt,
                          ApiEnvironment environment) {}

    /** A card payment's refunds and disputes, and what can still be refunded or disputed. */
    public record PaymentAdjustments(UUID paymentId, long amount, long remaining, List<Refund> refunds,
                                     List<Dispute> disputes) {}

    private record CardPayment(UUID id, UUID merchantId, long amount, String currency, boolean live,
                               boolean simulated, String processorTransactionId) {}

    private final JdbcClient jdbc;
    private final AccountingBookings bookings;
    private final PaymentRepository payments;
    private final CardProcessorSelector processors;
    private final GatewayProperties props;
    private final Clock clock;
    private final BookedPayments booked;

    public CardDisputes(JdbcClient jdbc, AccountingBookings bookings, PaymentRepository payments,
                        CardProcessorSelector processors, GatewayProperties props, Clock clock,
                        BookedPayments booked) {
        this.booked = booked;
        this.jdbc = jdbc;
        this.bookings = bookings;
        this.payments = payments;
        this.processors = processors;
        this.props = props;
        this.clock = clock;
    }

    /**
     * Records a refund. With {@code send}, the processor is asked to make it first (with the payment row locked, so
     * two refunds cannot pass the limit together); its refund id becomes the processor reference. Without, it was
     * made on the processor's dashboard. A simulated payment's refund is only recorded.
     */
    @Transactional
    public Refund refund(UUID paymentId, long amount, String reason, String processorReference, boolean send,
                         String by) {
        return refund(lockCardPayment(paymentId), amount, reason, processorReference, send, null, by);
    }

    /**
     * A merchant's refund through the API: always sent to the processor (a simulated payment's is only recorded).
     * {@code amount} null: what is left of the payment. A repeat with the same {@code idempotencyKey} returns the
     * refund already made, whatever its body.
     */
    @Transactional
    public MerchantRefund merchantRefund(UUID paymentId, Long amount, String reason, String idempotencyKey,
                                         String by) {
        CardPayment p = lockCardPayment(paymentId);
        var existing = jdbc.sql(REFUND_SELECT + " where r.payment_id = :p and r.idempotency_key = :k")
                .param("p", paymentId).param("k", idempotencyKey).query(CardDisputes::refund).optional();
        if (existing.isPresent()) {
            return new MerchantRefund(existing.get(), true);
        }
        long value = amount == null ? p.amount() - taken(paymentId) : amount;
        String why = blankToNull(reason) == null ? "Refund requested by the merchant" : reason;
        return new MerchantRefund(refund(p, value, why, null, true, idempotencyKey, by), false);
    }

    private Refund refund(CardPayment p, long amount, String reason, String processorReference, boolean send,
                          String idempotencyKey, String by) {
        UUID paymentId = p.id();
        String processorStatus = null;
        requireWithin(p, amount, "refund");
        if (send && !p.simulated()) {
            Payment payment = payments.findById(paymentId).orElseThrow();
            CardProcessorSelector.Selection s = processors.selectFor(payment);
            CardProcessor.Refund made;
            try {
                made = s.adapter().refund(p.processorTransactionId(), amount, required(reason, "reason"),
                        s.credentials());
            } catch (UnsupportedOperationException e) {
                throw new ApiException(ErrorCode.CONFLICT, e.getMessage()
                        + "; refund on its dashboard and record it with sendToProcessor false");
            } catch (ProviderException e) {
                throw new ApiException(e.kind() == ProviderException.Kind.UNAVAILABLE ? ErrorCode.PROVIDER_UNAVAILABLE
                        : ErrorCode.PROVIDER_REJECTED, e.getMessage());
            }
            log.info("{} refunded {} of payment {} (refund {}, {})", payment.getProvider(), amount, paymentId,
                    made.refundId(), made.status());
            processorReference = blankToNull(processorReference) == null ? made.refundId() : processorReference;
            processorStatus = made.status();
        }
        UUID id = Ids.newId();
        Long bookingId = null;
        if (p.live()) {
            bookingId = bookings.queueSingle("rf-" + AccountingBookings.shortId(id), Kind.CARD_REFUND, p.merchantId(),
                    SavingsProduct.MERCHANT_CARD, amount, 0, p.currency(), PaymentChannel.FLUTTERWAVE_CARD,
                    receipt(processorReference, "Refund"), today(), null);
        }
        jdbc.sql("""
                        insert into card_refunds (id, payment_id, merchant_id, amount, currency, reason,
                                                  processor_reference, booking_id, created_by, created_at,
                                                  idempotency_key, processor_status)
                        values (:id, :p, :m, :amount, :currency, :reason, :ref, :booking, :by, :now, :key, :status)
                        """)
                .param("key", idempotencyKey).param("status", processorStatus)
                .param("id", id).param("p", paymentId).param("m", p.merchantId()).param("amount", amount)
                .param("currency", p.currency()).param("reason", required(reason, "reason"))
                .param("ref", blankToNull(processorReference)).param("booking", bookingId).param("by", by)
                .param("now", Timestamp.from(clock.instant()))
                .update();
        log.info("Card refund {} of {} on payment {} recorded by {}", id, amount, paymentId, by);
        return refundById(id);
    }

    /** {@code chargebackFee} null: the platform's default ({@code gateway.cards.chargeback-fee}). */
    @Transactional
    public Dispute open(UUID paymentId, long amount, Long chargebackFee, String reason, String processorReference,
                        LocalDate respondBy, String by) {
        CardPayment p = lockCardPayment(paymentId);
        requireWithin(p, amount, "dispute");
        long fee = chargebackFee == null ? props.cardSettings().chargebackFee() : chargebackFee;
        if (fee < 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "chargebackFee must be 0 or more");
        }
        UUID id = Ids.newId();
        Long bookingId = null;
        Long feeBookingId = null;
        if (p.live()) {
            String key = "cb-" + AccountingBookings.shortId(id);
            String receipt = receipt(processorReference, "Chargeback");
            bookingId = bookings.queueSingle(key, Kind.CHARGEBACK, p.merchantId(), SavingsProduct.MERCHANT_CARD,
                    amount, 0, p.currency(), PaymentChannel.FLUTTERWAVE_CARD, receipt, today(), null);
            if (fee > 0) {
                // Its own booking, after the withdrawal: Fineract does not roll back a withdrawal in a batch (Q9).
                feeBookingId = bookings.queueSingle("cbf-" + AccountingBookings.shortId(id), Kind.CHARGEBACK_FEE,
                        p.merchantId(), SavingsProduct.MERCHANT_CARD, 0, fee, p.currency(), null, receipt, today(),
                        bookingId);
            }
        }
        jdbc.sql("""
                        insert into card_disputes (id, payment_id, merchant_id, amount, chargeback_fee, currency, reason,
                                                   processor_reference, respond_by, status, booking_id, fee_booking_id,
                                                   opened_by, opened_at)
                        values (:id, :p, :m, :amount, :fee, :currency, :reason, :ref, :respondBy, 'OPEN', :booking,
                                :feeBooking, :by, :now)
                        """)
                .param("id", id).param("p", paymentId).param("m", p.merchantId()).param("amount", amount)
                .param("fee", fee).param("currency", p.currency()).param("reason", required(reason, "reason"))
                .param("ref", blankToNull(processorReference))
                .param("respondBy", respondBy == null ? null : Date.valueOf(respondBy))
                .param("booking", bookingId).param("feeBooking", feeBookingId).param("by", by)
                .param("now", Timestamp.from(clock.instant()))
                .update();
        log.info("Card dispute {} of {} on payment {} opened by {}", id, amount, paymentId, by);
        return disputeById(id);
    }

    /** OPEN to WON (the amount comes back), LOST or ACCEPTED (it stays out). */
    @Transactional
    public Dispute resolve(UUID disputeId, DisputeStatus outcome, String note, String by) {
        if (outcome == null || outcome == DisputeStatus.OPEN) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "outcome must be WON, LOST or ACCEPTED");
        }
        Dispute d = jdbc.sql(DISPUTE_SELECT + " where d.id = :id for update of d")
                .param("id", disputeId).query(CardDisputes::dispute).optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such dispute"));
        if (d.status() != DisputeStatus.OPEN) {
            throw new ApiException(ErrorCode.CONFLICT, "The dispute is already " + d.status());
        }
        Long reversal = null;
        if (outcome == DisputeStatus.WON && d.booked()) {
            Long opened = jdbc.sql("select booking_id from card_disputes where id = :id").param("id", disputeId)
                    .query(Long.class).single();
            reversal = bookings.queueSingle("cbr-" + AccountingBookings.shortId(disputeId), Kind.CHARGEBACK_REVERSAL,
                    d.merchantId(), SavingsProduct.MERCHANT_CARD, d.amount(), 0, d.currency(),
                    PaymentChannel.FLUTTERWAVE_CARD, receipt(d.processorReference(), "Chargeback won"), today(),
                    opened);
        }
        jdbc.sql("""
                        update card_disputes set status = :status, note = :note, reversal_booking_id = :reversal,
                                                 resolved_by = :by, resolved_at = :now
                        where id = :id
                        """)
                .param("status", outcome.name()).param("note", blankToNull(note)).param("reversal", reversal)
                .param("by", by).param("now", Timestamp.from(clock.instant())).param("id", disputeId)
                .update();
        log.info("Card dispute {} {} by {}", disputeId, outcome, by);
        return disputeById(disputeId);
    }

    /** What is left to refund of a card payment: 0 when it is not SUCCESSFUL. */
    @Transactional(readOnly = true)
    public long forPaymentIfSuccessful(UUID paymentId) {
        String status = jdbc.sql("select status from payments where id = :p").param("p", paymentId)
                .query(String.class).single();
        return "SUCCESSFUL".equals(status) ? forPayment(paymentId).remaining() : 0;
    }

    /** A payment's refunds, newest first (any payment method: none for mobile money). */
    @Transactional(readOnly = true)
    public List<Refund> refunds(UUID paymentId) {
        return jdbc.sql(REFUND_SELECT + " where r.payment_id = :p order by r.created_at desc")
                .param("p", paymentId).query(CardDisputes::refund).list();
    }

    @Transactional(readOnly = true)
    public PaymentAdjustments forPayment(UUID paymentId) {
        CardPayment p = cardPayment(paymentId, false);
        List<Refund> refunds = jdbc.sql(REFUND_SELECT + " where r.payment_id = :p order by r.created_at desc")
                .param("p", paymentId).query(CardDisputes::refund).list();
        List<Dispute> disputes = jdbc.sql(DISPUTE_SELECT + " where d.payment_id = :p order by d.opened_at desc")
                .param("p", paymentId).query(CardDisputes::dispute).list();
        return new PaymentAdjustments(paymentId, p.amount(), p.amount() - taken(paymentId), refunds, disputes);
    }

    /** Disputes, newest first; {@code status} and {@code merchantId} are optional filters. */
    @Transactional(readOnly = true)
    public List<Dispute> disputes(DisputeStatus status, UUID merchantId, int limit) {
        return jdbc.sql(DISPUTE_SELECT + """
                         where (cast(:status as varchar) is null or d.status = :status)
                           and (cast(:m as uuid) is null or d.merchant_id = :m)
                         order by d.opened_at desc limit :limit
                        """)
                .param("status", status == null ? null : status.name()).param("m", merchantId)
                .param("limit", limit)
                .query(CardDisputes::dispute).list();
    }

    /** The dispute recorded for a processor's chargeback id, if any. */
    @Transactional(readOnly = true)
    public java.util.Optional<Dispute> byProcessorReference(UUID paymentId, String processorReference) {
        return jdbc.sql(DISPUTE_SELECT + " where d.payment_id = :p and d.processor_reference = :ref")
                .param("p", paymentId).param("ref", processorReference).query(CardDisputes::dispute).optional();
    }

    @Transactional(readOnly = true)
    public Dispute disputeById(UUID id) {
        return jdbc.sql(DISPUTE_SELECT + " where d.id = :id").param("id", id).query(CardDisputes::dispute).optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such dispute"));
    }

    private Refund refundById(UUID id) {
        return jdbc.sql(REFUND_SELECT + " where r.id = :id").param("id", id).query(CardDisputes::refund).single();
    }

    private CardPayment lockCardPayment(UUID paymentId) {
        return cardPayment(paymentId, true);
    }

    private CardPayment cardPayment(UUID paymentId, boolean lock) {
        CardPayment p = jdbc.sql("""
                        select id, merchant_id, amount, currency, method, status, environment, simulated,
                               provider_transaction_id
                        from payments
                        where id = :id
                        """ + (lock ? " for update" : ""))
                .param("id", paymentId)
                .query((rs, n) -> {
                    if (!"CARD".equals(rs.getString("method"))) {
                        throw new ApiException(ErrorCode.CONFLICT, "Only card payments are refunded or disputed here");
                    }
                    if (!"SUCCESSFUL".equals(rs.getString("status"))) {
                        throw new ApiException(ErrorCode.CONFLICT, "The payment is " + rs.getString("status")
                                + "; only a SUCCESSFUL card payment can be refunded or disputed");
                    }
                    return new CardPayment(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                            rs.getLong("amount"), rs.getString("currency"),
                            booked.includes(ApiEnvironment.valueOf(rs.getString("environment")),
                                    rs.getBoolean("simulated")),
                            rs.getBoolean("simulated"), rs.getString("provider_transaction_id"));
                })
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such payment"));
        return p;
    }

    /** Refunded, plus disputed and not won. */
    private long taken(UUID paymentId) {
        return jdbc.sql("""
                        select coalesce((select sum(amount) from card_refunds where payment_id = :p), 0)
                             + coalesce((select sum(amount) from card_disputes where payment_id = :p
                                                                                and status <> 'WON'), 0)
                        """)
                .param("p", paymentId).query(Long.class).single();
    }

    private void requireWithin(CardPayment p, long amount, String what) {
        if (amount <= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "amount must be more than 0");
        }
        long remaining = p.amount() - taken(p.id());
        if (amount > remaining) {
            throw new ApiException(ErrorCode.CONFLICT, "Only " + remaining + " " + p.currency() + " of this payment "
                    + "is left to " + what + " (refunded, or disputed and not won, already)");
        }
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(AccountingEntries.tenantZone(props)));
    }

    private static String receipt(String processorReference, String fallback) {
        String r = blankToNull(processorReference);
        return r == null ? fallback : r.length() > 100 ? r.substring(0, 100) : r;
    }

    private static String required(String s, String field) {
        String v = blankToNull(s);
        if (v == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, field + " is required");
        }
        return v.length() > 500 ? v.substring(0, 500) : v;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static final String REFUND_SELECT = """
            select r.*, b.status as booking_status from card_refunds r
            left join accounting_bookings b on b.id = r.booking_id
            """;

    private static final String DISPUTE_SELECT = """
            select d.*, p.merchant_reference, p.environment
            from card_disputes d join payments p on p.id = d.payment_id
            """;

    private static Refund refund(ResultSet rs, int n) throws SQLException {
        return new Refund(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
                rs.getObject("merchant_id", UUID.class), rs.getLong("amount"), rs.getString("currency"),
                rs.getString("reason"), rs.getString("processor_reference"), rs.getObject("booking_id") != null,
                rs.getString("booking_status"), rs.getString("created_by"), rs.getTimestamp("created_at").toInstant(),
                rs.getString("processor_status"));
    }

    private static Dispute dispute(ResultSet rs, int n) throws SQLException {
        Date respondBy = rs.getDate("respond_by");
        Timestamp resolved = rs.getTimestamp("resolved_at");
        return new Dispute(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
                rs.getObject("merchant_id", UUID.class), rs.getString("merchant_reference"), rs.getLong("amount"),
                rs.getLong("chargeback_fee"), rs.getString("currency"), rs.getString("reason"),
                rs.getString("processor_reference"), respondBy == null ? null : respondBy.toLocalDate(),
                DisputeStatus.valueOf(rs.getString("status")), rs.getString("note"),
                rs.getObject("booking_id") != null, rs.getString("opened_by"),
                rs.getTimestamp("opened_at").toInstant(), rs.getString("resolved_by"),
                resolved == null ? null : resolved.toInstant(),
                ApiEnvironment.valueOf(rs.getString("environment")));
    }
}
