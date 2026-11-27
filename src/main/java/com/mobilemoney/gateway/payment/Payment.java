package com.mobilemoney.gateway.payment;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.card.CardDetails;

@Entity
@Table(name = "payments")
public class Payment {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private ApiEnvironment environment;

    @Enumerated(EnumType.STRING)
    @Column(name = "account_mode", nullable = false, updatable = false)
    private AccountMode accountMode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private PaymentMethod method;

    /** Mobile money: the network the number belongs to (MTN / AIRTEL). Card: the card processor. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private ProviderCode provider;

    /** Executed by the mock provider rather than the real network. */
    @Column(nullable = false, updatable = false)
    private boolean simulated;

    @Column(name = "provider_ref", updatable = false)
    private String providerRef;

    @Column(name = "provider_status")
    private String providerStatus;

    @Column(name = "provider_transaction_id")
    private String providerTransactionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    @Column(nullable = false, updatable = false)
    private long amount;

    @Column(nullable = false, updatable = false)
    private String currency;

    /** Null for a card payment. */
    @Column(updatable = false)
    private String msisdn;

    /**
     * What the card processor reported about the card, once it has: the brand and the last four digits. Nothing
     * else about a card is ever held here.
     */
    @Column(name = "card_brand")
    private String cardBrand;

    @Column(name = "card_last4")
    private String cardLast4;

    /** Card payments: the processor's hosted page the payer is sent to. */
    @Column(name = "redirect_url")
    private String redirectUrl;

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

    /** The checkout session that started this payment; null for payments requested with a phone number. */
    @Column(name = "checkout_session_id", updatable = false)
    private UUID checkoutSessionId;

    @Column(name = "failure_reason")
    private String failureReason;

    @Column(name = "check_count", nullable = false)
    private int checkCount;

    @Column(name = "last_checked_at")
    private Instant lastCheckedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /** Our fee and the VAT on it, fixed when the payment succeeds (null before then, and for older payments). */
    @Column(name = "fee_amount")
    private Long feeAmount;

    @Column(name = "vat_amount")
    private Long vatAmount;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private long version;

    protected Payment() {}

    public record NewPayment(UUID merchantId, ApiEnvironment environment, AccountMode accountMode,
                             ProviderCode provider, boolean simulated, long amount, String currency, Msisdn msisdn,
                             String merchantReference, String idempotencyKey, String requestHash,
                             String description, String callbackUrl, UUID checkoutSessionId) {}

