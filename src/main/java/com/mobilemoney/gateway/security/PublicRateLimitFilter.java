package com.mobilemoney.gateway.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The public payer API takes no credentials, and starting a payment sends a PIN prompt to whatever phone number
 * was typed, so it is limited per client IP: every request against a general allowance, {@code POST .../pay}
 * also against a much smaller one (giving up a card payment does not start one, so it does not count there).
 * The IP honours {@code X-Forwarded-For} only from a trusted proxy ({@code server.tomcat.remoteip}): the payer
 * page's server must be one and must pass the payer's address on, or all payers share one allowance.
 */
class PublicRateLimitFilter extends OncePerRequestFilter {

    private final RequestRateLimits rateLimits;

    PublicRateLimitFilter(RequestRateLimits rateLimits) {
        this.rateLimits = rateLimits;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean startsPayment = "POST".equalsIgnoreCase(request.getMethod())
                && request.getRequestURI().endsWith("/pay");
        if (rateLimits.allowPublic(request.getRemoteAddr(), startsPayment, response)) {
            chain.doFilter(request, response);
        }
    }
}
