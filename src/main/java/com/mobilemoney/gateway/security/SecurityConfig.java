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
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.ApiKeyService;
import com.mobilemoney.gateway.user.UserService;

/**
 * Six filter chains:
 * <ol>
 *   <li>{@code /api/v1/**} - merchant API, stateless, API-key bearer auth</li>
 *   <li>{@code /api/admin/**} - admin API, stateless, HTTP Basic (ADMIN role)</li>
 *   <li>{@code /api/ui/**} - web UI server (mobile-money-ui), stateless, UI client bearer token</li>
 *   <li>{@code /callbacks/**} - provider callbacks, unauthenticated (verified by re-querying the provider),
 *       rate limited per client IP</li>
 *   <li>{@code /actuator/**} - health and info public; Prometheus with HTTP Basic (ADMIN) or a scrape token</li>
 *   <li>everything else - dashboard with form login and CSRF protection</li>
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
     * {@code /api/ui/portal/**} as it guards the dashboard. Closed when no token is configured.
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

    @Bean
    @Order(5)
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
     * Dashboard pages load only same-origin scripts and styles (htmx is vendored under /js), so they get a
     * strict CSP. Swagger UI is left on the default headers because it needs inline styles.
     */
    static final String DASHBOARD_CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
            + "form-action 'self'; frame-ancestors 'none'; base-uri 'self'; object-src 'none'";

    @Bean
    @Order(6)
    SecurityFilterChain dashboard(HttpSecurity http) throws Exception {
        RequestMatcher dashboardPages = new OrRequestMatcher(
                PathPatternRequestMatcher.pathPattern("/"),
                PathPatternRequestMatcher.pathPattern("/login"),
                PathPatternRequestMatcher.pathPattern("/account/**"),
                PathPatternRequestMatcher.pathPattern("/admin/**"),
                PathPatternRequestMatcher.pathPattern("/portal/**"));
        return http
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs/**").permitAll()
                        .requestMatchers("/login", "/error", "/css/**", "/js/**", "/favicon.ico").permitAll()
                        .requestMatchers("/admin/**").hasRole("ADMIN")
                        .requestMatchers("/portal/**").hasRole("MERCHANT")
                        .anyRequest().authenticated())
                .formLogin(f -> f.loginPage("/login").defaultSuccessUrl("/", true).permitAll())
                .logout(l -> l.logoutSuccessUrl("/login?logout").permitAll())
                .headers(h -> h.addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(dashboardPages,
                        new StaticHeadersWriter("Content-Security-Policy", DASHBOARD_CSP))))
                .build();
    }

    private static AuthenticationEntryPoint jsonEntryPoint(JsonMapper json, String detail) {
        return (req, res, ex) -> ProblemResponses.write(res, json, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", detail);
    }

    private static AccessDeniedHandler jsonAccessDenied(JsonMapper json) {
        return (req, res, ex) -> ProblemResponses.write(res, json, HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
    }
}
