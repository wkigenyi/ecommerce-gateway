package com.mobilemoney.gateway.admin.api;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.webhook.WebhookDispatcher;
import com.mobilemoney.gateway.webhook.WebhookEnqueued;
import com.mobilemoney.gateway.webhook.WebhookOutbox;

@RestController
@RequestMapping("/api/admin/webhooks")
class AdminWebhookController {

    /** Delivery as shown to admins: the signed payload is included, the secret never is. */
    record DeliveryResponse(UUID id, UUID merchantId, UUID paymentId, String eventType, String targetUrl,
                            WebhookDelivery.Status status, int attempts, Instant nextAttemptAt,
                            Integer lastResponseCode, String lastError, Instant createdAt, Instant deliveredAt,
                            String payload) {
        static DeliveryResponse of(WebhookDelivery d) {
            return new DeliveryResponse(d.id(), d.merchantId(), d.paymentId(), d.eventType(), d.targetUrl(),
                    d.status(), d.attempts(), d.nextAttemptAt(), d.lastResponseCode(), d.lastError(),
                    d.createdAt(), d.deliveredAt(), d.payload());
        }
    }

    private final WebhookOutbox outbox;
    private final WebhookDispatcher dispatcher;
    private final Clock clock;

    AdminWebhookController(WebhookOutbox outbox, WebhookDispatcher dispatcher, Clock clock) {
        this.outbox = outbox;
        this.dispatcher = dispatcher;
        this.clock = clock;
    }

    @GetMapping
    List<DeliveryResponse> list(@RequestParam(required = false) WebhookDelivery.Status status,
                                @RequestParam(required = false) UUID merchantId,
                                @RequestParam(required = false) UUID paymentId,
                                @RequestParam(defaultValue = "0") int page,
                                @RequestParam(defaultValue = "50") int size) {
        int limit = Math.clamp(size, 1, 200);
        return outbox.list(new WebhookOutbox.Filter(status, merchantId, paymentId), limit, Math.max(page, 0) * limit)
                .stream().map(DeliveryResponse::of).toList();
    }

    @GetMapping("/{id}")
    DeliveryResponse get(@PathVariable UUID id) {
        return outbox.find(id).map(DeliveryResponse::of).orElseThrow(() -> ApiException.notFound("Webhook delivery"));
    }

    /** Re-sends a delivery (typically a DEAD one) with a fresh retry schedule. */
    @PostMapping("/{id}/replay")
    DeliveryResponse replay(@PathVariable UUID id) {
        if (!outbox.replay(id, clock.instant())) {
            throw ApiException.notFound("Webhook delivery");
        }
        dispatcher.onEnqueued(new WebhookEnqueued(id));
        return get(id);
    }
}
