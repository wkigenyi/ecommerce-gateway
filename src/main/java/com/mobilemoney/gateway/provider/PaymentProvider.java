package com.mobilemoney.gateway.provider;

/**
 * Adapter for one mobile money provider's collection (request-to-pay) API.
 *
 * <p>Implementations must be safe to call outside a DB transaction and must not retry
 * {@link #requestToPay} on their own: retrying a payment initiation risks double-charging.
 * Status checks are idempotent and may be retried.
 */
public interface PaymentProvider {

    /** Which adapter this is. The mock adapter reports {@link ProviderCode#MOCK}. */
    ProviderCode code();

    /**
     * Ask the provider to prompt the customer. Normally returns {@link ProviderOutcome#PENDING}.
     *
     * @throws ProviderException with {@link ProviderException.Kind#REJECTED} when the provider definitively
     *         refused the request (safe to mark the payment FAILED), or {@link ProviderException.Kind#UNAVAILABLE}
     *         when the outcome is unknown (network error, timeout, 5xx): the request may have been received.
     */
    ProviderResult requestToPay(ProviderRequest request, ProviderCredentials credentials);

    /** Look up the current state of a payment by the reference we sent with {@link #requestToPay}. */
    ProviderResult checkStatus(String providerRef, ProviderCredentials credentials);
}
