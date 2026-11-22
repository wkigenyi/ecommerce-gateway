package com.mobilemoney.gateway.user;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.metrics.GatewayMetrics;

/**
 * Locks a username for a while after repeated failed logins, on the web UI sign-in and the admin API.s HTTP
 * Basic alike (both publish Spring Security's authentication events). A locked user is refused before the
 * password is checked, so guessing gains nothing during the lockout.
 *
 * <p>State is in memory, per instance; a restart clears it.
 */
@Component
public class LoginAttemptService {

    private static final Logger log = LoggerFactory.getLogger(LoginAttemptService.class);

    /** Failures older than this no longer count towards a lock. */
    private static final Duration FAILURE_WINDOW = Duration.ofMinutes(15);
    private static final int MAX_TRACKED = 10_000;

    private record Attempts(int failures, Instant firstFailure, Instant lockedUntil) {}

    private final ConcurrentHashMap<String, Attempts> attempts = new ConcurrentHashMap<>();
    private final int maxFailures;
    private final Duration lockout;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public LoginAttemptService(GatewayProperties props, GatewayMetrics metrics, Clock clock) {
        var security = props.security();
        this.maxFailures = security == null ? 5 : Math.max(1, security.maxFailedLogins());
        this.lockout = security == null || security.lockoutDuration() == null
                ? Duration.ofMinutes(15) : security.lockoutDuration();
        this.metrics = metrics;
        this.clock = clock;
    }

    public boolean isLocked(String username) {
        Attempts a = attempts.get(key(username));
        return a != null && a.lockedUntil() != null && a.lockedUntil().isAfter(clock.instant());
    }

    @EventListener
    public void onFailure(AuthenticationFailureBadCredentialsEvent event) {
        String username = event.getAuthentication().getName();
        if (username == null || username.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        if (attempts.size() >= MAX_TRACKED) {
            attempts.entrySet().removeIf(e -> expired(e.getValue(), now));
        }
        Attempts updated = attempts.compute(key(username), (k, a) -> {
            if (a == null || expired(a, now)) {
                a = new Attempts(0, now, null);
            }
            int failures = a.failures() + 1;
            Instant lockedUntil = failures >= maxFailures ? now.plus(lockout) : null;
            return new Attempts(failures, a.firstFailure(), lockedUntil);
        });
        boolean locked = updated.lockedUntil() != null;
        metrics.loginFailed(locked);
        if (locked && updated.failures() == maxFailures) {
            log.warn("Login for '{}' locked until {} after {} failed attempts", username, updated.lockedUntil(),
                    updated.failures());
        }
    }

    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        attempts.remove(key(event.getAuthentication().getName()));
    }

    /** For admins: lift a lock early. */
    public void unlock(String username) {
        attempts.remove(key(username));
    }

    private boolean expired(Attempts a, Instant now) {
        if (a.lockedUntil() != null) {
            return !a.lockedUntil().isAfter(now);
        }
        return a.firstFailure().plus(FAILURE_WINDOW).isBefore(now);
    }

    private static String key(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }
}
