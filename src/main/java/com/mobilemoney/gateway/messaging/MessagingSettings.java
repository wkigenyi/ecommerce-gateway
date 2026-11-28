package com.mobilemoney.gateway.messaging;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.crypto.SecretCipher;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;

/**
 * Which email and SMS provider messages go through, per channel: the console's ({@code messaging_settings}), else
 * the environment's ({@link MessagingProperties}). Like the Fineract connection: secrets are stored encrypted and
 * never shown (only whether one is set), a change is saved only after a test message reaches the admin's own
 * address or number, and every change is kept with who made it.
 */
@Service
public class MessagingSettings {

    private static final Logger log = LoggerFactory.getLogger(MessagingSettings.class);

    public enum Source { ENVIRONMENT, CONSOLE }

    /** What messages go through, with the secret (never leaves the gateway). */
    public record Config(MessagingChannel channel, MessagingProvider provider, Map<String, String> settings,
                         String secret, Source source, Instant updatedAt, String updatedBy) {
        @Override
        public String toString() {
            return "Config[" + channel + " " + provider + " " + settings + " from " + source + "]";
        }
    }

    /** What an admin sees: the settings and whether a secret is set. */
    public record View(MessagingChannel channel, MessagingProvider provider, Map<String, String> settings,
                       boolean secretSet, Source source, Instant updatedAt, String updatedBy,
                       List<MessagingProvider> providers) {}

    /** {@code secret}: null or empty keeps the one in force (when the provider is the same). */
    public record Candidate(MessagingProvider provider, Map<String, String> settings, String secret) {}

    public record Change(UUID id, MessagingChannel channel, String action, MessagingProvider provider,
                         Map<String, Object> changes, boolean secretChanged, String changedBy, Instant changedAt) {}

    private final JdbcClient jdbc;
    private final MessagingProperties props;
    private final SecretCipher cipher;
    private final Messengers messengers;
    private final JsonMapper json;
    private final Clock clock;

