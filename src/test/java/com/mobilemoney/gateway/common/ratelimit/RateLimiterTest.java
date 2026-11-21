package com.mobilemoney.gateway.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class RateLimiterTest {

    /** A clock the test moves by hand. */
    static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-11-21T10:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    final TestClock clock = new TestClock();
    final RateLimiter limiter = new RateLimiter("test", clock, 1000);

    @Test
    void allowsBurstUpToTheLimitThenRefuses() {
        for (int i = 0; i < 60; i++) {
            assertThat(limiter.tryAcquire("m1", 60).allowed()).as("request %d", i + 1).isTrue();
        }
        RateLimiter.Decision refused = limiter.tryAcquire("m1", 60);
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.remaining()).isZero();
        assertThat(refused.retryAfterSeconds()).isEqualTo(1); // 60/min refills one token per second
    }

    @Test
    void refillsContinuously() {
        for (int i = 0; i < 6; i++) {
            limiter.tryAcquire("m1", 6);
        }
        assertThat(limiter.tryAcquire("m1", 6).allowed()).isFalse();
        assertThat(limiter.tryAcquire("m1", 6).retryAfterSeconds()).isEqualTo(10); // 6/min = one per 10s

        clock.advance(Duration.ofSeconds(10));
        assertThat(limiter.tryAcquire("m1", 6).allowed()).isTrue();
        assertThat(limiter.tryAcquire("m1", 6).allowed()).isFalse();

        clock.advance(Duration.ofMinutes(5)); // never refills past the limit
        RateLimiter.Decision d = limiter.tryAcquire("m1", 6);
        assertThat(d.allowed()).isTrue();
        assertThat(d.remaining()).isEqualTo(5);
    }

    @Test
    void keysAreIndependent() {
        assertThat(limiter.tryAcquire("a", 1).allowed()).isTrue();
        assertThat(limiter.tryAcquire("a", 1).allowed()).isFalse();
        assertThat(limiter.tryAcquire("b", 1).allowed()).isTrue();
    }

    @Test
    void zeroOrNegativeLimitMeansUnlimited() {
        for (int i = 0; i < 1000; i++) {
            assertThat(limiter.tryAcquire("x", 0).allowed()).isTrue();
        }
    }

    @Test
    void evictsIdleKeysWhenFull() {
        RateLimiter small = new RateLimiter("small", clock, 3);
        small.tryAcquire("a", 10);
        small.tryAcquire("b", 10);
        small.tryAcquire("c", 10);
        clock.advance(Duration.ofMinutes(11));
        small.tryAcquire("d", 10);
        assertThat(small.size()).isEqualTo(1);
    }
}
