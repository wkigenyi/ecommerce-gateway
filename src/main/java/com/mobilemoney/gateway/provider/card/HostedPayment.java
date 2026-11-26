package com.mobilemoney.gateway.provider.card;

/**
 * A hosted payment page the processor created.
 *
 * @param redirectUrl the page to send the payer to (http or https)
 * @param rawStatus   the processor's own status for the new payment, kept for support
 */
public record HostedPayment(String redirectUrl, String rawStatus) {}