    public static Payment create(NewPayment n, Instant now) {
        Payment p = new Payment();
        p.id = Ids.newId();
        p.merchantId = n.merchantId();
        p.environment = n.environment();
        p.accountMode = n.accountMode();
        p.method = PaymentMethod.MOBILE_MONEY;
        p.provider = n.provider();
        p.simulated = n.simulated();
        // Our own unique reference, known before calling the provider (MTN X-Reference-Id / Airtel transaction id).
        p.providerRef = Ids.newId().toString();
        p.status = PaymentStatus.CREATED;
        p.amount = n.amount();
        p.currency = n.currency();
        p.msisdn = n.msisdn().value();
        p.merchantReference = n.merchantReference();
        p.idempotencyKey = n.idempotencyKey();
        p.requestHash = n.requestHash();
        p.description = n.description();
        p.callbackUrl = n.callbackUrl();
        p.checkoutSessionId = n.checkoutSessionId();
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    /** A card payment: no phone number, and {@code processor} is stored as the payment's provider. */
    public record NewCardPayment(UUID merchantId, ApiEnvironment environment, AccountMode accountMode,
                                 ProviderCode processor, boolean simulated, long amount, String currency,
                                 String merchantReference, String idempotencyKey, String requestHash,
                                 String description, String callbackUrl, UUID checkoutSessionId) {}

    public static Payment createCard(NewCardPayment n, Instant now) {
        // Card money has its books (V18), but there is no real card processor yet: TEST only until the
        // Flutterwave adapter exists.
        if (n.environment() != ApiEnvironment.TEST) {
            throw new IllegalStateException("Card payments can only be TEST payments");
        }
        Payment p = new Payment();
        p.id = Ids.newId();
        p.merchantId = n.merchantId();
        p.environment = n.environment();
        p.accountMode = n.accountMode();
        p.method = PaymentMethod.CARD;
        p.provider = n.processor();
        p.simulated = n.simulated();
        // The reference the processor knows the payment by (Flutterwave's tx_ref, for one).
        p.providerRef = Ids.newId().toString();
        p.status = PaymentStatus.CREATED;
        p.amount = n.amount();
        p.currency = n.currency();
        p.merchantReference = n.merchantReference();
        p.idempotencyKey = n.idempotencyKey();
        p.requestHash = n.requestHash();
        p.description = n.description();
        p.callbackUrl = n.callbackUrl();
        p.checkoutSessionId = n.checkoutSessionId();
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    /** Moves to {@code target}; returns false (and changes nothing) if the transition is not allowed. */
    boolean transitionTo(PaymentStatus target, Instant now) {
        if (!status.canTransitionTo(target)) {
            return false;
        }
        status = target;
        updatedAt = now;
        if (target.isFinal()) {
            completedAt = now;
        }
        if (target == PaymentStatus.SUCCESSFUL) {
            failureReason = null;
        }
        return true;
    }

    void recordProviderState(String rawStatus, String providerTransactionId, String failureReason, Instant now) {
        if (rawStatus != null) {
            this.providerStatus = truncate(rawStatus, 64);
        }
        if (providerTransactionId != null) {
            this.providerTransactionId = truncate(providerTransactionId, 128);
        }
        if (failureReason != null) {
            this.failureReason = truncate(failureReason, 512);
        }
        this.updatedAt = now;
    }

    void recordCard(CardDetails card, Instant now) {
        this.cardBrand = card.brand();
        this.cardLast4 = card.last4();
        this.updatedAt = now;
    }

    void recordHostedPage(String redirectUrl, Instant now) {
        this.redirectUrl = redirectUrl;
        this.updatedAt = now;
    }

    void markChecked(Instant now) {
        this.checkCount++;
        this.lastCheckedAt = now;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** Null for a card payment. */
    public Msisdn msisdn() { return msisdn == null ? null : new Msisdn(msisdn); }

    /** Null until the processor has reported the card, and always for mobile money. */
    public CardDetails card() {
        return CardDetails.ofNullable(cardBrand, cardLast4);
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public ApiEnvironment getEnvironment() { return environment; }
    public AccountMode getAccountMode() { return accountMode; }
    public PaymentMethod getMethod() { return method; }
    public ProviderCode getProvider() { return provider; }
    public boolean isSimulated() { return simulated; }
    public String getProviderRef() { return providerRef; }
    public String getProviderStatus() { return providerStatus; }
    public String getProviderTransactionId() { return providerTransactionId; }
    public PaymentStatus getStatus() { return status; }
    public long getAmount() { return amount; }
    public String getCurrency() { return currency; }
    public String getMsisdn() { return msisdn; }
    public String getRedirectUrl() { return redirectUrl; }
    public String getMerchantReference() { return merchantReference; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
    public String getDescription() { return description; }
    public String getCallbackUrl() { return callbackUrl; }
    public UUID getCheckoutSessionId() { return checkoutSessionId; }
    public String getFailureReason() { return failureReason; }
    public int getCheckCount() { return checkCount; }
    public Instant getLastCheckedAt() { return lastCheckedAt; }
    public Instant getCompletedAt() { return completedAt; }
    public Long getFeeAmount() { return feeAmount; }
    public Long getVatAmount() { return vatAmount; }

    public void recordFee(long fee, long vat) {
        this.feeAmount = fee;
        this.vatAmount = vat;
    }

    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public long getVersion() { return version; }
}
