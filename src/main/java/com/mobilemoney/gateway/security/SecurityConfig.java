package com.mobilemoney.gateway.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.ApiKeyService;
import com.mobilemoney.gateway.user.UserService;

/**
 * Seven filter chains:
 * <ol>
 *   <li>{@code /api/v1/**} - merchant API, stateless, API-key bearer auth</li>
 *   <li>{@code /api/admin/**} - admin API, stateless, HTTP Basic (ADMIN role)</li>
 *   <li>{@code /api/ui/**} - web UI server (mobile-money-ui), stateless, UI client bearer token</li>
 *   <li>{@code /callbacks/**} - provider and card processor callbacks, unauthenticated (verified by re-querying),
 *       rate limited per client IP</li>
 *   <li>{@code /api/public/**} - public payer API (checkout sessions), unauthenticated: the unguessable token
 *       in the path is the credential. Rate limited per client IP</li>
 *   <li>{@code /actuator/**} - health and info public; Prometheus with HTTP Basic (ADMIN) or a scrape token</li>
 *   <li>everything else - OpenAPI docs public (and the mock card processor's page, where the simulators are
 *       enabled), all other paths refused</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    @Order(1)
    SecurityFilterChain merchantApi(HttpSecurity http, ApiKeyService apiKeys, RequestRateLimits rateLimits,
                                    JsonMapper json) throws Exception {
        return http
                .securityMatcher("/api/v1/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .addFilterBefore(new ApiKeyAuthenticationFilter(apiKeys, rateLimits, json),
                        BasicAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a.anyRequest().hasRole("MERCHANT_API"))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(jsonEntryPoint(json,
                                "Missing API key. Send 'Authorization: Bearer mk_...'"))
                        .accessDeniedHandler(jsonAccessDenied(json)))
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain adminApi(HttpSecurity http, JsonMapper json) throws Exception {
        AuthenticationEntryPoint entryPoint = (req, res, ex) -> {
            res.setHeader("WWW-Authenticate", "Basic realm=\"admin\"");
            ProblemResponses.write(res, json, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Admin credentials required");
        };
        return http
                .securityMatcher("/api/admin/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .httpBasic(b -> b.authenticationEntryPoint(entryPoint))
                .authorizeHttpRequests(a -> a.anyRequest().hasRole("ADMIN"))
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(jsonAccessDenied(json)))
                .build();
    }

    /**
     * Server-to-server API for the web UI. The UI authenticates itself with the UI client token and names
     * the signed-in user in X-UI-User; that user's role then guards {@code /api/ui/admin/**} and
     * {@code /api/ui/portal/**}. Closed when no token is configured.
     */
    @Bean
    @Order(3)
    SecurityFilterChain uiApi(HttpSecurity http, GatewayProperties props, UserService users, JsonMapper json)
            throws Exception {
        String uiToken = props.security() == null ? null : props.security().uiClientToken();
        return http
                .securityMatcher("/api/ui/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .addFilterBefore(new UiClientTokenFilter(uiToken, users::findEnabled, json),
                        BasicAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/api/ui/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/ui/portal/**").hasRole("MERCHANT")
                        // The signed-in user's own account: needs an acting user, of either role.
                        .requestMatchers("/api/ui/account/**").hasAnyRole("ADMIN", "MERCHANT")
                        .anyRequest().hasRole(UiClientTokenFilter.ROLE))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(jsonEntryPoint(json,
                                "UI client token required. Send 'Authorization: Bearer <UI_CLIENT_TOKEN>'"))
                        .accessDeniedHandler(jsonAccessDenied(json)))
                .build();
    }

    @Bean
    @Order(4)
    SecurityFilterChain providerCallbacks(HttpSecurity http, RequestRateLimits rateLimits) throws Exception {
        return http
                .securityMatcher("/callbacks/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .addFilterBefore(new CallbackRateLimitFilter(rateLimits), BasicAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .build();
    }

    /**
     * What a payer's browser (through the payer page) may do with a checkout link. No credentials; limited per
     * client IP, separately from every merchant's allowance.
     */
    @Bean
    @Order(5)
    SecurityFilterChain publicApi(HttpSecurity http, RequestRateLimits rateLimits) throws Exception {
        return http
                .securityMatcher("/api/public/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .addFilterBefore(new PublicRateLimitFilter(rateLimits), BasicAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .build();
    }

    @Bean
    @Order(6)
    SecurityFilterChain actuator(HttpSecurity http, GatewayProperties props, JsonMapper json) throws Exception {
        AuthenticationEntryPoint entryPoint = (req, res, ex) -> {
            res.setHeader("WWW-Authenticate", "Basic realm=\"actuator\"");
            ProblemResponses.write(res, json, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                    "Admin credentials or the metrics scrape token required");
        };
        String scrapeToken = props.security() == null ? null : props.security().metricsScrapeToken();
        return http
                .securityMatcher("/actuator/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .addFilterBefore(new MetricsScrapeTokenFilter(scrapeToken), BasicAuthenticationFilter.class)
                .httpBasic(b -> b.authenticationEntryPoint(entryPoint))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        .requestMatchers("/actuator/prometheus").hasAnyRole("ADMIN", MetricsScrapeTokenFilter.ROLE)
                        .anyRequest().hasRole("ADMIN"))
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(jsonAccessDenied(json)))
                .build();
    }

    /**
     * Everything else: the OpenAPI docs and Spring's error path are public; any other path is refused.
     * There are no server-rendered pages, so no sessions, form login or CSRF.
     */
    @Bean
    @Order(7)
    SecurityFilterChain fallback(HttpSecurity http, JsonMapper json) throws Exception {
        return http
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r -> r.disable())
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs/**", "/error").permitAll()
                        // The mock card processor's stand-in for a hosted payment page. Only there (it answers
                        // at all) when the simulators are enabled.
                        .requestMatchers("/mock/cards/**").permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(jsonEntryPoint(json, "Not an API path"))
                        .accessDeniedHandler(jsonAccessDenied(json)))
                .build();
    }

    private static AuthenticationEntryPoint jsonEntryPoint(JsonMapper json, String detail) {
        return (req, res, ex) -> ProblemResponses.write(res, json, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", detail);
    }

    private static AccessDeniedHandler jsonAccessDenied(JsonMapper json) {
        return (req, res, ex) -> ProblemResponses.write(res, json, HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
    }
}
