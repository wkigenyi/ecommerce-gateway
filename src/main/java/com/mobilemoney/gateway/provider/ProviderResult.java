package com.mobilemoney.gateway.provider;

/**
 * @param outcome               normalised state
 * @param rawStatus             provider's own status/code, kept for support and reconciliation
 * @param reason                human-readable failure reason, if any
 * @param providerTransactionId the provider's transaction id once it exists (MTN financialTransactionId,
 *                              Airtel airtel_money_id)
 */
public record ProviderResult(ProviderOutcome outcome, String rawStatus, String reason, String providerTransactionId) {

    public static ProviderResult pending(String rawStatus) {
        return new ProviderResult(ProviderOutcome.PENDING, rawStatus, null, null);
    }

    public static ProviderResult successful(String rawStatus, String providerTransactionId) {
        return new ProviderResult(ProviderOutcome.SUCCESSFUL, rawStatus, null, providerTransactionId);
    }

    public static ProviderResult failed(String rawStatus, String reason) {
        return new ProviderResult(ProviderOutcome.FAILED, rawStatus, reason, null);
    }

    public static ProviderResult notFound() {
        return new ProviderResult(ProviderOutcome.NOT_FOUND, "NOT_FOUND", "Provider has no record of this payment",
                null);
    }
}
