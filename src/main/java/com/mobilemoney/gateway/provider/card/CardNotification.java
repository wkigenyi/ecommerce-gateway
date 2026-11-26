package com.mobilemoney.gateway.provider.card;

/**
 * What a processor's notification says, read without trusting it. It is only ever a hint: the payment's state
 * is re-read from the processor before anything changes.
 *
 * @param reference              our reference for the payment ({@link HostedPaymentRequest#reference})
 * @param claimedStatus          the status the notification gives, for the audit trail
 * @param processorTransactionId the processor's id for the charge, or null
 */
public record CardNotification(String reference, String claimedStatus, String processorTransactionId) {}
