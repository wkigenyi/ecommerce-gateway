package com.mobilemoney.gateway.callback;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.payment.CardProcessorSelector;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.card.CardNotification;
import com.mobilemoney.gateway.provider.card.CardProcessor;
import com.mobilemoney.gateway.provider.card.CardProcessorRegistry;
import com.mobilemoney.gateway.provider.card.InboundCardNotification;
import com.mobilemoney.gateway.provider.card.InboundNotification;

/**
 * Handles a card processor's notification: find the payment it names, check it really came from the processor,
 * then have the payment's status re-read from the processor. The notification itself changes nothing, so a
 * duplicate, a late one or one that lies about the outcome can do no harm; one that fails the check does not
 * even cause a status check.
 *
 * <p>Nothing of the body is logged or stored: a real processor's notification carries card details. Only the
 * status it claims and the processor's transaction id go into the payment's audit trail.
 */
@Component
public class CardNotifications {

    private static final Logger log = LoggerFactory.getLogger(CardNotifications.class);

    public enum Result {
        /** A status check was queued (or the payment is already final and nothing needs doing). */
        ACCEPTED,
        /** Not a card processor enabled here. */
        UNKNOWN_PROCESSOR,
        /** Not a notification the adapter understands. */
        UNREADABLE,
        /** Names no card payment of this processor. Ignored. */
        UNKNOWN_PAYMENT,
        /** Did not come from the processor. Ignored. */
        NOT_AUTHENTIC
    }

    private final CardProcessorRegistry registry;
    private final CardProcessorSelector selector;
    private final PaymentRepository payments;
    private final CallbackProcessor processor;

    public CardNotifications(CardProcessorRegistry registry, CardProcessorSelector selector,
                             PaymentRepository payments, CallbackProcessor processor) {
        this.registry = registry;
        this.selector = selector;
        this.payments = payments;
        this.processor = processor;
    }

    /** A notification delivered in-process (the mock card processor). */
    @EventListener
    public void onInboundCardNotification(InboundCardNotification event) {
        receive(event.processor(), event.notification());
    }

    public Result receive(ProviderCode code, InboundNotification inbound) {
        CardProcessor adapter = registry.find(code).orElse(null);
        if (adapter == null) {
            return Result.UNKNOWN_PROCESSOR;
        }
        Optional<CardNotification> read = adapter.readNotification(inbound);
        if (read.isEmpty()) {
            log.warn("{} card notification with unreadable body ignored", code);
            return Result.UNREADABLE;
        }
        CardNotification n = read.get();
        Payment payment = payments.findByProviderAndProviderRef(code, n.reference())
                .filter(p -> p.getMethod() == PaymentMethod.CARD)
                .orElse(null);
        if (payment == null) {
            log.warn("{} card notification for an unknown payment ignored", code);
            return Result.UNKNOWN_PAYMENT;
        }
        boolean authentic;
        try {
            authentic = adapter.isAuthentic(inbound, selector.selectFor(payment).credentials());
        } catch (ApiException e) {
            // The credentials the payment was made with are gone, so there is nothing to check it against.
            // Reconciliation still re-checks the payment.
            log.warn("{} card notification for payment {} could not be checked: {}", code, payment.getId(),
                    e.getMessage());
            return Result.NOT_AUTHENTIC;
        }
        if (!authentic) {
            log.warn("{} card notification for payment {} did not come from the processor; ignored", code,
                    payment.getId());
            return Result.NOT_AUTHENTIC;
        }
        processor.submit(payment, detail(code, n));
        return Result.ACCEPTED;
    }

    /** What the processor claimed, for the audit trail. Never anything about the card. */
    private static Map<String, Object> detail(ProviderCode code, CardNotification n) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("provider", code.name());
        put(d, "status", n.claimedStatus());
        put(d, "processorTransactionId", n.processorTransactionId());
        return d;
    }

    private static void put(Map<String, Object> d, String key, String value) {
        if (value != null && !value.isBlank()) {
            d.put(key, value.length() > 100 ? value.substring(0, 100) : value);
        }
    }
}
