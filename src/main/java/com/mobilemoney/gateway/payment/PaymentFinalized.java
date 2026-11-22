package com.mobilemoney.gateway.payment;

import java.time.Instant;
import java.util.UUID;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Published inside the transaction that moved a payment to a final status (SUCCESSFUL, FAILED, EXPIRED),
 * so listeners (webhook outbox, accounting entries) commit atomically with the status change. The descriptive fields let
 * listeners such as metrics avoid reloading the payment.
 */
public record PaymentFinalized(UUID paymentId, UUID merchantId, PaymentStatus previousStatus, PaymentStatus status,
                               ProviderCode provider, ApiEnvironment environment, boolean simulated,
                               Instant createdAt, Instant finalizedAt) {}
