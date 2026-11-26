package com.mobilemoney.gateway.security;

import java.io.IOException;
import java.time.Clock;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settings.PlatformSettings;
import com.mobilemoney.gateway.common.metrics.GatewayMetrics;
import com.mobilemoney.gateway.common.ratelimit.RateLimiter;
import com.mobilemoney.gateway.merchant.Merchant;

/**
 * The gateway's request limits: per merchant on the merchant API, per client IP on provider callbacks and on
 * the public payer API.
 * Responses carry {@code RateLimit-Limit} / {@code RateLimit-Remaining}; refusals are
 * {@code 429 RATE_LIMITED} with {@code Retry-After}.
 */
@Component
public class RequestRateLimits {

    private final GatewayProperties.RateLimits config;
    /** The default merchant API limit: admins may change it while the gateway runs. */
    private final PlatformSettings settings;
    private final GatewayMetrics metrics;
    private final JsonMapper json;
    private final RateLimiter merchantApi;
    private final RateLimiter callbacks;
    private final RateLimiter publicApi;
    private final RateLimiter publicPay;

    public RequestRateLimits(GatewayProperties props, GatewayMetrics metrics, JsonMapper json, Clock clock,
                             PlatformSettings settings) {
        this.settings = settings;
        this.config = props.rateLimits() != null ? props.rateLimits()
                : new GatewayProperties.RateLimits(true, 600, 300, 120, 10);
        this.metrics = metrics;
        this.json = json;
        this.merchantApi = new RateLimiter("merchant-api", clock, 100_000);
        this.callbacks = new RateLimiter("callbacks", clock, 10_000);
        this.publicApi = new RateLimiter("public-api", clock, 50_000);
        this.publicPay = new RateLimiter("public-pay", clock, 50_000);
    }

    /** Returns false (after writing a 429) when the merchant is over its limit. */
    public boolean allowMerchantApi(Merchant merchant, HttpServletResponse response) throws IOException {
        int limit = merchant.getRateLimitPerMinute() != null ? merchant.getRateLimitPerMinute()
                : settings.merchantApiPerMinute();
        return check(merchantApi, merchant.getId().toString(), limit, response);
    }

    public boolean allowCallback(String clientIp, HttpServletResponse response) throws IOException {
        return check(callbacks, clientIp, config.callbacksPerMinute(), response);
    }

    /**
     * The public payer API, per client IP. Every request counts against the general allowance; one that starts
     * a payment also counts against the much smaller allowance for those.
     */
    public boolean allowPublic(String clientIp, boolean startsPayment, HttpServletResponse response)
            throws IOException {
        return check(publicApi, clientIp, config.publicPerMinute(), response)
                && (!startsPayment || check(publicPay, clientIp, config.publicPayPerMinute(), response));
    }

    private boolean check(RateLimiter limiter, String key, int limit, HttpServletResponse response)
            throws IOException {
        if (!config.enabled()) {
            return true;
        }
        RateLimiter.Decision d = limiter.tryAcquire(key, limit);
        if (d.limit() > 0) {
            response.setHeader("RateLimit-Limit", String.valueOf(d.limit()));
            response.setHeader("RateLimit-Remaining", String.valueOf(d.remaining()));
        }
        if (d.allowed()) {
            return true;
        }
        metrics.rateLimited(limiter.name());
        response.setHeader("Retry-After", String.valueOf(d.retryAfterSeconds()));
        ProblemResponses.write(response, json, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                "Too many requests: the limit is " + d.limit() + " per minute. Retry after "
                        + d.retryAfterSeconds() + "s.");
        return false;
    }
}
