package com.mobilemoney.gateway.security;

import java.io.IOException;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.merchant.ApiKeyService;

/**
 * Authenticates {@code Authorization: Bearer mk_...} on the merchant API, then applies the merchant's rate
 * limit. The merchant code is added to the logging MDC for the rest of the request.
 */
class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    static final String MDC_MERCHANT = "merchant";

    private static final String BEARER = "Bearer ";

    private final ApiKeyService apiKeys;
    private final RequestRateLimits rateLimits;
    private final JsonMapper json;

    ApiKeyAuthenticationFilter(ApiKeyService apiKeys, RequestRateLimits rateLimits, JsonMapper json) {
        this.apiKeys = apiKeys;
        this.rateLimits = rateLimits;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            chain.doFilter(request, response); // entry point will reply 401
            return;
        }
        String presented = header.substring(BEARER.length()).trim();
        Optional<ApiKeyService.Authenticated> auth = apiKeys.authenticate(presented);
        if (auth.isEmpty()) {
            ProblemResponses.write(response, json, HttpStatus.UNAUTHORIZED, "INVALID_API_KEY",
                    "API key is invalid or revoked");
            return;
        }
        var merchant = auth.get().merchant();
        if (!merchant.isActive()) {
            ProblemResponses.write(response, json, HttpStatus.FORBIDDEN, "MERCHANT_SUSPENDED",
                    "Merchant account is suspended");
            return;
        }
        MDC.put(MDC_MERCHANT, merchant.getCode());
        try {
            if (!rateLimits.allowMerchantApi(merchant, response)) {
                return;
            }
            var key = auth.get().key();
            MerchantPrincipal principal = new MerchantPrincipal(merchant.getId(), merchant.getCode(),
                    merchant.getAccountMode(), key.getEnvironment(), key.getId());
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new MerchantApiAuthentication(principal));
            SecurityContextHolder.setContext(context);
            try {
                chain.doFilter(request, response);
            } finally {
                SecurityContextHolder.clearContext();
            }
        } finally {
            MDC.remove(MDC_MERCHANT);
        }
    }
}