    public MessagingSettings(JdbcClient jdbc, MessagingProperties props, SecretCipher cipher, Messengers messengers,
                             JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.props = props;
        this.cipher = cipher;
        this.messengers = messengers;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Config current(MessagingChannel channel) {
        return jdbc.sql("select * from messaging_settings where channel = :c").param("c", channel.name())
                .query((rs, n) -> {
                    String enc = rs.getString("secret_encrypted");
                    return new Config(channel, MessagingProvider.valueOf(rs.getString("provider")),
                            readMap(rs.getString("settings")), enc == null ? null : cipher.decrypt(enc),
                            Source.CONSOLE, rs.getTimestamp("updated_at").toInstant(), rs.getString("updated_by"));
                })
                .optional().orElseGet(() -> environment(channel));
    }

    public View view(MessagingChannel channel) {
        Config c = current(channel);
        return new View(channel, c.provider(), c.settings(), c.secret() != null && !c.secret().isBlank(), c.source(),
                c.updatedAt(), c.updatedBy(), providersFor(channel));
    }

    /** Sends a test message through the candidate (or what is in force, when null) to {@code recipient}. */
    public String test(MessagingChannel channel, Candidate candidate, String recipient) {
        Config c = candidate == null ? current(channel) : resolve(channel, candidate);
        return trySend(c, recipient, "Test");
    }

    /** Saves the candidate once a test message to {@code testRecipient} went through. */
    @Transactional
    public View save(MessagingChannel channel, Candidate candidate, String testRecipient, String who) {
        Config next = resolve(channel, candidate);
        if (next.provider() != MessagingProvider.NONE) {
            trySend(next, testRecipient, "Not saved");
        }
        Config before = current(channel);
        Instant now = clock.instant();
        jdbc.sql("""
                        insert into messaging_settings (channel, provider, settings, secret_encrypted, updated_at,
                                                        updated_by)
                        values (:c, :p, :s, :secret, :now, :by)
                        on conflict (channel) do update set provider = excluded.provider, settings = excluded.settings,
                            secret_encrypted = excluded.secret_encrypted, updated_at = excluded.updated_at,
                            updated_by = excluded.updated_by
                        """)
                .param("c", channel.name()).param("p", next.provider().name())
                .param("s", json.writeValueAsString(next.settings()))
                .param("secret", next.secret() == null ? null : cipher.encrypt(next.secret()))
                .param("now", Timestamp.from(now)).param("by", who)
                .update();
        record(before, next, "SAVED", who, now);
        log.info("{} messaging set to {} by {}", channel, next.provider(), who);
        return view(channel);
    }

    /** Back to the environment's provider (no test: it is the deployment's own). */
    @Transactional
    public View reset(MessagingChannel channel, String who) {
        Config before = current(channel);
        if (before.source() == Source.ENVIRONMENT) {
            return view(channel);
        }
        jdbc.sql("delete from messaging_settings where channel = :c").param("c", channel.name()).update();
        record(before, environment(channel), "RESET", who, clock.instant());
        return view(channel);
    }

    @Transactional(readOnly = true)
    public List<Change> changes(int limit) {
        return jdbc.sql("select * from messaging_settings_changes order by changed_at desc, id desc limit :l")
                .param("l", limit)
                .query((rs, n) -> new Change(rs.getObject("id", UUID.class),
                        MessagingChannel.valueOf(rs.getString("channel")), rs.getString("action"),
                        MessagingProvider.valueOf(rs.getString("provider")), readObjectMap(rs.getString("changes")),
                        rs.getBoolean("secret_changed"), rs.getString("changed_by"),
                        rs.getTimestamp("changed_at").toInstant()))
                .list();
    }

    private String trySend(Config c, String recipient, String what) {
        if (recipient == null || recipient.isBlank()) {
            throw ApiException.invalidField("testRecipient", "an address or number to send the test to is required");
        }
        try {
            return messengers.send(c, recipient.trim(), "Test message from the payment gateway",
                    "This is a test message from the payment gateway. If you received it, "
                            + c.channel().name().toLowerCase() + " through " + c.provider() + " works.");
        } catch (Messengers.Failure e) {
            throw new ApiException(ErrorCode.CONNECTION_CHECK_FAILED, what + ": " + e.getMessage());
        }
    }

    private Config resolve(MessagingChannel channel, Candidate c) {
        if (c.provider() == null) {
            throw ApiException.invalidField("provider", "is required");
        }
        if (!c.provider().fits(channel)) {
            throw ApiException.invalidField("provider", c.provider() + " does not send " + channel);
        }
        Map<String, String> settings = new LinkedHashMap<>(c.provider().defaults);
        if (c.settings() != null) {
            for (Map.Entry<String, String> e : c.settings().entrySet()) {
                if (!c.provider().keys.contains(e.getKey())) {
                    throw ApiException.invalidField("settings." + e.getKey(), "is not a " + c.provider() + " setting");
                }
                if (e.getValue() != null && !e.getValue().isBlank()) {
                    settings.put(e.getKey(), e.getValue().trim());
                }
            }
        }
        for (String required : c.provider().required) {
            if (!settings.containsKey(required)) {
                throw ApiException.invalidField("settings." + required, "is required for " + c.provider());
            }
        }
        if (settings.containsKey("port") && !settings.get("port").matches("\\d{1,5}")) {
            throw ApiException.invalidField("settings.port", "must be a port number");
        }
        Config before = current(channel);
        String secret = c.secret() != null && !c.secret().isEmpty() ? c.secret()
                : before.provider() == c.provider() ? before.secret() : null;
        if (c.provider().hasSecret && (secret == null || secret.isBlank())
                && !(c.provider() == MessagingProvider.SMTP && !settings.containsKey("username"))) {
            throw ApiException.invalidField("secret", "is required for " + c.provider());
        }
        return new Config(channel, c.provider(), settings, c.provider().hasSecret ? secret : null, Source.CONSOLE,
                null, null);
    }

    private Config environment(MessagingChannel channel) {
        MessagingProperties.Channel e = props.channel(channel);
        MessagingProvider p;
        try {
            p = MessagingProvider.valueOf(e.provider().trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            log.error("gateway.messaging.{}.provider '{}' is unknown; nothing is sent", channel.name().toLowerCase(),
                    e.provider());
            p = MessagingProvider.NONE;
        }
        if (!p.fits(channel)) {
            p = MessagingProvider.NONE;
        }
        Map<String, String> settings = new LinkedHashMap<>(p.defaults);
        if (e.settings() != null) {
            e.settings().forEach((k, v) -> {
                if (v != null && !v.isBlank()) {
                    settings.put(k, v.trim());
                }
            });
        }
        return new Config(channel, p, settings, blank(e.secret()) ? null : e.secret(), Source.ENVIRONMENT, null, null);
    }

    private void record(Config before, Config after, String action, String who, Instant now) {
        Map<String, Object> changes = new LinkedHashMap<>();
        if (before.provider() != after.provider()) {
            changes.put("provider", List.of(before.provider().name(), after.provider().name()));
        }
        java.util.Set<String> keys = new java.util.TreeSet<>(before.settings().keySet());
        keys.addAll(after.settings().keySet());
        for (String k : keys) {
            if (!Objects.equals(before.settings().get(k), after.settings().get(k))) {
                changes.put(k, java.util.Arrays.asList(before.settings().get(k), after.settings().get(k)));
            }
        }
        jdbc.sql("""
                        insert into messaging_settings_changes (id, channel, action, provider, changes, secret_changed,
                                                                changed_by, changed_at)
                        values (:id, :c, :a, :p, :changes, :secretChanged, :by, :now)
                        """)
                .param("id", Ids.newId()).param("c", after.channel().name()).param("a", action)
                .param("p", after.provider().name()).param("changes", json.writeValueAsString(changes))
                .param("secretChanged", !Objects.equals(before.secret(), after.secret())).param("by", who)
                .param("now", Timestamp.from(now))
                .update();
    }

    private static List<MessagingProvider> providersFor(MessagingChannel channel) {
        return java.util.Arrays.stream(MessagingProvider.values()).filter(p -> p.fits(channel)).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> readMap(String text) {
        return new LinkedHashMap<>(json.readValue(text, Map.class));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readObjectMap(String text) {
        return json.readValue(text, Map.class);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
