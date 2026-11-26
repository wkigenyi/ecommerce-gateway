package com.mobilemoney.gateway.checkout;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentStatus;

/**
 * A payment set up without a phone number. The payer opens the session's public link and pays by one of the
 * methods it offers: they enter their number for a mobile money prompt, or are sent to a card processor's page.
 * Either way the gateway starts an ordinary payment; a failed or expired one can be tried again, by the same
 * method or another, until the session closes.
 *
 * <p>Every change is made under a row lock on the session ({@link CheckoutSessionRepository}), which is what
 * keeps it to one payment waiting for approval at a time.
 */
@Entity
@Table(name = "checkout_sessions")
public class CheckoutSession {

    /** Random bytes in the public token: 128 bits, 22 URL-safe characters. */
    static final int TOKEN_BYTES = 16;

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private ApiEnvironment environment;

    @Column(nullable = false, updatable = false)
    private String token;

    @Column(nullable = false, updatable = false)
    private long amount;

    @Column(nullable = false, updatable = false)
    private String currency;

    @Column(name = "merchant_reference", nullable = false, updatable = false)
    private String merchantReference;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false, updatable = false)
    private String requestHash;

    @Column(updatable = false)
    private String description;

    @Column(name = "callback_url", updatable = false)
    private String callbackUrl;

    /** The merchant's page the payer page links back to. */
    @Column(name = "return_url", updatable = false)
    private String returnUrl;

    /** The methods offered to the payer, fixed at creation: {@link PaymentMethod} names, comma separated. */
    @Column(name = "payment_methods", nullable = false, updatable = false)
    private String paymentMethods;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    /** Payments started so far. */
    @Column(nullable = false)
    private int attempts;

    @Column(name = "latest_payment_id")
    private UUID latestPaymentId;

    /**
     * The first payment that succeeded. Written only by {@link CheckoutPayments}, in the transaction that made
     * the payment SUCCESSFUL, so never through this entity.
     */
    @Column(name = "paid_payment_id", insertable = false, updatable = false)
    private UUID paidPaymentId;

    @Column(name = "paid_at", insertable = false, updatable = false)
    private Instant paidAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected CheckoutSession() {}

    record NewSession(UUID merchantId, ApiEnvironment environment, long amount, String currency,
                      String merchantReference, String idempotencyKey, String requestHash, String description,
                      String callbackUrl, Instant expiresAt, List<PaymentMethod> paymentMethods,
                      String returnUrl) {}

    static CheckoutSession create(NewSession n, Instant now) {
        CheckoutSession s = new CheckoutSession();
        s.id = Ids.newId();
        s.merchantId = n.merchantId();
        s.environment = n.environment();
        s.token = Ids.randomToken(TOKEN_BYTES);
        s.amount = n.amount();
        s.currency = n.currency();
        s.merchantReference = n.merchantReference();
        s.idempotencyKey = n.idempotencyKey();
        s.requestHash = n.requestHash();
        s.description = n.description();
        s.callbackUrl = n.callbackUrl();
        s.returnUrl = n.returnUrl();
        s.expiresAt = n.expiresAt();
        s.paymentMethods = n.paymentMethods().stream().map(PaymentMethod::name).collect(Collectors.joining(","));
        s.createdAt = now;
        s.updatedAt = now;
        return s;
    }

    /**
     * @param latest the payment behind {@link #getLatestPaymentId()}, or null before the first attempt
     */
    public CheckoutStatus status(Payment latest, Instant now) {
        if (paidPaymentId != null) {
            return CheckoutStatus.PAID;
        }
        if (cancelledAt != null) {
            return CheckoutStatus.CANCELLED;
        }
        // A payment started in time is waited for, so the merchant isn't told "expired" while the payer is
        // typing their PIN.
        if (latest != null && inFlight(latest)) {
            return CheckoutStatus.PENDING;
        }
        return now.isBefore(expiresAt) ? CheckoutStatus.OPEN : CheckoutStatus.EXPIRED;
    }

    static boolean inFlight(Payment p) {
        return p.getStatus() == PaymentStatus.CREATED || p.getStatus() == PaymentStatus.PENDING;
    }

    /** The reference numbered {@code n}; see {@code CheckoutService#nextPaymentReference} for which n is used. */
    String paymentReference(int n) {
        return merchantReference + "-" + n;
    }

    /** Never repeats, so an attempt is never mistaken for a retry of an earlier one. */
    String nextPaymentIdempotencyKey() {
        return "checkout-" + id + "-" + (attempts + 1);
    }

    void recordAttempt(UUID paymentId, Instant now) {
        attempts++;
        latestPaymentId = paymentId;
        updatedAt = now;
    }

    void cancel(Instant now) {
        cancelledAt = now;
        updatedAt = now;
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public ApiEnvironment getEnvironment() { return environment; }
    public String getToken() { return token; }
    public long getAmount() { return amount; }
    public String getCurrency() { return currency; }
    public String getMerchantReference() { return merchantReference; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
    public String getDescription() { return description; }
    public String getCallbackUrl() { return callbackUrl; }
    public String getReturnUrl() { return returnUrl; }
    public Instant getExpiresAt() { return expiresAt; }

    /** The methods the payer may choose from, in a fixed order. */
    public List<PaymentMethod> getPaymentMethods() {
        return Arrays.stream(paymentMethods.split(",")).map(PaymentMethod::valueOf).toList();
    }

    public boolean offers(PaymentMethod method) {
        return getPaymentMethods().contains(method);
    }

    public int getAttempts() { return attempts; }
    public UUID getLatestPaymentId() { return latestPaymentId; }
    public UUID getPaidPaymentId() { return paidPaymentId; }
    public Instant getPaidAt() { return paidAt; }
    public Instant getCancelledAt() { return cancelledAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
