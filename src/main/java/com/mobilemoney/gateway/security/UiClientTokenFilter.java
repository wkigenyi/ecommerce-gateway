package com.mobilemoney.gateway.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.user.AppUserDetails;

/**
 * Authenticates the web UI's server (mobile-money-ui) on {@code /api/ui/**} with
 * {@code Authorization: Bearer <token>} (gateway.security.ui-client-token). The token grants ROLE_UI_CLIENT
 * only, which nothing outside {@code /api/ui/**} accepts. With no token configured the UI API stays closed.
 *
 * <p>Data calls also name the signed-in user in {@value #USER_HEADER} (the gateway user id from the UI's
 * session). The filter loads that user and adds their role, and the user becomes the principal, so
 * controllers scope data by that user (merchant users see only their merchant). An unknown or disabled user is a 401
 * {@code UI_USER_INVALID}, which tells the UI to end that session.
 */
class UiClientTokenFilter extends OncePerRequestFilter {

    static final String ROLE = "UI_CLIENT";
    static final String USER_HEADER = "X-UI-User";
    private static final String BEARER = "Bearer ";

    private final byte[] token;
    private final Function<UUID, Optional<AppUserDetails>> users;
    private final JsonMapper json;

    UiClientTokenFilter(String token, Function<UUID, Optional<AppUserDetails>> users, JsonMapper json) {
        this.token = token == null || token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
        this.users = users;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return token == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            chain.doFilter(request, response);
            return;
        }
        byte[] presented = header.substring(BEARER.length()).trim().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(presented, token)) {
            chain.doFilter(request, response); // falls through to 401
            return;
        }

        Object principal = "ui-client";
        List<GrantedAuthority> authorities = new ArrayList<>(List.of(new SimpleGrantedAuthority("ROLE_" + ROLE)));
        String userHeader = request.getHeader(USER_HEADER);
        if (userHeader != null) {
            Optional<AppUserDetails> user = parse(userHeader).flatMap(users);
            if (user.isEmpty()) {
                ProblemResponses.write(response, json, HttpStatus.UNAUTHORIZED, "UI_USER_INVALID",
                        "Unknown or disabled user in " + USER_HEADER);
                return;
            }
            principal = user.get();
            authorities.addAll(user.get().getAuthorities());
        }

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities));
        SecurityContextHolder.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static Optional<UUID> parse(String value) {
        try {
            return Optional.of(UUID.fromString(value.trim()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
