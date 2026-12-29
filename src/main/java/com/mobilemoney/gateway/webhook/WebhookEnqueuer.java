package com.mobilemoney.gateway.webhook;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.api.v1.PaymentDtos.PaymentResponse;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantRepository;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentFinalized;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;

/**
 * Turns final payment statuses into webhook outbox rows, inside the transaction that changed the status.
 *
 * <p>Payload:
 * <pre>{"id": "&lt;delivery id&gt;", "type": "payment.succeeded", "createdAt": "...", "environment": "TEST",
 *  "data": { ...same shape as GET /api/v1/payments/{id}... }}</pre>
 */
@Component
public class WebhookEnqueuer {

    private static final Logger log = LoggerFactory.getLogger(WebhookEnqueuer.class);

    public static final String TEST_EVENT = "webhook.test";

    private final WebhookOutbox outbox;
    private final PaymentRepository payments;
    private final MerchantRepository merchants;
    private final ApplicationEventPublisher publisher;
    private final JsonMapper json;
    private final Clock clock;

    public WebhookEnqueuer(WebhookOutbox outbox, PaymentRepository payments, MerchantRepository merchants,
                           ApplicationEventPublisher publisher, JsonMapper json, Clock clock) {
        this.outbox = outbox;
        this.payments = payments;
        this.merchants = merchants;
        this.publisher = publisher;
        this.json = json;
        this.clock = clock;
    }

    /** Runs inside the status-change transaction: the outbox row commits (or rolls back) with it. */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onPaymentFinalized(PaymentFinalized event) {
        Payment p = payments.findById(event.paymentId()).orElseThrow();
        Merchant m = merchants.findById(p.getMerchantId()).orElseThrow();
        Optional<String> target = Optional.ofNullable(p.getCallbackUrl()).or(() -> Optional.ofNullable(m.getWebhookUrl()));
        if (target.isEmpty()) {
            log.info("No webhook URL for merchant {}; keeping {} for payment {} as SKIPPED", m.getCode(),
                    event.status(), p.getId());
        }
        enqueue(m.getId(), p.getId(), eventType(event.status()), target.orElse(null), p.getEnvironment(),
                PaymentResponse.of(p));
    }

    /** Queues a {@code webhook.test} event to the merchant's configured webhook URL. */
    @Transactional
    public UUID enqueueTest(UUID merchantId, ApiEnvironment environment) {
        Merchant m = merchants.findById(merchantId).orElseThrow(() -> ApiException.notFound("Merchant"));
        if (m.getWebhookUrl() == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "No webhook URL is configured for this merchant");
        }
        return enqueue(m.getId(), null, TEST_EVENT, m.getWebhookUrl(), environment,
                Map.of("message", "Test webhook from the mobile money gateway", "merchantCode", m.getCode()));
    }

    private UUID enqueue(UUID merchantId, UUID paymentId, String type, String targetUrl, ApiEnvironment env,
                         Object data) {
        Instant now = clock.instant();
        UUID id = Ids.newId();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("type", type);
        body.put("createdAt", now);
        body.put("environment", env);
        body.put("data", data);
        UUID stored = outbox.insertWithId(id, merchantId, paymentId, type, targetUrl, json.writeValueAsString(body),
                now);
        if (targetUrl != null) {
            publisher.publishEvent(new WebhookEnqueued(stored));
        }
        return stored;
    }

    static String eventType(PaymentStatus status) {
        return switch (status) {
            case SUCCESSFUL -> "payment.succeeded";
            case FAILED -> "payment.failed";
            case EXPIRED -> "payment.expired";
            default -> throw new IllegalArgumentException("Not a final status: " + status);
        };
    }
}
