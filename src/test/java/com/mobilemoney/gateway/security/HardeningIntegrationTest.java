package com.mobilemoney.gateway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class HardeningIntegrationTest extends IntegrationTest {

    @Autowired
    UserService users;

    @Autowired
    MeterRegistry meters;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Environment environment;

    // --- rate limits ---

    @Test
    void forwardedAddressesAreBelievedOnlyFromTrustedProxies() {
        // Tomcat's RemoteIpValve, not Spring's filter, which would take X-Forwarded-For from anyone.
        assertThat(environment.getProperty("server.forward-headers-strategy")).isEqualTo("native");
        Pattern trusted = Pattern.compile(environment.getProperty("server.tomcat.remoteip.internal-proxies"));
        assertThat(List.of("127.0.0.1", "10.1.2.3", "172.16.0.9", "172.31.255.1", "192.168.1.20", "::1"))
                .allMatch(ip -> trusted.matcher(ip).matches());
        assertThat(List.of("8.8.8.8", "172.32.0.1", "11.1.2.3", "192.169.1.1", "100.64.0.1"))
                .noneMatch(ip -> trusted.matcher(ip).matches());
    }

    @Test
    void merchantApiIsRateLimitedPerMerchant() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(patch("/api/admin/merchants/{id}", m.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rateLimitPerMinute\": 3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rateLimitPerMinute").value(3));
        double rejectedBefore = rejected("merchant-api");

        for (int i = 3; i > 0; i--) {
            mvc.perform(get("/api/v1/me").header("Authorization", m.bearer()))
                    .andExpect(status().isOk())
                    .andExpect(header().string("RateLimit-Limit", "3"))
                    .andExpect(header().string("RateLimit-Remaining", String.valueOf(i - 1)));
        }
        mvc.perform(get("/api/v1/me").header("Authorization", m.bearer()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        assertThat(rejected("merchant-api")).isEqualTo(rejectedBefore + 1);

        // Another merchant is unaffected, and a second key of the same merchant shares the limit.
        TestMerchant other = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(get("/api/v1/me").header("Authorization", other.bearer())).andExpect(status().isOk());
        String secondKey = issueApiKey(m.id(), "LIVE");
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + secondKey))
                .andExpect(status().isTooManyRequests());

        // 0 resets to the platform default.
        mvc.perform(patch("/api/admin/merchants/{id}", m.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rateLimitPerMinute\": 0}"))
                .andExpect(jsonPath("$.rateLimitPerMinute").doesNotExist());
    }

    @Test
    void invalidKeysAreNotCountedAgainstAMerchant() throws Exception {
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer mk_test_nope"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("RateLimit-Limit"));
    }

    @Test
    void providerCallbacksCarryTheirRateLimit() throws Exception {
        mvc.perform(post("/callbacks/mtn").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(header().string("RateLimit-Limit", "300"));
    }

    // --- login lockout ---

    @Test
    void repeatedFailedLoginsLockTheAccount() throws Exception {
        String username = "lock-" + UUID.randomUUID().toString().substring(0, 8);
        AppUser u = users.create(username, "correct-password", UserRole.ADMIN, null);
        mvc.perform(get("/api/admin/merchants").with(httpBasic(username, "correct-password")))
                .andExpect(status().isOk());

        for (int i = 0; i < 5; i++) {
            mvc.perform(get("/api/admin/merchants").with(httpBasic(username, "wrong-password")))
                    .andExpect(status().isUnauthorized());
        }
        // Locked: the right password is refused too.
        mvc.perform(get("/api/admin/merchants").with(httpBasic(username, "correct-password")))
                .andExpect(status().isUnauthorized());
        assertThat(meters.find("gateway.auth.login.failures").tag("locked", "true").counter()).isNotNull();

        // Re-enabling the user lifts the lock.
        users.setEnabled(u.getId(), true);
        mvc.perform(get("/api/admin/merchants").with(httpBasic(username, "correct-password")))
                .andExpect(status().isOk());
    }

    @Test
    void successfulLoginResetsTheFailureCount() throws Exception {
        String username = "reset-" + UUID.randomUUID().toString().substring(0, 8);
        users.create(username, "correct-password", UserRole.ADMIN, null);
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 4; i++) {
                mvc.perform(get("/api/admin/merchants").with(httpBasic(username, "wrong")));
            }
            mvc.perform(get("/api/admin/merchants").with(httpBasic(username, "correct-password")))
                    .andExpect(status().isOk());
        }
    }

    // --- non-API paths ---

    @Test
    void pathsOutsideTheApisAreRefused() throws Exception {
        for (String path : new String[] {"/", "/login", "/admin", "/portal/payments"}) {
            mvc.perform(get(path))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        }
    }

    // --- request ids ---

    @Test
    void everyResponseCarriesARequestId() throws Exception {
        String generated = mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader("X-Request-Id");
        assertThat(generated).hasSizeGreaterThanOrEqualTo(32);

        mvc.perform(get("/actuator/health").header("X-Request-Id", "client-req-12345"))
                .andExpect(header().string("X-Request-Id", "client-req-12345"));
        // Malformed ids (here: header injection attempt) are replaced.
        String replaced = mvc.perform(get("/actuator/health").header("X-Request-Id", "bad id\r\nX-Evil: 1"))
                .andReturn().getResponse().getHeader("X-Request-Id");
        assertThat(replaced).doesNotContain("bad").doesNotContain("Evil");
    }

    // --- actuator and metrics ---

    @Test
    void healthIsPublicButMetricsNeedCredentials() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/prometheus").header("Authorization", "Bearer wrong-token"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/metrics").header("Authorization", "Bearer test-scrape-token"))
                .andExpect(status().isUnauthorized()); // the scrape token is only for /actuator/prometheus
        mvc.perform(get("/actuator/metrics").with(admin())).andExpect(status().isOk());

        TestMerchant m = newMerchant("AGGREGATOR", "TEST");
        String created = mvc.perform(post("/api/v1/payments").header("Authorization", m.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": 2500, \"msisdn\": \"0772123456\", \"merchantReference\": \"metrics-"
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String paymentId = parse(created).at("/id").asString();
        await().atMost(Duration.ofSeconds(5)).until(() -> "SUCCESSFUL".equals(
                jdbc.queryForObject("select status from payments where id = ?::uuid", String.class, paymentId)));

        String scrape = await().atMost(Duration.ofSeconds(5)).until(() -> mvc.perform(get("/actuator/prometheus")
                        .header("Authorization", "Bearer test-scrape-token"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), s -> s.contains("gateway_payments_completed_total"));
        assertThat(scrape)
                .contains("gateway_payments_requested_total{")
                .contains("environment=\"TEST\"")
                .contains("gateway_payments_time_to_final_seconds")
                .contains("gateway_payments_unresolved")
                .contains("gateway_webhooks_backlog{")
                .contains("http_server_requests_seconds")
                // No merchant identifiers, references or phone numbers in metric labels.
                .doesNotContain(m.id()).doesNotContain(m.code()).doesNotContain("256772");

        mvc.perform(get("/actuator/prometheus").with(admin())).andExpect(status().isOk());
    }

    private double rejected(String limiter) {
        var c = meters.find("gateway.ratelimit.rejected").tag("limiter", limiter).counter();
        return c == null ? 0 : c.count();
    }
}
