package com.mobilemoney.gateway.payment;

import java.time.Clock;
import java.time.Duration;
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
import com.mobilemoney.gateway.settings.PlatformSettings;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderNotification;
import com.mobilemoney.gateway.provider.ProviderOutcome;
import com.mobilemoney.gateway.provider.ProviderResult;
import com.mobilemoney.gateway.provider.card.CardDetails;
import com.mobilemoney.gateway.provider.card.CardPaymentStatus;
import com.mobilemoney.gateway.provider.card.HostedPayment;

/**
 * The single place where provider results change a payment's status. Every change happens under a row lock,
 * is recorded in payment_events, and (for final statuses) publishes {@link PaymentFinalized} in the same
 * transaction. Mobile money and card payments are the same from here on; only who is asked differs.
 */
@Service
public class PaymentStatusService {

    private static final Logger log = LoggerFactory.getLogger(PaymentStatusService.class);

    /** Raw status recorded when we don't know whether the provider received our request. */
    public static final String INITIATION_UNCERTAIN = "INITIATION_UNCERTAIN";

    /** Raw status recorded when a card processor reports a success for another amount than was asked for. */
    public static final String AMOUNT_MISMATCH = "AMOUNT_MISMATCH";

    private final PaymentRepository payments;
    private final ProviderSelector selector;
    private final CardProcessorSelector cardSelector;
    private final PaymentEventRecorder events;
    private final ApplicationEventPublisher publisher;
    private final TransactionTemplate tx;
    private final GatewayProperties props;
    private final Clock clock;
    private final PlatformSettings settings;

