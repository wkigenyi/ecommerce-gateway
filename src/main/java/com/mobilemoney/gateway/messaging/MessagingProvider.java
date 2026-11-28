package com.mobilemoney.gateway.messaging;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The providers messages can go through, each for one channel, with the settings it takes (all strings) and
 * whether it has a secret. New providers (an email API, another SMS aggregator) are added here and in
 * {@link Messengers}.
 */
public enum MessagingProvider {

    /** Nothing is sent: messages are kept as SKIPPED. */
    NONE(null, List.of(), Set.of(), false, Map.of()),
    SMTP(MessagingChannel.EMAIL, List.of("host", "port", "username", "start-tls", "from-address", "from-name"),
            Set.of("host", "port", "from-address"), true, Map.of("port", "587", "start-tls", "true")),
    AFRICAS_TALKING(MessagingChannel.SMS, List.of("username", "sender-id", "base-url"), Set.of("username"), true,
            Map.of("base-url", "https://api.africastalking.com"));

    /** null for NONE, which fits either. */
    public final MessagingChannel channel;
    public final List<String> keys;
    public final Set<String> required;
    public final boolean hasSecret;
    public final Map<String, String> defaults;

    MessagingProvider(MessagingChannel channel, List<String> keys, Set<String> required, boolean hasSecret,
                      Map<String, String> defaults) {
        this.channel = channel;
        this.keys = keys;
        this.required = required;
        this.hasSecret = hasSecret;
        this.defaults = defaults;
    }

    public boolean fits(MessagingChannel c) {
        return channel == null || channel == c;
    }
}
