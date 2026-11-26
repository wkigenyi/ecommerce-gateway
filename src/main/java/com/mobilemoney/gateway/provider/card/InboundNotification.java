package com.mobilemoney.gateway.provider.card;

import java.util.Locale;
import java.util.Map;

/**
 * A notification as it arrived, before anything about it is believed. The body can contain card details the
 * gateway must not keep (a real processor's does), so it is never logged or stored: {@link #toString} leaves it
 * out, and only what {@link CardProcessor#readNotification} picks from it goes any further.
 *
 * @param headers request headers, names in lower case
 * @param body    the raw request body
 */
public record InboundNotification(Map<String, String> headers, String body) {

    /** The header's value, or null. {@code name} in any case. */
    public String header(String name) {
        return headers.get(name.toLowerCase(Locale.ROOT));
    }

    @Override
    public String toString() {
        return "InboundNotification[" + (body == null ? 0 : body.length()) + " chars]";
    }
}