    public PaymentStatusService(PaymentRepository payments, ProviderSelector selector,
                                CardProcessorSelector cardSelector, PaymentEventRecorder events,
                                ApplicationEventPublisher publisher, TransactionTemplate tx,
                                GatewayProperties props, Clock clock, PlatformSettings settings) {
        this.settings = settings;
        this.payments = payments;
        this.selector = selector;
        this.cardSelector = cardSelector;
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
     * Asks the provider (the card processor, for a card payment) for the payment's current status and applies
     * it. Safe to call repeatedly and concurrently. Returns the payment as stored afterwards.
     */
    public Payment refresh(UUID paymentId) {
        Payment p = payments.findById(paymentId).orElseThrow(() -> ApiException.notFound("Payment"));
        if (p.getStatus().isTerminal()) {
            return p;
        }
        ProviderResult result;
        CardDetails card = null;
        try {
            if (p.getMethod() == PaymentMethod.CARD) {
                var selection = cardSelector.selectFor(p);
                CardPaymentStatus s = selection.adapter().checkStatus(p.getProviderRef(), selection.credentials());
                result = cardResult(p, s);
                card = s.card();
            } else {
                var selection = selector.selectFor(p);
                result = selection.adapter().checkStatus(p.getProviderRef(), selection.credentials());
            }
        } catch (ProviderException | ApiException e) {
            log.warn("Status check failed for payment {}: {}", paymentId, e.getMessage());
            tx.executeWithoutResult(s -> {
                payments.findByIdForUpdate(paymentId).ifPresent(locked -> locked.markChecked(clock.instant()));
                events.record(paymentId, PaymentEventRecorder.Type.STATUS_CHECK,
                        Map.of("error", String.valueOf(e.getMessage())));
            });
            return payments.findById(paymentId).orElseThrow();
        }
        return apply(paymentId, result, card, true);
    }

    /**
     * A card processor's answer as a provider result. A success is only believed for the amount and currency
     * that were asked for; anything else fails the payment and is left for a person to sort out.
     */
    private static ProviderResult cardResult(Payment p, CardPaymentStatus s) {
        if (s.outcome() == ProviderOutcome.SUCCESSFUL
                && ((s.amount() != null && s.amount() != p.getAmount())
                || (s.currency() != null && !s.currency().equalsIgnoreCase(p.getCurrency())))) {
            log.error("Card payment {}: {} reports a success for {} {}, not the {} {} asked for. Not accepted; "
                            + "the payer may need a refund from the processor", p.getId(), p.getProvider(),
                    s.amount(), s.currency(), p.getAmount(), p.getCurrency());
            return ProviderResult.failed(AMOUNT_MISMATCH, "The card was charged a different amount than was asked for");
        }
        return new ProviderResult(s.outcome(), s.rawStatus(), s.reason(), s.processorTransactionId());
    }

    /** Result of the initiation call: the provider accepted the request (normally PENDING). */
    Payment applyInitiation(UUID paymentId, ProviderResult result) {
        return apply(paymentId, result, null, false);
    }

    /** The provider definitively refused the initiation request. */
    Payment applyInitiationRejected(UUID paymentId, ProviderException e) {
        return apply(paymentId, ProviderResult.failed(e.rawStatus(), e.getMessage()), null, false);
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

    /**
     * A card payment's hosted page exists: the payment now waits for the payer there. A page that arrives after
     * the payment stopped waiting (the payer gave it up while the processor was still answering) is not recorded,
     * so the payer is never sent to it; it is only noted, in case they reach it some other way.
     */
    Payment applyHostedPage(UUID paymentId, HostedPayment page) {
        return tx.execute(s -> {
            Payment p = payments.findByIdForUpdate(paymentId).orElseThrow();
            Instant now = clock.instant();
            if (p.getStatus() != PaymentStatus.CREATED && p.getStatus() != PaymentStatus.PENDING) {
                log.warn("Payment {}: hosted page arrived after the payment was {}; not offered to the payer",
                        p.getId(), p.getStatus());
                events.record(p.getId(), PaymentEventRecorder.Type.PROVIDER_CALL, detail("operation",
                        "createHostedPayment", "result", "late page ignored", "status", p.getStatus().name(),
                        "rawStatus", page.rawStatus()));
                return p;
            }
            p.recordHostedPage(page.redirectUrl(), now);
            p.recordProviderState(page.rawStatus(), null, null, now);
            transition(p, PaymentStatus.PENDING, now, detail("initiation", "hosted page created",
                    "rawStatus", page.rawStatus()));
            return p;
        });
    }

    /** The processor gave no hosted page, so the card payment can never be paid. */
    Payment applyNoHostedPage(UUID paymentId, String rawStatus, String reason) {
        return apply(paymentId, ProviderResult.failed(rawStatus, reason), null, false);
    }

    /** Marks a payment EXPIRED if it is still PENDING (used by the reconciliation job). */
    public Payment expire(UUID paymentId) {
        return expire(paymentId, null);
    }

    /**
     * Stops waiting for a payment that is still PENDING. As always, EXPIRED is not the end: a later result from
     * the provider still wins.
     *
     * @param reason why, for the audit trail; null for the usual timeout
     */
    public Payment expire(UUID paymentId, String reason) {
        return tx.execute(s -> {
            Payment p = payments.findByIdForUpdate(paymentId).orElseThrow();
            transition(p, PaymentStatus.EXPIRED, clock.instant(), detail("reason", reason != null ? reason
                    : "No final result from provider within " + pendingTimeout(p.getMethod())));
            return p;
        });
    }

    /**
     * How long a payment may wait before it is EXPIRED: a prompt on a phone times out sooner than a payer
     * filling in a card page.
     */
    public Duration pendingTimeout(PaymentMethod method) {
        return method == PaymentMethod.CARD ? settings.cardPendingTimeout()
                : props.payments().pendingTimeout();
    }

    private Payment apply(UUID paymentId, ProviderResult result, CardDetails card, boolean fromStatusCheck) {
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
            if (card != null && p.getMethod() == PaymentMethod.CARD) {
                // Before the transition, so the webhook it queues carries the card.
                p.recordCard(card, now);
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
        PaymentStatus waiting = p.getStatus() == PaymentStatus.CREATED ? PaymentStatus.PENDING : null;
        return switch (outcome) {
            case SUCCESSFUL -> PaymentStatus.SUCCESSFUL;
            case FAILED -> PaymentStatus.FAILED;
            case PENDING, AMBIGUOUS -> waiting;
            // A card processor knows nothing of a hosted page until the payer pays on it: that is waiting, and
            // the card timeout ends it. For mobile money a brand-new reference may not be visible at the
            // provider yet; only give up after a grace period.
            case NOT_FOUND -> p.getMethod() == PaymentMethod.CARD ? waiting
                    : p.getCreatedAt().plus(props.payments().recheckAfter()).isBefore(now)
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
