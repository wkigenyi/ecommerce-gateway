package com.mobilemoney.gateway.accounting.fineract;

import java.net.URI;
import java.net.URISyntaxException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.crypto.SecretCipher;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;

/**
 * The Fineract connection in force: one an admin saved in the console, else the environment's
 * ({@code FINERACT_*}). Fineract may live elsewhere than the gateway, so its address and service user can be
 * changed without a redeploy. Nothing is saved, and the environment is not gone back to, unless the
 * {@link FineractConnectionCheck} passes: above all, the new connection must reach the same books.
 *
 * <p>On a change, this instance repoints its client and runs set-up again at once; other instances notice
 * within {@link #REFRESH_INTERVAL}. Whether Fineract is used at all ({@code FINERACT_ENABLED}) and the tenant
 * time zone stay in the environment.
 */
@Service
public class FineractConnections {

    private static final Logger log = LoggerFactory.getLogger(FineractConnections.class);

    static final String REFRESH_INTERVAL = "30s";

    public enum Source { ENVIRONMENT, CONSOLE }

    /** An admin's entries. {@code password} null or blank: keep the one in force. Timeouts in seconds. */
    public record Candidate(String baseUrl, String tenant, String username, String password,
                            Integer connectTimeoutSeconds, Integer readTimeoutSeconds) {}

    /** The connection in force and where it came from; {@code updatedAt}/{@code updatedBy} for CONSOLE only. */
    public record Current(FineractConnection connection, Source source, Instant updatedAt, String updatedBy) {}

    /** One save or reset. {@code changes}: field to [old, new]; never the password. */
    public record Change(UUID id, String action, Map<String, Object> changes, boolean passwordChanged,
                         String fineractVersion, String changedBy, Instant changedAt) {}

    /** What a save or reset did: the connection now in force and the check that let it through. */
    public record Applied(Current current, FineractConnectionCheck.Report report) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final GatewayProperties props;
    private final SecretCipher cipher;
    private final FineractConnectionCheck check;
    private final JsonMapper json;
    private final Clock clock;
    private final List<Consumer<FineractConnection>> listeners = new CopyOnWriteArrayList<>();

    /** Null until first read. */
    private volatile Current current;

    public FineractConnections(JdbcTemplate jdbc, TransactionTemplate tx, GatewayProperties props,
                               SecretCipher cipher, FineractConnectionCheck check, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.props = props;
        this.cipher = cipher;
        this.check = check;
        this.json = json;
        this.clock = clock;
    }

    public FineractConnection current() {
        return state().connection();
    }

    public Current state() {
        Current c = current;
        if (c == null) {
            synchronized (this) {
                if (current == null) {
                    current = load();
                }
                c = current;
            }
        }
        return c;
    }

    /** Whether the gateway uses Fineract at all: a start-up setting. */
    public boolean enabled() {
        return props.fineract() != null && props.fineract().enabled();
    }

    /** Called with the new connection whenever it changes, on this instance or (within 30 s) another. */
    public void onChange(Consumer<FineractConnection> listener) {
        listeners.add(listener);
    }

    /** Tries the candidate, with the password in force when none is given. Changes nothing. */
    public FineractConnectionCheck.Report test(Candidate candidate) {
        return check.run(resolve(candidate));
    }

    /** Tries the environment's connection, as {@link #reset} would. */
    public FineractConnectionCheck.Report testEnvironment() {
        return check.run(environment());
    }

