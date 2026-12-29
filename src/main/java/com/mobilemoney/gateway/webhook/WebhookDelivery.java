package com.mobilemoney.gateway.webhook;

import java.time.Instant;
import java.util.UUID;

/** One row of webhook_outbox. {@code targetUrl}: where the last attempt went, null when there was no URL. */
public record WebhookDelivery(
        UUID id,
        UUID merchantId,
        UUID paymentId,
        String eventType,
        String targetUrl,
        String payload,
        Status status,
        int attempts,
        Instant nextAttemptAt,
        Integer lastResponseCode,
        String lastError,
        Instant createdAt,
        Instant deliveredAt) {

    /** SKIPPED: there was no URL to send it to. DEAD: given up on after the last retry. Both can be sent again. */
    public enum Status { PENDING, DELIVERED, DEAD, SKIPPED }

    WebhookDelivery to(String url) {
        return new WebhookDelivery(id, merchantId, paymentId, eventType, url, payload, status, attempts, nextAttemptAt,
                lastResponseCode, lastError, createdAt, deliveredAt);
    }
}
