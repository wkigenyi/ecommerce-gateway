package com.mobilemoney.gateway.checkout;

/**
 * Where a checkout session stands. Not stored: {@link CheckoutSession#status} works it out from the session
 * and its latest payment.
 */
public enum CheckoutStatus {
    /** Waiting for the payer to enter a number, or the last attempt failed and they may try again. */
    OPEN,
    /** A payment is waiting for the payer's approval. */
    PENDING,
    /** A payment succeeded. Final. */
    PAID,
    /** Nobody paid in time. No new attempts; a payment started in time can still turn it PAID. */
    EXPIRED,
    /** The merchant closed it. No new attempts; a payment started before can still turn it PAID. */
    CANCELLED
}
