package com.mobilemoney.gateway.billing;

import java.sql.Timestamp;
import java.text.NumberFormat;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.MerchantBalances;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Whether a merchant may start new LIVE payments, as far as billing goes (table {@code merchant_billing}).
 *
 * <p>New LIVE payments are blocked while either holds:
 * <ul>
 *   <li>an invoice is unpaid past its grace days;</li>
 *   <li>the fees owed (the billing account balance, negative) are over the merchant's credit limit (platform
 *       default {@code gateway.billing.credit-limit}; 0 = prepaid, so any amount owed blocks).</li>
 * </ul>
 * Only initiation is blocked: status queries, callbacks, webhooks and the portal keep working, and payments in
 * flight still finish. {@link #evaluate} re-checks a merchant; it runs every few minutes for all merchants with
 * billing and right after an invoice payment, so a block lifts by itself once the cause is gone.
 */
@Service
public class MerchantBilling {

    private static final Logger log = LoggerFactory.getLogger(MerchantBilling.class);

    /** {@code creditLimit}: in force; {@code customCreditLimit}: the merchant's own, null when the default applies. */
    public record Settings(UUID merchantId, long creditLimit, Long customCreditLimit, long platformCreditLimit,
                           String blockedReason, Instant blockedAt) {}

    /** What a merchant (or an admin) needs to see: block, what is owed, and the invoices to pay. */
    public record Status(boolean blocked, String blockedReason, Instant blockedAt, long owed, long creditLimit,
                         long availableCredit, List<Invoices.Invoice> unpaidInvoices, LocalDate nextDueOn,
                         Long daysUntilDue) {}

    private final JdbcClient jdbc;
    private final Invoices invoices;
    private final MerchantBalances balances;
    private final GatewayProperties props;
    private final Clock clock;

    public MerchantBilling(JdbcClient jdbc, Invoices invoices, MerchantBalances balances, GatewayProperties props,
                           Clock clock) {
        this.jdbc = jdbc;
        this.invoices = invoices;
        this.balances = balances;
        this.props = props;
        this.clock = clock;
    }

    /** Why new LIVE payments are refused, if they are. Cheap: one primary-key read. */
    @Transactional(readOnly = true)
    public Optional<String> blockedReason(UUID merchantId) {
        return jdbc.sql("select blocked_reason from merchant_billing where merchant_id = :m")
                .param("m", merchantId)
                .query(String.class)
                .optional();
    }

    @Transactional(readOnly = true)
    public Settings settings(UUID merchantId) {
        long platform = props.billing().creditLimit();
        record Row(Long limit, String reason, Timestamp at) {}
        Row row = jdbc.sql("select credit_limit, blocked_reason, blocked_at from merchant_billing where merchant_id = :m")
                .param("m", merchantId)
                .query((rs, n) -> new Row((Long) rs.getObject("credit_limit"), rs.getString("blocked_reason"),
                        rs.getTimestamp("blocked_at")))
                .optional().orElse(new Row(null, null, null));
        return new Settings(merchantId, row.limit() == null ? platform : row.limit(), row.limit(), platform,
                row.reason(), row.at() == null ? null : row.at().toInstant());
    }

    /** Sets the merchant's credit limit (null = back to the platform default) and re-checks the block. */
    @Transactional
    public Settings setCreditLimit(UUID merchantId, Long creditLimit) {
        if (creditLimit != null && creditLimit < 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "creditLimit must be 0 or more");
        }
        jdbc.sql("""
                        insert into merchant_billing (merchant_id, credit_limit, updated_at) values (:m, :limit, :now)
                        on conflict (merchant_id) do update set credit_limit = :limit, updated_at = :now
                        """)
                .param("m", merchantId).param("limit", creditLimit).param("now", Timestamp.from(clock.instant()))
                .update();
        evaluate(merchantId);
        return settings(merchantId);
    }

    @Transactional(readOnly = true)
    public Status status(UUID merchantId) {
        Settings s = settings(merchantId);
        long owed = owed(merchantId);
        List<Invoices.Invoice> unpaid = invoices.unpaid(merchantId);
        LocalDate nextDue = unpaid.isEmpty() ? null : unpaid.getFirst().dueOn();
        Long days = nextDue == null ? null : ChronoUnit.DAYS.between(invoices.today(), nextDue);
        return new Status(s.blockedReason() != null, s.blockedReason(), s.blockedAt(), owed, s.creditLimit(),
                Math.max(0, s.creditLimit() - owed), unpaid, nextDue, days);
    }

    /** Re-checks the merchant and stores the result; returns why it is blocked, if it is. */
    @Transactional
    public Optional<String> evaluate(UUID merchantId) {
        Settings s = settings(merchantId);
        String reason = reason(merchantId, s.creditLimit());
        if (!Objects.equals(reason, s.blockedReason())) {
            Timestamp now = Timestamp.from(clock.instant());
            jdbc.sql("""
                            insert into merchant_billing (merchant_id, blocked_reason, blocked_at, updated_at)
                            values (:m, :reason, :at, :now)
                            on conflict (merchant_id) do update
                            set blocked_reason = :reason, blocked_at = :at, updated_at = :now
                            """)
                    .param("m", merchantId).param("reason", reason)
                    .param("at", reason == null ? null : (s.blockedReason() == null ? now
                            : Timestamp.from(s.blockedAt())))
                    .param("now", now)
                    .update();
            if (reason == null) {
                log.info("Merchant {}: new LIVE payments allowed again", merchantId);
            } else {
                log.warn("Merchant {}: new LIVE payments blocked: {}", merchantId, reason);
            }
        }
        return Optional.ofNullable(reason);
    }

    /** Re-checks every merchant with billing (a billing account, an invoice, or a block to lift). */
    public int evaluateAll() {
        List<UUID> merchants = jdbc.sql("""
                        select merchant_id from fineract_merchant_accounts where product = 'MERCHANT_BILLING'
                        union select merchant_id from invoices where status = 'ISSUED'
                        union select merchant_id from merchant_billing where blocked_reason is not null
                        """)
                .query(UUID.class).list();
        int blocked = 0;
        for (UUID m : merchants) {
            if (evaluate(m).isPresent()) {
                blocked++;
            }
        }
        return blocked;
    }

    private String reason(UUID merchantId, long creditLimit) {
        LocalDate today = invoices.today();
        for (Invoices.Invoice i : invoices.unpaid(merchantId)) {
            if (today.isAfter(i.graceUntil())) {
                return "Invoice " + i.number() + " (" + ugx(i.amountDue()) + " due " + i.dueOn() + ") is unpaid";
            }
        }
        long owed = owed(merchantId);
        if (owed > creditLimit) {
            return creditLimit == 0 ? "Prepaid: fees owed " + ugx(owed) + " must be paid first"
                    : "Fees owed " + ugx(owed) + " are over the credit limit of " + ugx(creditLimit);
        }
        return null;
    }

    /** Fees the merchant owes now: its billing account balance, when negative. */
    private long owed(UUID merchantId) {
        return balances.forMerchant(merchantId).stream()
                .filter(b -> b.product() == SavingsProduct.MERCHANT_BILLING)
                .mapToLong(b -> Math.max(0, -b.balance()))
                .sum();
    }

    static String ugx(long amount) {
        return "UGX " + NumberFormat.getIntegerInstance(Locale.US).format(amount);
    }
}
