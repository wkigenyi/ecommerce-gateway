package com.mobilemoney.gateway.payment;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.billing.MerchantBilling;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settings.PlatformSettings;
import com.mobilemoney.gateway.common.metrics.GatewayMetrics;
import com.mobilemoney.gateway.common.crypto.Hashing;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.WebhookTargets;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderRequest;
import com.mobilemoney.gateway.provider.ProviderResult;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * Creates payments. Flow: validate, check idempotency, pick adapter and credentials, save as CREATED
 * (committed), call the provider outside any transaction, then record the result.
 *
 * <p>{@link #create} does all of it. A caller that must save the payment together with its own rows (a checkout
 * session) calls {@link #prepare} inside its transaction and {@link #initiate} after it has committed.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    /** {@code checkoutSessionId} is null for payments requested with a phone number. */
    public record CreateCommand(long amount, String currency, String msisdn, ProviderCode provider,
                                String merchantReference, String description, String callbackUrl,
                                UUID checkoutSessionId) {

        public CreateCommand(long amount, String currency, String msisdn, ProviderCode provider,
                             String merchantReference, String description, String callbackUrl) {
            this(amount, currency, msisdn, provider, merchantReference, description, callbackUrl, null);
        }
    }

    /**
     * A payment saved as CREATED and not yet sent to the provider, or (when {@code replayed}) the earlier payment
     * with the same Idempotency-Key, which must not be sent again.
     */
    public record Prepared(Payment payment, boolean replayed, ProviderSelector.Selection selection) {}

    /** {@code replayed} is true when an earlier request with the same Idempotency-Key is returned. */
    public record Created(Payment payment, boolean replayed) {}

    private final PaymentRepository payments;
    private final MerchantService merchants;
    private final NetworkRouter router;
    private final ProviderSelector selector;
    private final PaymentStatusService status;
    private final PaymentEventRecorder events;
    private final TransactionTemplate tx;
    private final GatewayProperties props;
    private final Clock clock;
    private final GatewayMetrics metrics;
    private final MerchantBilling billing;
    private final PlatformSettings settings;

    private final WebhookTargets webhookTargets;

    private final BookedPayments booked;

    public PaymentService(PaymentRepository payments, MerchantService merchants, NetworkRouter router,
                          ProviderSelector selector, PaymentStatusService status, PaymentEventRecorder events,
                          TransactionTemplate tx, GatewayProperties props, Clock clock, GatewayMetrics metrics,
                          MerchantBilling billing, PlatformSettings settings,
                          WebhookTargets webhookTargets, BookedPayments booked) {
        this.booked = booked;
        this.webhookTargets = webhookTargets;
        this.billing = billing;
        this.settings = settings;
        this.payments = payments;
        this.merchants = merchants;
        this.router = router;
        this.selector = selector;
        this.status = status;
        this.events = events;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
        this.metrics = metrics;
    }

    public Created create(MerchantPrincipal principal, String idempotencyKey, CreateCommand cmd) {
        Prepared prepared = prepare(principal, idempotencyKey, cmd);
        return prepared.replayed() ? new Created(prepared.payment(), true)
                : new Created(initiate(prepared), false);
    }

    /**
     * Steps 1 to 3: validates and saves the payment as CREATED. Joins the caller's transaction when there is
     * one; the provider must only be called ({@link #initiate}) once that has committed.
     */
    public Prepared prepare(MerchantPrincipal principal, String idempotencyKey, CreateCommand cmd) {
        String key = validateIdempotencyKey(idempotencyKey);
        Merchant merchant = merchants.get(principal.merchantId());
        Msisdn msisdn = Msisdn.parse(cmd.msisdn());
        String currency = cmd.currency() == null ? props.payments().currency() : cmd.currency().trim().toUpperCase();
        String reference = cmd.merchantReference().trim();
        String callbackUrl = webhookTargets.normalize("callbackUrl", cmd.callbackUrl(),
                principal.environment() == ApiEnvironment.LIVE);
        String description = cmd.description() == null ? null : cmd.description().trim();
        String requestHash = Hashing.sha256Hex(String.join("|", String.valueOf(cmd.amount()), currency,
                msisdn.value(), String.valueOf(cmd.provider()), reference, Objects.toString(description, ""),
                Objects.toString(callbackUrl, "")));

        // 1. Idempotent replay.
        Optional<Payment> existing = payments.findByMerchantIdAndIdempotencyKey(merchant.getId(), key);
        if (existing.isPresent()) {
            return replayed(existing.get(), requestHash);
        }

        // 1b. A merchant behind on its bills cannot start LIVE payments (replays above still answer).
        if (booked.billingApplies(principal.environment())) {
            billing.blockedReason(merchant.getId()).ifPresent(reason -> {
                throw new ApiException(ErrorCode.BILLING_BLOCKED, "New " + principal.environment()
                        + " payments are blocked: " + reason
                        + ". Pay the amount due to lift the block.");
            });
        }

        // 2. Validation that depends on configuration / merchant settings.
        validateAmountAndCurrency(cmd.amount(), currency, merchant);
        Optional<Payment> sameReference = payments.findByMerchantIdAndMerchantReference(merchant.getId(), reference);
        if (sameReference.isPresent()) {
            // A concurrent retry may have committed between the idempotency lookup and now.
            if (sameReference.get().getIdempotencyKey().equals(key)) {
                return replayed(sameReference.get(), requestHash);
            }
            throw duplicateReference(reference);
        }
        ProviderCode network = router.route(msisdn, cmd.provider());
        // The merchant's mode at request time decides credentials; it is snapshotted on the payment.
        var selection = selector.select(merchant.getId(), merchant.getAccountMode(), principal.environment(), network);

        // 3. Persist as CREATED before calling the provider, so we never lose track of a request we sent.
        // Inside a caller's transaction a failed insert has already doomed it, so it cannot look for the winner.
        boolean joined = TransactionSynchronizationManager.isActualTransactionActive();
        Payment payment;
        try {
            payment = tx.execute(s -> {
                // Flush now: the audit event below is inserted via JDBC and references this row.
                Payment p = payments.saveAndFlush(Payment.create(new Payment.NewPayment(merchant.getId(),
                        principal.environment(), merchant.getAccountMode(), network, selection.simulated(),
                        cmd.amount(), currency, msisdn, reference, key, requestHash, description, callbackUrl,
                        cmd.checkoutSessionId()), clock.instant()));
                events.stateChange(p.getId(), null, PaymentStatus.CREATED,
                        Map.of("network", network.name(), "simulated", selection.simulated()));
                return p;
            });
        } catch (DataIntegrityViolationException race) {
            // A concurrent request with the same key or reference won.
            log.info("Payment insert conflicted for merchant {}: {}", merchant.getCode(),
                    race.getMostSpecificCause().getMessage());
            if (joined) {
                throw duplicateReference(reference);
            }
            return payments.findByMerchantIdAndIdempotencyKey(merchant.getId(), key)
                    .map(p -> replayed(p, requestHash))
                    .orElseThrow(() -> duplicateReference(reference));
        }
        return new Prepared(payment, false, selection);
    }

    /**
     * Step 4: sends a prepared payment to the provider (no transaction held, no automatic retry) and records the
     * result. Returns the payment as stored afterwards.
     */
    public Payment initiate(Prepared prepared) {
        if (prepared.replayed()) {
            return prepared.payment();
        }
        Payment payment = prepared.payment();
        ProviderSelector.Selection selection = prepared.selection();
        ProviderCode network = payment.getProvider();
        // Counted here, not in prepare: by now the payment's row has committed.
        metrics.paymentCreated(network, payment.getEnvironment(), selection.simulated());
        ProviderRequest request = new ProviderRequest(payment.getId(), payment.getProviderRef(), network,
                payment.getAmount(), payment.getCurrency(), payment.msisdn(), payment.getDescription(),
                selection.simulated() ? null : callbackUrlFor(network));
        Payment result;
        try {
            ProviderResult r = selection.adapter().requestToPay(request, selection.credentials());
            recordCall(payment.getId(), "accepted", r.rawStatus(), null);
            result = status.applyInitiation(payment.getId(), r);
        } catch (ProviderException e) {
            recordCall(payment.getId(), e.kind().name().toLowerCase(), e.rawStatus(), e.getMessage());
            result = e.kind() == ProviderException.Kind.REJECTED
                    ? status.applyInitiationRejected(payment.getId(), e)
                    : status.applyInitiationUncertain(payment.getId(), e.getMessage());
        } catch (RuntimeException e) {
            // Unknown failure after (possibly) sending: treat as uncertain, never as failed.
            log.error("Unexpected error initiating payment {}", payment.getId(), e);
            recordCall(payment.getId(), "error", null, e.getClass().getSimpleName());
            result = status.applyInitiationUncertain(payment.getId(), e.getClass().getSimpleName());
        }
        return result;
    }

    public Payment get(MerchantPrincipal principal, UUID id) {
        return payments.findByIdAndMerchantIdAndEnvironment(id, principal.merchantId(), principal.environment())
                .orElseThrow(() -> ApiException.notFound("Payment"));
    }

    public Payment getByReference(MerchantPrincipal principal, String merchantReference) {
        return payments.findByMerchantIdAndEnvironmentAndMerchantReference(principal.merchantId(),
                        principal.environment(), merchantReference)
                .orElseThrow(() -> ApiException.notFound("Payment"));
    }

    static ApiException duplicateReference(String reference) {
        return new ApiException(ErrorCode.DUPLICATE_REFERENCE,
                "A payment with merchantReference '" + reference + "' already exists");
    }

    private Prepared replayed(Payment p, String requestHash) {
        if (!p.getRequestHash().equals(requestHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "Idempotency-Key was already used with a different request");
        }
        return new Prepared(p, true, null);
    }

    /** The currency and amount limits a payment for this merchant must meet. */
    public void validateAmountAndCurrency(long amount, String currency, Merchant merchant) {
        if (!props.payments().currency().equals(currency)) {
            throw new ApiException(ErrorCode.UNSUPPORTED_CURRENCY,
                    "Only " + props.payments().currency() + " is supported");
        }
        AmountLimits limits = limits(merchant);
        if (!limits.allows(amount)) {
            throw new ApiException(ErrorCode.AMOUNT_LIMIT_EXCEEDED,
                    "Amount must be between " + limits.min() + " and " + limits.max() + " " + currency);
        }
    }

    public AmountLimits limits(Merchant merchant) {
        return AmountLimits.of(settings.paymentMinAmount(), settings.paymentMaxAmount(), merchant.getMaxAmount());
    }

    public static String validateIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Idempotency-Key header must be 1-128 characters");
        }
        return key.trim();
    }

    private String callbackUrlFor(ProviderCode network) {
        String base = props.publicBaseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/callbacks/" + network.name().toLowerCase();
    }

    private void recordCall(UUID paymentId, String result, String rawStatus, String error) {
        var detail = new java.util.LinkedHashMap<String, Object>();
        detail.put("operation", "requestToPay");
        detail.put("result", result);
        if (rawStatus != null) detail.put("rawStatus", rawStatus);
        if (error != null) detail.put("error", error);
        events.record(paymentId, PaymentEventRecorder.Type.PROVIDER_CALL, detail);
    }
}
