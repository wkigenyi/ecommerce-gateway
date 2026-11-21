package com.mobilemoney.gateway.common.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory token buckets keyed by a string (merchant id, client IP, ...). Each bucket holds up to
 * {@code perMinute} tokens and refills continuously at {@code perMinute / 60} per second, so a client can burst
 * up to its per-minute limit and then sustain the average rate.
 *
 * <p>Limits are per JVM. Idle buckets are dropped once the map grows past {@code maxKeys}, which bounds memory
 * when keys come from untrusted input such as client IPs.
 */
public class RateLimiter {

    /**
     * @param remaining         whole tokens left after this request
     * @param retryAfterSeconds when rejected, seconds until one token is available (at least 1)
     */
    public record Decision(boolean allowed, int limit, int remaining, long retryAfterSeconds) {}

    private static final Duration IDLE_EVICTION = Duration.ofMinutes(10);

    private final String name;
    private final Clock clock;
    private final int maxKeys;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(String name, Clock clock, int maxKeys) {
        this.name = name;
        this.clock = clock;
        this.maxKeys = maxKeys;
    }

    public String name() {
        return name;
    }

    public Decision tryAcquire(String key, int perMinute) {
        if (perMinute <= 0) {
            return new Decision(true, 0, 0, 0);
        }
        long now = clock.millis();
        if (buckets.size() >= maxKeys) {
            evictIdle(now);
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(perMinute, now));
        return bucket.take(perMinute, now);
    }

    private void evictIdle(long now) {
        long cutoff = now - IDLE_EVICTION.toMillis();
        buckets.entrySet().removeIf(e -> e.getValue().lastSeen() < cutoff);
        if (buckets.size() >= maxKeys) {
            // Still full of active keys (e.g. a flood from many IPs): start over rather than grow without bound.
            buckets.clear();
        }
    }

    int size() {
        return buckets.size();
    }

    private static final class Bucket {
        private double tokens;
        private long updatedAt;

        Bucket(int capacity, long now) {
            this.tokens = capacity;
            this.updatedAt = now;
        }

        synchronized long lastSeen() {
            return updatedAt;
        }

        synchronized Decision take(int capacity, long now) {
            double perMilli = capacity / 60_000.0;
            tokens = Math.min(capacity, tokens + Math.max(0, now - updatedAt) * perMilli);
            updatedAt = now;
            if (tokens >= 1) {
                tokens -= 1;
                return new Decision(true, capacity, (int) Math.floor(tokens), 0);
            }
            long waitMillis = (long) Math.ceil((1 - tokens) / perMilli);
            return new Decision(false, capacity, 0, Math.max(1, (waitMillis + 999) / 1000));
        }
    }
}
