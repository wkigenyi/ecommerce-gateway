package com.mobilemoney.gateway.settings;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;

/**
 * The values of the {@link PlatformSetting}s in force: an admin's override when there is one, else the environment
 * default. Read on every use, so a change applies to the next payment or session without a restart.
 *
 * <p>Overrides are held in memory. This instance reloads them after its own changes; other instances pick a
 * change up within {@link #REFRESH_INTERVAL}.
 */
@Service
public class PlatformSettings {

    private static final Logger log = LoggerFactory.getLogger(PlatformSettings.class);

    static final String REFRESH_INTERVAL = "30s";

    /** An admin's value for a setting. */
    public record Override(long value, Instant updatedAt, String updatedBy) {}

    /** A setting as it stands. {@code override} null: the environment default is in force. */
    public record Effective(PlatformSetting setting, long value, long environmentDefault, Override override) {}

    /** One change. A null value is the environment default ({@code defaultValue} at the time). */
    public record Change(UUID id, String key, Long oldValue, Long newValue, long defaultValue, String changedBy,
                         Instant changedAt) {}

    /** Pairs that must stay in order: the smallest payment can't be above the largest. */
    private record Range(PlatformSetting min, PlatformSetting max, String what) {}

    private static final List<Range> MIN_MAX = List.of(
            new Range(PlatformSetting.PAYMENT_MIN_AMOUNT, PlatformSetting.PAYMENT_MAX_AMOUNT, "mobile money"),
            new Range(PlatformSetting.CARD_MIN_AMOUNT, PlatformSetting.CARD_MAX_AMOUNT, "card"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final GatewayProperties props;
    private final Clock clock;

    /** Null until first read: loaded lazily, so start-up never depends on the table. */
    private volatile Map<PlatformSetting, Override> overrides;

    public PlatformSettings(JdbcTemplate jdbc, TransactionTemplate tx, GatewayProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    // --- typed reads, for the code that uses them ---

    public long paymentMinAmount() { return value(PlatformSetting.PAYMENT_MIN_AMOUNT); }
    public long paymentMaxAmount() { return value(PlatformSetting.PAYMENT_MAX_AMOUNT); }
    public long cardMinAmount() { return value(PlatformSetting.CARD_MIN_AMOUNT); }
    public long cardMaxAmount() { return value(PlatformSetting.CARD_MAX_AMOUNT); }
    public int merchantApiPerMinute() { return (int) value(PlatformSetting.MERCHANT_API_PER_MINUTE); }
    public Duration checkoutDefaultExpiry() { return seconds(PlatformSetting.CHECKOUT_DEFAULT_EXPIRY); }
    public int checkoutMaxAttempts() { return (int) value(PlatformSetting.CHECKOUT_MAX_ATTEMPTS); }
    public Duration cardPendingTimeout() { return seconds(PlatformSetting.CARD_PENDING_TIMEOUT); }
    public Duration cardReturnCheckInterval() { return seconds(PlatformSetting.CARD_RETURN_CHECK_INTERVAL); }

    public long value(PlatformSetting setting) {
        Override o = overrides().get(setting);
        return o != null ? o.value() : setting.environmentDefault(props);
    }

    private Duration seconds(PlatformSetting setting) {
        return Duration.ofSeconds(value(setting));
    }

    // --- the console ---

    public List<Effective> all() {
        Map<PlatformSetting, Override> current = overrides();
        return Arrays.stream(PlatformSetting.values()).map(s -> effective(s, current)).toList();
    }

    public Effective get(PlatformSetting setting) {
        return effective(setting, overrides());
    }

    /** Sets an admin's value. Refused outside the setting's bounds, or if it would put a min above its max. */
    public Effective set(PlatformSetting setting, long value, String who) {
        if (value < setting.min() || value > setting.max()) {
            throw ApiException.invalidField("value", "must be between " + setting.min() + " and " + setting.max());
        }
        return change(setting, value, who);
    }

    /** Back to the environment default. Refused if that would put a min above its max. */
    public Effective reset(PlatformSetting setting, String who) {
        return change(setting, null, who);
    }

    public List<Change> changes(PlatformSetting setting, int limit) {
        String sql = "select id, key, old_value, new_value, default_value, changed_by, changed_at"
                + " from platform_setting_changes" + (setting == null ? "" : " where key = ?")
                + " order by changed_at desc, id desc limit ?";
        Object[] args = setting == null ? new Object[] {limit} : new Object[] {setting.key(), limit};
        return jdbc.query(sql, (rs, i) -> new Change(rs.getObject("id", UUID.class), rs.getString("key"),
                (Long) rs.getObject("old_value"), (Long) rs.getObject("new_value"), rs.getLong("default_value"),
                rs.getString("changed_by"), rs.getTimestamp("changed_at").toInstant()), args);
    }

    private Effective change(PlatformSetting setting, Long value, String who) {
        tx.executeWithoutResult(s -> {
            // One change at a time across instances, so two admins can't each pass the min/max check alone.
            jdbc.queryForObject("select pg_advisory_xact_lock(hashtext('platform_settings'))", Object.class);
            Map<PlatformSetting, Override> current = load();
            Override before = current.get(setting);
            Long old = before == null ? null : before.value();
            if (Objects.equals(old, value)) {
                return;
            }
            Instant now = clock.instant();
            Map<PlatformSetting, Override> after = new EnumMap<>(PlatformSetting.class);
            after.putAll(current);
            if (value == null) {
                after.remove(setting);
            } else {
                after.put(setting, new Override(value, now, who));
            }
            checkOrder(setting, after);

            if (value == null) {
                jdbc.update("delete from platform_settings where key = ?", setting.key());
            } else {
                jdbc.update("insert into platform_settings (key, value, updated_at, updated_by) values (?, ?, ?, ?)"
                        + " on conflict (key) do update set value = excluded.value,"
                        + " updated_at = excluded.updated_at, updated_by = excluded.updated_by",
                        setting.key(), value, Timestamp.from(now), who);
            }
            jdbc.update("insert into platform_setting_changes"
                    + " (id, key, old_value, new_value, default_value, changed_by, changed_at)"
                    + " values (?, ?, ?, ?, ?, ?, ?)", Ids.newId(), setting.key(), old, value,
                    setting.environmentDefault(props), who, Timestamp.from(now));
            log.info("Platform setting {} changed by {}: {} -> {}", setting.key(), who,
                    old == null ? "default" : old, value == null ? "default" : value);
        });
        refresh();
        return get(setting);
    }

    private void checkOrder(PlatformSetting changed, Map<PlatformSetting, Override> after) {
        for (Range range : MIN_MAX) {
            if (changed != range.min() && changed != range.max()) {
                continue;
            }
            long min = valueIn(after, range.min());
            long max = valueIn(after, range.max());
            if (min > max) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "The smallest " + range.what() + " payment ("
                        + min + ") can't be more than the largest (" + max + ")");
            }
        }
    }

    private long valueIn(Map<PlatformSetting, Override> map, PlatformSetting s) {
        Override o = map.get(s);
        return o != null ? o.value() : s.environmentDefault(props);
    }

    private Effective effective(PlatformSetting s, Map<PlatformSetting, Override> current) {
        Override o = current.get(s);
        long fallback = s.environmentDefault(props);
        return new Effective(s, o != null ? o.value() : fallback, fallback, o);
    }

    // --- loading ---

    private Map<PlatformSetting, Override> overrides() {
        Map<PlatformSetting, Override> current = overrides;
        if (current == null) {
            synchronized (this) {
                if (overrides == null) {
                    overrides = load();
                }
                current = overrides;
            }
        }
        return current;
    }

    /** Picks up changes made on other instances. */
    @Scheduled(fixedDelayString = REFRESH_INTERVAL, initialDelayString = REFRESH_INTERVAL)
    public void refresh() {
        try {
            overrides = load();
        } catch (RuntimeException e) {
            // Keep serving what was loaded last.
            log.warn("Could not reload platform settings: {}", e.toString());
        }
    }

    private Map<PlatformSetting, Override> load() {
        Map<PlatformSetting, Override> map = new EnumMap<>(PlatformSetting.class);
        jdbc.query("select key, value, updated_at, updated_by from platform_settings", rs -> {
            String key = rs.getString("key");
            Override o = new Override(rs.getLong("value"), rs.getTimestamp("updated_at").toInstant(),
                    rs.getString("updated_by"));
            PlatformSetting.byKey(key).ifPresentOrElse(s -> map.put(s, o),
                    () -> log.warn("Ignoring unknown platform setting {} in the database", key));
        });
        return Map.copyOf(map);
    }
}
