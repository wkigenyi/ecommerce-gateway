package com.mobilemoney.gateway.webhook;

import java.time.Instant;
import java.util.UUID;

/** One row of webhook_outbox. */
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

    public enum Status { PENDING, DELIVERED, DEAD }
}
