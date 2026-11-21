package com.mobilemoney.gateway.provider;

import java.util.UUID;

/**
 * Published when a provider tells us (callback, or the mock simulating one) that a payment changed.
 * The notification is only a hint: the payment's state is always re-read from the provider.
 */
public record ProviderNotification(UUID paymentId) {}
