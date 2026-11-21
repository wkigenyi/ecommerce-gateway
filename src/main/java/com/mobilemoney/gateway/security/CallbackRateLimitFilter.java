package com.mobilemoney.gateway.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Provider callbacks are unauthenticated and each one triggers a status query to the provider, so they are
 * limited per client IP. The IP honours {@code X-Forwarded-For} only through Spring's forwarded-header
 * handling ({@code server.forward-headers-strategy}), i.e. when the gateway runs behind a trusted proxy.
 */
class CallbackRateLimitFilter extends OncePerRequestFilter {

    private final RequestRateLimits rateLimits;

    CallbackRateLimitFilter(RequestRateLimits rateLimits) {
        this.rateLimits = rateLimits;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (rateLimits.allowCallback(request.getRemoteAddr(), response)) {
            chain.doFilter(request, response);
        }
    }
}
