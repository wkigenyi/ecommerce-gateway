package com.mobilemoney.gateway.provider.card;

import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Published by a processor that delivers its notifications in-process (the mock). Handled exactly like one
 * arriving over HTTP at {@code /callbacks/cards/{processor}}.
 */
public record InboundCardNotification(ProviderCode processor, InboundNotification notification) {}