    public Applied save(Candidate candidate, String who) {
        FineractConnection next = resolve(candidate);
        FineractConnectionCheck.Report report = requirePassed(check.run(next), "Not saved");
        FineractConnection before = current();
        Instant now = clock.instant();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    insert into fineract_connection (id, base_url, tenant, username, password_encrypted,
                        connect_timeout_s, read_timeout_s, updated_at, updated_by)
                    values (1, ?, ?, ?, ?, ?, ?, ?, ?)
                    on conflict (id) do update set base_url = excluded.base_url, tenant = excluded.tenant,
                        username = excluded.username, password_encrypted = excluded.password_encrypted,
                        connect_timeout_s = excluded.connect_timeout_s, read_timeout_s = excluded.read_timeout_s,
                        updated_at = excluded.updated_at, updated_by = excluded.updated_by
                    """, next.baseUrl(), next.tenant(), next.username(),
                    next.password() == null ? null : cipher.encrypt(next.password()),
                    (int) next.connectTimeout().toSeconds(), (int) next.readTimeout().toSeconds(),
                    Timestamp.from(now), who);
            record(before, next, "SAVED", report.version(), who, now);
        });
        log.info("Fineract connection saved by {}: {}", who, next);
        apply(load());
        return new Applied(state(), report);
    }

    /** Back to the environment's connection, which must pass the same check. */
    public Applied reset(String who) {
        if (state().source() == Source.ENVIRONMENT) {
            return new Applied(state(), null);
        }
        FineractConnection next = environment();
        FineractConnectionCheck.Report report = requirePassed(check.run(next), "Not switched back");
        FineractConnection before = current();
        Instant now = clock.instant();
        tx.executeWithoutResult(s -> {
            jdbc.update("delete from fineract_connection");
            record(before, next, "RESET", report.version(), who, now);
        });
        log.info("Fineract connection back to the environment's, by {}: {}", who, next);
        apply(load());
        return new Applied(state(), report);
    }

    public List<Change> changes(int limit) {
        return jdbc.query("select id, action, changes, password_changed, fineract_version, changed_by, changed_at "
                        + "from fineract_connection_changes order by changed_at desc, id desc limit ?",
                (rs, n) -> new Change(rs.getObject("id", UUID.class), rs.getString("action"),
                        readMap(rs.getString("changes")), rs.getBoolean("password_changed"),
                        rs.getString("fineract_version"), rs.getString("changed_by"),
                        rs.getTimestamp("changed_at").toInstant()), limit);
    }

    /** Picks up a change made on another instance. */
    @Scheduled(fixedDelayString = REFRESH_INTERVAL, initialDelayString = REFRESH_INTERVAL)
    public void refresh() {
        try {
            Current loaded = load();
            Current known = current;
            if (known != null && !Objects.equals(known.updatedAt(), loaded.updatedAt())) {
                log.info("Fineract connection changed on another instance: {}", loaded.connection());
                apply(loaded);
            } else {
                current = loaded;
            }
        } catch (RuntimeException e) {
            log.warn("Could not reload the Fineract connection: {}", e.toString());
        }
    }

    private void apply(Current next) {
        current = next;
        for (Consumer<FineractConnection> listener : listeners) {
            try {
                listener.accept(next.connection());
            } catch (RuntimeException e) {
                log.error("Applying the new Fineract connection failed", e);
            }
        }
    }

    private static FineractConnectionCheck.Report requirePassed(FineractConnectionCheck.Report report,
                                                                String what) {
        if (!report.passed()) {
            String reasons = report.checks().stream()
                    .filter(c -> c.status() == FineractConnectionCheck.Status.FAIL)
                    .map(FineractConnectionCheck.Check::message).reduce((a, b) -> a + " " + b).orElse("");
            throw new ApiException(ErrorCode.CONNECTION_CHECK_FAILED, what + ": " + reasons);
        }
        return report;
    }

    private void record(FineractConnection before, FineractConnection after, String action, String version,
                        String who, Instant now) {
        Map<String, Object> changes = new LinkedHashMap<>();
        diff(changes, "baseUrl", before.baseUrl(), after.baseUrl());
        diff(changes, "tenant", before.tenant(), after.tenant());
        diff(changes, "username", before.username(), after.username());
        diff(changes, "connectTimeoutSeconds", before.connectTimeout().toSeconds(), after.connectTimeout().toSeconds());
        diff(changes, "readTimeoutSeconds", before.readTimeout().toSeconds(), after.readTimeout().toSeconds());
        boolean passwordChanged = !Objects.equals(before.password(), after.password());
        jdbc.update("insert into fineract_connection_changes (id, action, changes, password_changed, "
                        + "fineract_version, changed_by, changed_at) values (?, ?, ?::jsonb, ?, ?, ?, ?)",
                Ids.newId(), action, json.writeValueAsString(changes), passwordChanged, version, who,
                Timestamp.from(now));
    }

    private static void diff(Map<String, Object> changes, String field, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changes.put(field, java.util.Arrays.asList(before, after));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(String text) {
        return json.readValue(text, Map.class);
    }

    /** Validates an admin's entries and fills in the password in force when none was given. */
    private FineractConnection resolve(Candidate c) {
        String baseUrl = required("baseUrl", c.baseUrl());
        try {
            URI uri = new URI(baseUrl);
            if (uri.getScheme() == null || !(uri.getScheme().equalsIgnoreCase("https")
                    || uri.getScheme().equalsIgnoreCase("http")) || uri.getHost() == null
                    || uri.getUserInfo() != null || baseUrl.length() > 1024) {
                throw ApiException.invalidField("baseUrl", "must be an absolute http(s) URL");
            }
        } catch (URISyntaxException e) {
            throw ApiException.invalidField("baseUrl", "must be an absolute http(s) URL");
        }
        String tenant = required("tenant", c.tenant());
        if (!tenant.matches("[A-Za-z0-9_-]{1,100}")) {
            throw ApiException.invalidField("tenant", "letters, digits, - and _ only");
        }
        String username = required("username", c.username());
        if (username.length() > 200) {
            throw ApiException.invalidField("username", "at most 200 characters");
        }
        String password = c.password() == null || c.password().isEmpty() ? current().password() : c.password();
        int connect = seconds("connectTimeoutSeconds", c.connectTimeoutSeconds(), 1, 60,
                current().connectTimeout());
        int read = seconds("readTimeoutSeconds", c.readTimeoutSeconds(), 5, 300, current().readTimeout());
        return new FineractConnection(baseUrl.replaceAll("/+$", ""), tenant, username, password,
                Duration.ofSeconds(connect), Duration.ofSeconds(read));
    }

    private static String required(String field, String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.invalidField(field, "must not be blank");
        }
        return value.trim();
    }

    private static int seconds(String field, Integer value, int min, int max, Duration fallback) {
        int v = value == null ? (int) fallback.toSeconds() : value;
        if (v < min || v > max) {
            throw ApiException.invalidField(field, "must be between " + min + " and " + max + " seconds");
        }
        return v;
    }

    private FineractConnection environment() {
        return FineractConnection.of(props.fineract());
    }

    private Current load() {
        List<Current> rows = jdbc.query("select * from fineract_connection where id = 1", (rs, n) -> {
            String encrypted = rs.getString("password_encrypted");
            FineractConnection c = new FineractConnection(rs.getString("base_url"), rs.getString("tenant"),
                    rs.getString("username"), encrypted == null ? null : cipher.decrypt(encrypted),
                    Duration.ofSeconds(rs.getInt("connect_timeout_s")),
                    Duration.ofSeconds(rs.getInt("read_timeout_s")));
            return new Current(c, Source.CONSOLE, rs.getTimestamp("updated_at").toInstant(),
                    rs.getString("updated_by"));
        });
        return rows.isEmpty() ? new Current(environment(), Source.ENVIRONMENT, null, null) : rows.getFirst();
    }
}
