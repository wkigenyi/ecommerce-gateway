package com.mobilemoney.gateway.provider;

/** Normalised provider-side state of a payment. */
public enum ProviderOutcome {
    /** Customer has not approved yet (or the provider is still processing). */
    PENDING,
    SUCCESSFUL,
    FAILED,
    /** The provider has no record of the reference. */
    NOT_FOUND,
    /** The provider itself does not know the outcome yet (e.g. Airtel 'TA'); check again later. */
    AMBIGUOUS
}
