package com.mobilemoney.gateway.payment;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderNotification;
import com.mobilemoney.gateway.provider.ProviderOutcome;
import com.mobilemoney.gateway.provider.ProviderResult;

/**
 * The single place where provider results change a payment's status. Every change happens under a row lock,
 * is recorded in payment_events, and (for final statuses) publishes {@link PaymentFinalized} in the same
 * transaction.
 */
@Service
public class PaymentStatusService {

    private static final Logger log = LoggerFactory.getLogger(PaymentStatusService.class);

    /** Raw status recorded when we don't know whether the provider received our request. */
    public static final String INITIATION_UNCERTAIN = "INITIATION_UNCERTAIN";

    private final PaymentRepository payments;
    private final ProviderSelector selector;
    private final PaymentEventRecorder events;
    private final ApplicationEventPublisher publisher;
    private final TransactionTemplate tx;
    private final GatewayProperties props;
    private final Clock clock;

    public PaymentStatusService(PaymentRepository payments, ProviderSelector selector, PaymentEventRecorder events,
                                ApplicationEventPublisher publisher, TransactionTemplate tx,
                                GatewayProperties props, Clock clock) {
        this.payments = payments;
        this.selector = selector;
        this.events = events;
        this.publisher = publisher;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    /** Provider callback (or the mock simulating one): re-read the status from the provider. */
    @EventListener
    public void onProviderNotification(ProviderNotification notification) {
        events.record(notification.paymentId(), PaymentEventRecorder.Type.CALLBACK_RECEIVED, notification.detail());
        refresh(notification.paymentId());
    }

    /**
     * Asks the provider for the payment's current status and applies it. Safe to call repeatedly and
     * concurrently. Returns the payment as stored afterwards.
     */
    public Payment refresh(UUID paymentId) {
        Payment p = payments.findById(paymentId).orElseThrow(() -> ApiException.notFound("Payment"));
        if (p.getStatus().isTerminal()) {
            return p;
        }
        ProviderResult result;
        try {
            var selection = selector.selectFor(p);
            result = selection.adapter().checkStatus(p.getProviderRef(), selection.credentials());
        } catch (ProviderException | ApiException e) {
            log.warn("Status check failed for payment {}: {}", paymentId, e.getMessage());
            tx.executeWithoutResult(s -> {
                payments.findByIdForUpdate(paymentId).ifPresent(locked -> locked.markChecked(clock.instant()));
                events.record(paymentId, PaymentEventRecorder.Type.STATUS_CHECK,
                        Map.of("error", String.valueOf(e.getMessage())));
            });
            return payments.findById(paymentId).orElseThrow();
        }
        return apply(paymentId, result, true);
    }

    /** Result of the initiation call: the provider accepted the request (normally PENDING). */
    Payment applyInitiation(UUID paymentId, ProviderResult result) {
        return apply(paymentId, result, false);
    }

    /** The provider definitively refused the initiation request. */
    Payment applyInitiationRejected(UUID paymentId, ProviderException e) {
        return apply(paymentId, ProviderResult.failed(e.rawStatus(), e.getMessage()), false);
    }

    /** We don't know whether the provider got the request: wait for a callback / reconciliation. */
    Payment applyInitiationUncertain(UUID paymentId, String error) {
        return tx.execute(s -> {
            Payment p = payments.findByIdForUpdate(paymentId).orElseThrow();
            Instant now = clock.instant();
            p.recordProviderState(INITIATION_UNCERTAIN, null, null, now);
            transition(p, PaymentStatus.PENDING, now, detail("initiation", "uncertain", "error", error));
            return p;
        });
    }

    /** Marks a payment EXPIRED if it is still PENDING (used by the reconciliation job). */
    public Payment expire(UUID paymentId) {
        return tx.execute(s -> {
            Payment p = payments.findByIdForUpdate(paymentId).orElseThrow();
            transition(p, PaymentStatus.EXPIRED, clock.instant(),
                    detail("reason", "No final result from provider within " + props.payments().pendingTimeout()));
            return p;
        });
    }

    private Payment apply(UUID paymentId, ProviderResult result, boolean fromStatusCheck) {
        return tx.execute(s -> {
            Payment p = payments.findByIdForUpdate(paymentId).orElseThrow();
            Instant now = clock.instant();
            if (fromStatusCheck) {
                p.markChecked(now);
                events.record(paymentId, PaymentEventRecorder.Type.STATUS_CHECK,
                        detail("outcome", result.outcome().name(), "rawStatus", result.rawStatus()));
            }
            if (p.getStatus().isTerminal()) {
                return p; // already final; duplicate or late callback
            }
            PaymentStatus target = targetStatus(p, result, now);
            if (target == null) {
                return p;
            }
            p.recordProviderState(result.rawStatus(), result.providerTransactionId(),
                    target == PaymentStatus.FAILED ? result.reason() : null, now);
            transition(p, target, now, detail("outcome", result.outcome().name(), "rawStatus", result.rawStatus(),
                    "reason", result.reason()));
            return p;
        });
    }

    /** Maps a provider outcome to the status the payment should move to, or null for "no change". */
    private PaymentStatus targetStatus(Payment p, ProviderResult result, Instant now) {
        ProviderOutcome outcome = result.outcome();
        return switch (outcome) {
            case SUCCESSFUL -> PaymentStatus.SUCCESSFUL;
            case FAILED -> PaymentStatus.FAILED;
            case PENDING, AMBIGUOUS -> p.getStatus() == PaymentStatus.CREATED ? PaymentStatus.PENDING : null;
            // A brand-new reference may not be visible at the provider yet; only give up after a grace period.
            case NOT_FOUND -> p.getCreatedAt().plus(props.payments().recheckAfter()).isBefore(now)
                    ? PaymentStatus.FAILED : null;
        };
    }

    private void transition(Payment p, PaymentStatus target, Instant now, Map<String, Object> detail) {
        PaymentStatus from = p.getStatus();
        if (from == target || !p.transitionTo(target, now)) {
            return;
        }
        events.stateChange(p.getId(), from, target, detail);
        log.info("Payment {} {} -> {}", p.getId(), from, target);
        if (target.isFinal()) {
            publisher.publishEvent(new PaymentFinalized(p.getId(), p.getMerchantId(), from, target,
                    p.getProvider(), p.getEnvironment(), p.isSimulated(), p.getCreatedAt(), now));
        }
    }

    private static Map<String, Object> detail(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] != null) {
                m.put((String) kv[i], kv[i + 1]);
            }
        }
        return m;
    }
}
