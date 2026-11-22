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
import org.springframework.transaction.support.TransactionTemplate;

import com.mobilemoney.gateway.billing.MerchantBilling;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.metrics.GatewayMetrics;
import com.mobilemoney.gateway.common.crypto.Hashing;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.WebhookUrls;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderRequest;
import com.mobilemoney.gateway.provider.ProviderResult;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * Creates payments. Flow: validate, check idempotency, pick adapter and credentials, save as CREATED
 * (committed), call the provider outside any transaction, then record the result.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    public record CreateCommand(long amount, String currency, String msisdn, ProviderCode provider,
                                String merchantReference, String description, String callbackUrl) {}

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

    public PaymentService(PaymentRepository payments, MerchantService merchants, NetworkRouter router,
                          ProviderSelector selector, PaymentStatusService status, PaymentEventRecorder events,
                          TransactionTemplate tx, GatewayProperties props, Clock clock, GatewayMetrics metrics,
                          MerchantBilling billing) {
        this.billing = billing;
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
        String key = validateIdempotencyKey(idempotencyKey);
        Merchant merchant = merchants.get(principal.merchantId());
        Msisdn msisdn = Msisdn.parse(cmd.msisdn());
        String currency = cmd.currency() == null ? props.payments().currency() : cmd.currency().trim().toUpperCase();
        String reference = cmd.merchantReference().trim();
        String callbackUrl = WebhookUrls.normalize(cmd.callbackUrl());
        String description = cmd.description() == null ? null : cmd.description().trim();
        String requestHash = Hashing.sha256Hex(String.join("|", String.valueOf(cmd.amount()), currency,
                msisdn.value(), String.valueOf(cmd.provider()), reference, Objects.toString(description, ""),
                Objects.toString(callbackUrl, "")));

        // 1. Idempotent replay.
        Optional<Payment> existing = payments.findByMerchantIdAndIdempotencyKey(merchant.getId(), key);
        if (existing.isPresent()) {
            return replay(existing.get(), requestHash);
        }

        // 1b. A merchant behind on its bills cannot start LIVE payments (replays above still answer).
        if (principal.environment() == ApiEnvironment.LIVE) {
            billing.blockedReason(merchant.getId()).ifPresent(reason -> {
                throw new ApiException(ErrorCode.BILLING_BLOCKED, "New LIVE payments are blocked: " + reason
                        + ". Pay the amount due to lift the block.");
            });
        }

        // 2. Validation that depends on configuration / merchant settings.
        validateAmountAndCurrency(cmd.amount(), currency, merchant);
        Optional<Payment> sameReference = payments.findByMerchantIdAndMerchantReference(merchant.getId(), reference);
        if (sameReference.isPresent()) {
            // A concurrent retry may have committed between the idempotency lookup and now.
            if (sameReference.get().getIdempotencyKey().equals(key)) {
                return replay(sameReference.get(), requestHash);
            }
            throw new ApiException(ErrorCode.DUPLICATE_REFERENCE,
                    "A payment with merchantReference '" + reference + "' already exists");
        }
        ProviderCode network = router.route(msisdn, cmd.provider());
        // The merchant's mode at request time decides credentials; it is snapshotted on the payment.
        var selection = selector.select(merchant.getId(), merchant.getAccountMode(), principal.environment(), network);

        // 3. Persist as CREATED before calling the provider, so we never lose track of a request we sent.
        Payment payment;
        try {
            payment = tx.execute(s -> {
                // Flush now: the audit event below is inserted via JDBC and references this row.
                Payment p = payments.saveAndFlush(Payment.create(new Payment.NewPayment(merchant.getId(),
                        principal.environment(), merchant.getAccountMode(), network, selection.simulated(),
                        cmd.amount(), currency, msisdn, reference, key, requestHash, description, callbackUrl),
                        clock.instant()));
                events.stateChange(p.getId(), null, PaymentStatus.CREATED,
                        Map.of("network", network.name(), "simulated", selection.simulated()));
                return p;
            });
        } catch (DataIntegrityViolationException race) {
            // A concurrent request with the same key or reference won.
            log.info("Payment insert conflicted for merchant {}: {}", merchant.getCode(),
                    race.getMostSpecificCause().getMessage());
            return payments.findByMerchantIdAndIdempotencyKey(merchant.getId(), key)
                    .map(p -> replay(p, requestHash))
                    .orElseThrow(() -> new ApiException(ErrorCode.DUPLICATE_REFERENCE,
                            "A payment with merchantReference '" + reference + "' already exists"));
        }

        metrics.paymentCreated(network, principal.environment(), selection.simulated());

        // 4. Call the provider (no transaction held, no automatic retry).
        ProviderRequest request = new ProviderRequest(payment.getId(), payment.getProviderRef(), network,
                payment.getAmount(), payment.getCurrency(), msisdn, description,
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
        return new Created(result, false);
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

    private Created replay(Payment p, String requestHash) {
        if (!p.getRequestHash().equals(requestHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "Idempotency-Key was already used with a different request");
        }
        return new Created(p, true);
    }

    private void validateAmountAndCurrency(long amount, String currency, Merchant merchant) {
        if (!props.payments().currency().equals(currency)) {
            throw new ApiException(ErrorCode.UNSUPPORTED_CURRENCY,
                    "Only " + props.payments().currency() + " is supported");
        }
        long min = props.payments().minAmount();
        long max = props.payments().maxAmount();
        if (merchant.getMaxAmount() != null) {
            max = Math.min(max, merchant.getMaxAmount());
        }
        if (amount < min || amount > max) {
            throw new ApiException(ErrorCode.AMOUNT_LIMIT_EXCEEDED,
                    "Amount must be between " + min + " and " + max + " " + currency);
        }
    }

    private static String validateIdempotencyKey(String key) {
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
