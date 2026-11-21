package com.mobilemoney.gateway.payment;

import java.util.UUID;

/**
 * Published inside the transaction that moved a payment to a final status (SUCCESSFUL, FAILED, EXPIRED),
 * so listeners (webhook outbox, ledger) commit atomically with the status change.
 */
public record PaymentFinalized(UUID paymentId, UUID merchantId, PaymentStatus previousStatus, PaymentStatus status) {}
