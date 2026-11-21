package com.mobilemoney.gateway.provider;

import java.util.Map;
import java.util.UUID;

/**
 * Published when a provider tells us (callback, or the mock simulating one) that a payment changed.
 * The notification is only a hint: the payment's state is always re-read from the provider.
 *
 * @param detail what the callback claimed, for the audit trail (no secrets, no full MSISDNs)
 */
public record ProviderNotification(UUID paymentId, Map<String, Object> detail) {

    public ProviderNotification(UUID paymentId) {
        this(paymentId, Map.of());
    }
}
