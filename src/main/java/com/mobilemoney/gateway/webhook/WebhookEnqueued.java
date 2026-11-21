package com.mobilemoney.gateway.webhook;

import java.util.UUID;

/** Published when a delivery is queued; after commit it triggers an immediate delivery attempt. */
public record WebhookEnqueued(UUID deliveryId) {}
