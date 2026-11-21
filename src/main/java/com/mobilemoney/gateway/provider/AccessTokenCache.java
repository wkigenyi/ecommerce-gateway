package com.mobilemoney.gateway.provider;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * OAuth access tokens per credential set, reused until shortly before they expire. Concurrent callers for the
 * same credentials share one token fetch.
 */
public class AccessTokenCache {

    /** A token and the instant the provider says it stops working. */
    public record Token(String value, Instant expiresAt) {}

    /** Refresh this long before the provider's expiry, to avoid using a token that dies mid-request. */
    private static final Duration SAFETY_MARGIN = Duration.ofSeconds(60);

    private final Map<String, Token> tokens = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final Clock clock;

    public AccessTokenCache(Clock clock) {
        this.clock = clock;
    }

    public String get(String key, Supplier<Token> fetcher) {
        Token t = tokens.get(key);
        if (usable(t)) {
            return t.value();
        }
        synchronized (locks.computeIfAbsent(key, k -> new Object())) {
            t = tokens.get(key);
            if (!usable(t)) {
                t = fetcher.get();
                tokens.put(key, t);
            }
            return t.value();
        }
    }

    /** Drops a token the provider rejected (revoked, or credentials changed). */
    public void invalidate(String key) {
        tokens.remove(key);
    }

    /** Expiry to store for a token that the provider says lasts {@code expiresInSeconds}. */
    public Instant expiryFor(long expiresInSeconds) {
        Duration lifetime = Duration.ofSeconds(Math.max(expiresInSeconds, 0));
        Duration margin = lifetime.compareTo(SAFETY_MARGIN.multipliedBy(2)) > 0 ? SAFETY_MARGIN : lifetime.dividedBy(2);
        return clock.instant().plus(lifetime.minus(margin));
    }

    private boolean usable(Token t) {
        return t != null && clock.instant().isBefore(t.expiresAt());
    }
}
