package com.mobilemoney.gateway.settings;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.ToLongFunction;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/**
 * The settings an admin may change from the console. Each has its environment default (from
 * {@link GatewayProperties}, so whatever application.yml or the environment says), hard bounds, and a unit. Every
 * value is a whole number: shillings, a count, or seconds.
 *
 * <p>Deliberately short. Secrets, addresses the gateway connects to, {@code TRUSTED_PROXIES} and controls on
 * admins themselves (the second approver on payouts) are not here and never should be: a wrong value there
 * leaks credentials, locks everyone out, or lets an admin switch off a check on admins.
 */
public enum PlatformSetting {

    PAYMENT_MIN_AMOUNT("payments.min-amount", Group.LIMITS, Unit.UGX, "PAYMENT_MIN_AMOUNT",
            "Mobile money: smallest payment", 1, 100_000_000, p -> p.payments().minAmount()),
    PAYMENT_MAX_AMOUNT("payments.max-amount", Group.LIMITS, Unit.UGX, "PAYMENT_MAX_AMOUNT",
            "Mobile money: largest payment. A merchant's own maximum can only be lower.", 1, 100_000_000,
            p -> p.payments().maxAmount()),
    CARD_MIN_AMOUNT("cards.min-amount", Group.LIMITS, Unit.UGX, "CARD_MIN_AMOUNT",
            "Cards: smallest payment", 1, 100_000_000, p -> p.cardSettings().minAmount()),
    CARD_MAX_AMOUNT("cards.max-amount", Group.LIMITS, Unit.UGX, "CARD_MAX_AMOUNT",
            "Cards: largest payment. A merchant's own card maximum can only be lower.", 1, 100_000_000,
            p -> p.cardSettings().maxAmount()),
    MERCHANT_API_PER_MINUTE("rate-limits.merchant-api-per-minute", Group.LIMITS, Unit.PER_MINUTE,
            "RATE_LIMIT_MERCHANT_API_PER_MINUTE",
            "Merchant API requests per minute, per merchant, unless the merchant has its own limit", 10, 100_000,
            p -> p.rateLimits() == null ? 600 : p.rateLimits().merchantApiPerMinute()),

    CHECKOUT_DEFAULT_EXPIRY("checkout.default-expiry", Group.CHECKOUT, Unit.SECONDS, "CHECKOUT_DEFAULT_EXPIRY",
            "How long a checkout link takes new payments when the merchant doesn't say", 60, 86_400,
            p -> seconds(p.checkout().defaultExpiry())),
    CHECKOUT_MAX_ATTEMPTS("checkout.max-attempts", Group.CHECKOUT, Unit.COUNT, "CHECKOUT_MAX_ATTEMPTS",
            "Payments one checkout link may start (each sends a PIN prompt or opens a card page)", 1, 20,
            p -> p.checkout().maxAttempts()),
    CARD_PENDING_TIMEOUT("cards.pending-timeout", Group.CHECKOUT, Unit.SECONDS, "CARD_PENDING_TIMEOUT",
            "How long a card payment waits for the payer on the card page before it expires", 300, 7_200,
            p -> seconds(p.cardSettings().pendingTimeout())),
    CARD_RETURN_CHECK_INTERVAL("cards.return-check-interval", Group.CHECKOUT, Unit.SECONDS,
            "CARD_RETURN_CHECK_INTERVAL",
            "While a card payment waits, ask the card processor for its status at most this often", 2, 300,
            p -> seconds(p.cardSettings().returnCheckInterval()));

    public enum Group { LIMITS, CHECKOUT }

    public enum Unit { UGX, COUNT, SECONDS, PER_MINUTE }

    private final String key;
    private final Group group;
    private final Unit unit;
    private final String envVar;
    private final String description;
    private final long min;
    private final long max;
    private final ToLongFunction<GatewayProperties> environmentDefault;

    PlatformSetting(String key, Group group, Unit unit, String envVar, String description, long min, long max,
                    ToLongFunction<GatewayProperties> environmentDefault) {
        this.key = key;
        this.group = group;
        this.unit = unit;
        this.envVar = envVar;
        this.description = description;
        this.min = min;
        this.max = max;
        this.environmentDefault = environmentDefault;
    }

    public static Optional<PlatformSetting> byKey(String key) {
        return Arrays.stream(values()).filter(s -> s.key.equals(key)).findFirst();
    }

    long environmentDefault(GatewayProperties props) {
        return environmentDefault.applyAsLong(props);
    }

    private static long seconds(Duration d) {
        return d.toSeconds();
    }

    public String key() { return key; }
    public Group group() { return group; }
    public Unit unit() { return unit; }
    public String envVar() { return envVar; }
    public String description() { return description; }
    public long min() { return min; }
    public long max() { return max; }
}
