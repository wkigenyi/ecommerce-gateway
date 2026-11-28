package com.mobilemoney.gateway.messaging;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The environment's email and SMS providers ({@code gateway.messaging}), the defaults until an admin sets others
 * under Settings ({@link MessagingSettings}); and when invoice reminders go out.
 *
 * @param email     provider NONE or SMTP, its settings (host, port, username, start-tls, from-address,
 *                  from-name) and secret (the SMTP password)
 * @param sms       provider NONE or AFRICAS_TALKING, its settings (username, sender-id, base-url) and secret
 *                  (the API key)
 * @param reminders days before the due date for the first reminder
 */
@ConfigurationProperties("gateway.messaging")
public record MessagingProperties(Channel email, Channel sms, Reminders reminders) {

    public record Channel(@DefaultValue("NONE") String provider, Map<String, String> settings, String secret) {}

    public record Reminders(@DefaultValue("3") int daysBefore) {}

    Channel channel(MessagingChannel c) {
        Channel ch = c == MessagingChannel.EMAIL ? email : sms;
        return ch == null ? new Channel("NONE", Map.of(), null) : ch;
    }

    public int reminderDaysBefore() {
        return reminders == null ? 3 : Math.max(0, reminders.daysBefore());
    }
}
