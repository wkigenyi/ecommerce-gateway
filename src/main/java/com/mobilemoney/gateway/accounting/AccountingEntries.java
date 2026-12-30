package com.mobilemoney.gateway.accounting;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentFinalized;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Payments to book in Fineract, one row each (table {@code accounting_entries}).
 *
 * <p>When a payment succeeds, in the same transaction as the status change, its fee and VAT are fixed from the
 * merchant's plan and stored on the payment (every environment, so TEST payments show what they would cost), and
 * for real money (LIVE, not simulated; TEST too on a test installation, {@link BookedPayments}) an entry is recorded:
 * <ul>
 *   <li>AGGREGATOR: the gross amount into the merchant's settlement account, less fee and VAT;</li>
 *   <li>DIRECT: fee and VAT charged to the merchant's billing account (nothing recorded when both are 0).</li>
 * </ul>
 * Card payments get their card fee fixed the same way (the card plan), and a LIVE one is recorded as a
 * {@code CARD_PAYMENT} entry: the gross amount into the merchant's card account, less fee and VAT, whatever the
 * merchant's mode (card money is always aggregated, docs/accounting-design.md section 10).
 *
 * <p>Entries are not sent one by one: once their day is over, {@link AccountingBookings#closeDays} groups them into
 * one booking per merchant account, provider and day, which {@link AccountingPostingJob} sends.
 */
@Service
public class AccountingEntries {

    private static final Logger log = LoggerFactory.getLogger(AccountingEntries.class);

    /**
     * {@code INVOICE_PAYMENT} and {@code PAYOUT} are only ever bookings: money a DIRECT merchant paid towards its
     * fees, and money paid out to an AGGREGATOR merchant. So are the two halves of a card release (out of the card
     * account, into the settlement account) and of a cover (the other way).
     */
    public enum Kind {
        AGGREGATOR_PAYMENT, DIRECT_PAYMENT_FEE, INVOICE_PAYMENT, PAYOUT, CARD_PAYMENT,
        CARD_RELEASE, CARD_RELEASE_IN, CARD_COVER, CARD_COVER_IN,
        CARD_REFUND, CARD_REFUND_REVERSAL, CHARGEBACK, CHARGEBACK_FEE, CHARGEBACK_REVERSAL, CARD_WRITE_OFF,
        PAYOUT_FEE;

        /** Takes money out of its account (a withdrawal in Fineract). */
        public boolean withdrawal() {
            return this == PAYOUT || this == CARD_RELEASE || this == CARD_COVER || this == CARD_REFUND
                    || this == CHARGEBACK;
        }

        /** Charges a fee and moves no money (paid charges in Fineract, no deposit or withdrawal). */
        public boolean feeOnly() {
            return this == DIRECT_PAYMENT_FEE || this == CHARGEBACK_FEE || this == PAYOUT_FEE;
        }

        /** A booking of payments' entries (the others have no entries behind them). */
        public boolean ofEntries() {
            return this == AGGREGATOR_PAYMENT || this == DIRECT_PAYMENT_FEE || this == CARD_PAYMENT;
        }
    }

    public record Entry(long id, Kind kind, UUID merchantId, SavingsProduct product, UUID paymentId,
                        ProviderCode provider, String providerRef, long amount, long fee, long vat, String currency,
                        LocalDate valueDate, Long bookingId, Instant createdAt) {}

    private final JdbcClient jdbc;
    private final PaymentRepository payments;
    private final FeePlans fees;
    private final GatewayProperties props;
    private final Clock clock;
    private final BookedPayments booked;

    public AccountingEntries(JdbcClient jdbc, PaymentRepository payments, FeePlans fees, GatewayProperties props,
                             Clock clock, BookedPayments booked) {
        this.booked = booked;
        this.jdbc = jdbc;
        this.payments = payments;
        this.fees = fees;
        this.props = props;
        this.clock = clock;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onPaymentFinalized(PaymentFinalized event) {
        if (event.status() != PaymentStatus.SUCCESSFUL) {
            return;
        }
        Payment p = payments.findById(event.paymentId()).orElseThrow();
        if (p.getMethod() == PaymentMethod.CARD) {
            FeePlans.Fee fee = fees.cardFeeFor(p.getMerchantId(), p.getAmount());
            p.recordFee(fee.fee(), fee.vat());
            if (booked.includes(p)) {
                record(p, Kind.CARD_PAYMENT, SavingsProduct.MERCHANT_CARD, p.getAmount(), fee, event);
            }
            return;
        }
        FeePlans.Fee fee = fees.feeFor(p.getMerchantId(), p.getAccountMode(), p.getAmount());
        p.recordFee(fee.fee(), fee.vat());
        if (!booked.includes(p)) {
            return;
        }
        boolean aggregator = p.getAccountMode() == AccountMode.AGGREGATOR;
        if (!aggregator && fee.fee() == 0 && fee.vat() == 0) {
            return;
        }
        record(p, aggregator ? Kind.AGGREGATOR_PAYMENT : Kind.DIRECT_PAYMENT_FEE,
                SavingsProduct.forMode(p.getAccountMode()), aggregator ? p.getAmount() : 0, fee, event);
    }

    private void record(Payment p, Kind kind, SavingsProduct product, long amount, FeePlans.Fee fee,
                        PaymentFinalized event) {
        Instant moved = event.finalizedAt() == null ? clock.instant() : event.finalizedAt();
        LocalDate valueDate = moved.atZone(tenantZone(props)).toLocalDate();
        jdbc.sql("""
                        insert into accounting_entries (kind, merchant_id, product, payment_id, provider, provider_ref,
                                                        amount, fee, vat, currency, value_date, created_at)
                        values (:kind, :merchantId, :product, :paymentId, :provider, :providerRef, :amount, :fee, :vat,
                                :currency, :valueDate, :now)
                        on conflict (payment_id) do nothing
                        """)
                .param("kind", kind.name())
                .param("merchantId", p.getMerchantId())
                .param("product", product.name())
                .param("paymentId", p.getId())
                .param("provider", p.getProvider().name())
                .param("providerRef", p.getProviderRef())
                .param("amount", amount)
                .param("fee", fee.fee())
                .param("vat", fee.vat())
                .param("currency", p.getCurrency())
                .param("valueDate", Date.valueOf(valueDate))
                .param("now", Timestamp.from(clock.instant()))
                .update();
        log.debug("Recorded accounting entry for payment {} (fee {}, VAT {})", p.getId(), fee.fee(), fee.vat());
    }

    @Transactional(readOnly = true)
    public Optional<Entry> forPayment(UUID paymentId) {
        return jdbc.sql("select * from accounting_entries where payment_id = :p")
                .param("p", paymentId)
                .query(AccountingEntries::row)
                .optional();
    }

    @Transactional(readOnly = true)
    public long countUnbooked() {
        return jdbc.sql("select count(*) from accounting_entries where booking_id is null")
                .query(Long.class)
                .single();
    }

    static ZoneId tenantZone(GatewayProperties props) {
        GatewayProperties.Fineract f = props.fineract();
        return f == null || f.tenantZone() == null ? ZoneId.of("Africa/Kampala") : f.tenantZone();
    }

    private static Entry row(ResultSet rs, int n) throws SQLException {
        return new Entry(rs.getLong("id"), Kind.valueOf(rs.getString("kind")),
                rs.getObject("merchant_id", UUID.class), SavingsProduct.valueOf(rs.getString("product")),
                rs.getObject("payment_id", UUID.class), ProviderCode.valueOf(rs.getString("provider")),
                rs.getString("provider_ref"), rs.getLong("amount"), rs.getLong("fee"), rs.getLong("vat"),
                rs.getString("currency"), rs.getDate("value_date").toLocalDate(),
                (Long) rs.getObject("booking_id"), rs.getTimestamp("created_at").toInstant());
    }
}
