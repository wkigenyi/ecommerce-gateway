package com.mobilemoney.gateway.provider.card;

import com.mobilemoney.gateway.provider.ProviderOutcome;

/**
 * What the processor says about a payment when asked.
 *
 * @param outcome                normalised state. {@link ProviderOutcome#NOT_FOUND} is normal for a hosted page
 *                               the payer has not paid on yet, and is treated as still waiting. Report
 *                               {@link ProviderOutcome#FAILED} only when nothing under this reference can succeed
 *                               any more: a payer who may still retry on the hosted page is PENDING
 * @param rawStatus              the processor's own status, kept for support and reconciliation
 * @param reason                 why it failed, in words a payer may read; never processor internals
 * @param processorTransactionId the processor's own id for the charge, once there is one
 * @param amount                 what the processor charged, or null if it does not say. A success for another
 *                               amount or currency than was asked for is not accepted
 * @param currency               the currency of {@code amount}, or null
 * @param card                   brand and last four digits, once the processor reports them
 */
public record CardPaymentStatus(ProviderOutcome outcome, String rawStatus, String reason,
                                String processorTransactionId, Long amount, String currency, CardDetails card) {

    public static CardPaymentStatus pending(String rawStatus) {
        return new CardPaymentStatus(ProviderOutcome.PENDING, rawStatus, null, null, null, null, null);
    }

    public static CardPaymentStatus notFound() {
        return new CardPaymentStatus(ProviderOutcome.NOT_FOUND, "NOT_FOUND", null, null, null, null, null);
    }

    public static CardPaymentStatus successful(String rawStatus, String processorTransactionId, long amount,
                                               String currency, CardDetails card) {
        return new CardPaymentStatus(ProviderOutcome.SUCCESSFUL, rawStatus, null, processorTransactionId, amount,
                currency, card);
    }

    public static CardPaymentStatus failed(String rawStatus, String reason, CardDetails card) {
        return new CardPaymentStatus(ProviderOutcome.FAILED, rawStatus, reason, null, null, null, card);
    }
}
