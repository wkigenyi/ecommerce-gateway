package com.mobilemoney.gateway.api.v1;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.webhook.WebhookEnqueuer;
import com.mobilemoney.gateway.webhook.WebhookOutbox;

/** Lets merchants check their webhook endpoint and signature verification. */
@RestController
@RequestMapping("/api/v1/webhooks")
class WebhookTestController {

    /** {@code attempts} above 0 with status PENDING: the last attempt failed and will be repeated. */
    record DeliveryResponse(UUID webhookId, String event, UUID paymentId, WebhookDelivery.Status status, int attempts,
                            Integer lastResponseCode, String lastError, Instant createdAt, Instant deliveredAt) {}

    private final WebhookEnqueuer enqueuer;
    private final WebhookOutbox outbox;

    WebhookTestController(WebhookEnqueuer enqueuer, WebhookOutbox outbox) {
        this.enqueuer = enqueuer;
        this.outbox = outbox;
    }

    @PostMapping("/test")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, UUID> sendTest(@CurrentMerchant MerchantPrincipal merchant) {
        return Map.of("webhookId", enqueuer.enqueueTest(merchant.merchantId(), merchant.environment()));
    }

    /** How one webhook went, for example a test: whether the merchant's server accepted it. */
    @GetMapping("/{id}")
    DeliveryResponse delivery(@CurrentMerchant MerchantPrincipal merchant, @PathVariable UUID id) {
        WebhookDelivery d = outbox.find(id)
                .filter(w -> w.merchantId().equals(merchant.merchantId())
                        && outbox.target(w.id()).environment() == merchant.environment())
                .orElseThrow(() -> ApiException.notFound("Webhook"));
        return new DeliveryResponse(d.id(), d.eventType(), d.paymentId(), d.status(), d.attempts(),
                d.lastResponseCode(), d.lastError(), d.createdAt(), d.deliveredAt());
    }
}
