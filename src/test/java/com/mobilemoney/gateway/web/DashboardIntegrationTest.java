package com.mobilemoney.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;
import com.mobilemoney.gateway.webhook.WebhookDispatcher;

class DashboardIntegrationTest extends IntegrationTest {

    private static final String PORTAL_PASSWORD = "portal-pass-123";

    @Autowired
    UserService users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    WebhookDispatcher dispatcher;

    TestMerchant shop;
    String paymentId;

    @BeforeEach
    void setUp() throws Exception {
        // Unreachable webhook URL: deliveries fail and end up DEAD, which the pages should show.
        shop = newMerchant("AGGREGATOR", "TEST", "http://127.0.0.1:1/hooks");
        paymentId = createPayment(shop, "0772123456", "order-" + UUID.randomUUID());
        awaitPaymentStatus(paymentId, "SUCCESSFUL");
    }

    // --- authentication ---

    @Test
    void loginPageAndFormLogin() throws Exception {
        String page = mvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.containsString("script-src 'self'")))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Sign in").contains("name=\"_csrf\"");

        mvc.perform(formLogin("/login").user(ADMIN_USER).password(ADMIN_PASSWORD))
                .andExpect(redirectedUrl("/"));
        mvc.perform(formLogin("/login").user(ADMIN_USER).password("wrong"))
                .andExpect(redirectedUrl("/login?error"));
    }

    @Test
    void pagesRequireLoginAndTheRightRole() throws Exception {
        mvc.perform(get("/admin")).andExpect(redirectedUrl("/login"));
        mvc.perform(get("/portal")).andExpect(redirectedUrl("/login"));

        RequestPostProcessor merchant = portalUser(shop);
        mvc.perform(get("/admin").with(merchant)).andExpect(status().isForbidden());
        mvc.perform(get("/admin/payments").with(merchant)).andExpect(status().isForbidden());
        mvc.perform(get("/portal").with(adminUser())).andExpect(status().isForbidden());

        mvc.perform(get("/").with(adminUser())).andExpect(redirectedUrl("/admin"));
        mvc.perform(get("/").with(merchant)).andExpect(redirectedUrl("/portal"));
    }

    // --- admin ---

    @Test
    void adminPagesRender() throws Exception {
        awaitDeadWebhook(paymentId);
        String webhookId = jdbc.queryForObject("select id::text from webhook_outbox where payment_id = ?::uuid",
                String.class, paymentId);

        assertThat(adminPage("/admin")).contains("Overview").contains("Webhooks failed");
        assertThat(adminPage("/admin/payments")).contains(paymentId.substring(0, 8)).contains(shop.code());
        assertThat(adminPage("/admin/payments?status=SUCCESSFUL&environment=TEST&provider=MTN&merchantId=" + shop.id()))
                .contains(shop.code());
        assertThat(adminPage("/admin/payments?q=0772123456&merchantId=" + shop.id())).contains(shop.code());
        assertThat(adminPage("/admin/payments?status=FAILED&merchantId=" + shop.id()))
                .contains("No transactions match");

        String detail = adminPage("/admin/payments/" + paymentId);
        assertThat(detail).contains("Event log").contains("PROVIDER_CALL").contains("256772***456")
                .doesNotContain("256772123456");

        assertThat(adminPage("/admin/merchants")).contains(shop.code());
        assertThat(adminPage("/admin/merchants/new")).contains("Create merchant");
        assertThat(adminPage("/admin/merchants/" + shop.id())).contains("API keys").contains("Provider credentials")
                .contains("Portal users");
        assertThat(adminPage("/admin/webhooks?status=DEAD&merchantId=" + shop.id())).contains("payment.succeeded");
        assertThat(adminPage("/admin/webhooks/" + webhookId)).contains("Payload").contains(paymentId);
        assertThat(adminPage("/admin/reconciliation")).contains("Totals").contains("Overdue unresolved payments");
        assertThat(adminPage("/admin/reconciliation?date=2026-01-01")).contains("No payments on this day");
        assertThat(adminPage("/admin/users")).contains(ADMIN_USER);
        assertThat(adminPage("/account/password")).contains("Change password");
    }

    @Test
    void unknownIdsRenderNotFoundPage() throws Exception {
        String body = mvc.perform(get("/admin/payments/" + UUID.randomUUID()).with(adminUser()))
                .andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("Not found");
        mvc.perform(get("/admin/merchants/not-a-uuid").with(adminUser())).andExpect(status().isNotFound());
    }

    @Test
    void adminOnboardsMerchantThroughForms() throws Exception {
        String code = uniqueCode("form");
        String created = mvc.perform(post("/admin/merchants").with(adminUser()).with(csrf())
                        .param("code", code).param("name", "Form Shop").param("accountMode", "DIRECT")
                        .param("webhookUrl", "").param("maxAmount", "250,000"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(created).contains("Form Shop").contains("whsec_");
        String merchantId = jdbc.queryForObject("select id::text from merchants where code = ?", String.class, code);
        assertThat(jdbc.queryForObject("select max_amount from merchants where id = ?::uuid", Long.class, merchantId))
                .isEqualTo(250_000L);

        // Duplicate code: the form is shown again with the error.
        String duplicate = mvc.perform(post("/admin/merchants").with(adminUser()).with(csrf())
                        .param("code", code).param("name", "Again").param("accountMode", "AGGREGATOR"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(duplicate).contains("already exists").contains("value=\"" + code + "\"");

        mvc.perform(post("/admin/merchants/{id}", merchantId).with(adminUser()).with(csrf())
                        .param("name", "Form Shop Renamed").param("accountMode", "DIRECT").param("status", "SUSPENDED")
                        .param("webhookUrl", "https://form.example.com/hook").param("maxAmount", ""))
                .andExpect(redirectedUrl("/admin/merchants/" + merchantId));
        var row = jdbc.queryForMap("select name, status, webhook_url, max_amount from merchants where id = ?::uuid",
                merchantId);
        assertThat(row).containsEntry("name", "Form Shop Renamed").containsEntry("status", "SUSPENDED")
                .containsEntry("webhook_url", "https://form.example.com/hook").containsEntry("max_amount", null);

        // Credentials are stored encrypted and never rendered back.
        mvc.perform(post("/admin/merchants/{id}/credentials/MTN", merchantId).with(adminUser()).with(csrf())
                        .param("subscriptionKey", "sub-secret-1").param("apiUser", "api-user-1")
                        .param("apiKey", "api-secret-1"))
                .andExpect(redirectedUrl("/admin/merchants/" + merchantId + "#credentials"));
        String page = adminPage("/admin/merchants/" + merchantId);
        assertThat(page).contains("MTN").doesNotContain("sub-secret-1").doesNotContain("api-secret-1");

        // Portal user for the merchant.
        String username = "user-" + code;
        mvc.perform(post("/admin/merchants/{id}/users", merchantId).with(adminUser()).with(csrf())
                        .param("username", username).param("password", "long-enough-password"))
                .andExpect(redirectedUrl("/admin/merchants/" + merchantId + "#users"));
        assertThat(users.loadUserByUsername(username).merchantId()).isEqualTo(UUID.fromString(merchantId));
    }

    @Test
    void adminIssuesAndRevokesKeysWithHtmx() throws Exception {
        String fragment = htmxPost("/admin/merchants/" + shop.id() + "/api-keys", adminUser(), "environment", "LIVE");
        assertThat(fragment).contains("mk_live_").contains("hx-swap-oob=\"true\"").doesNotContain("<html");
        String key = fragment.replaceAll("(?s).*id=\"issued-key-value\">([^<]+)<.*", "$1");
        assertThat(key).startsWith("mk_live_").hasSizeGreaterThan(30);
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + key)).andExpect(status().isOk());

        String keyId = jdbc.queryForObject("select id::text from merchant_api_keys where key_prefix = ?",
                String.class, key.substring(0, 12));
        String row = htmxPost("/admin/merchants/" + shop.id() + "/api-keys/" + keyId + "/revoke", adminUser());
        assertThat(row).startsWith("<tr").contains("Revoked");
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + key)).andExpect(status().isUnauthorized());
    }

    @Test
    void adminReplaysDeadWebhook() throws Exception {
        awaitDeadWebhook(paymentId);
        String webhookId = jdbc.queryForObject("select id::text from webhook_outbox where payment_id = ?::uuid",
                String.class, paymentId);

        String row = htmxPost("/admin/webhooks/" + webhookId + "/replay", adminUser());
        assertThat(row).startsWith("<tr").contains("Re-queued");

        // Without htmx (detail page form) it redirects back to the delivery.
        mvc.perform(post("/admin/webhooks/{id}/replay", webhookId).with(adminUser()).with(csrf()))
                .andExpect(redirectedUrl("/admin/webhooks/" + webhookId));
    }

    @Test
    void adminRechecksPaymentAndRunsReconciliation() throws Exception {
        mvc.perform(post("/admin/payments/{id}/recheck", paymentId).with(adminUser()).with(csrf()))
                .andExpect(redirectedUrl("/admin/payments/" + paymentId));
        mvc.perform(post("/admin/reconciliation/run").with(adminUser()).with(csrf()))
                .andExpect(redirectedUrl("/admin/reconciliation"));
    }

    @Test
    void formPostsWithoutCsrfAreRejected() throws Exception {
        mvc.perform(post("/admin/reconciliation/run").with(adminUser())).andExpect(status().isForbidden());
        mvc.perform(post("/portal/api-keys").with(portalUser(shop)).param("environment", "TEST"))
                .andExpect(status().isForbidden());
    }

    // --- merchant portal ---

    @Test
    void portalPagesRenderOwnData() throws Exception {
        RequestPostProcessor me = portalUser(shop);
        assertThat(page("/portal", me)).contains("Latest transactions").contains("256772***456");
        assertThat(page("/portal/payments", me)).contains(paymentId.substring(0, 8)).doesNotContain("<th>Merchant</th>");
        String detail = page("/portal/payments/" + paymentId, me);
        assertThat(detail).contains("Status history").doesNotContain("PROVIDER_CALL");
        assertThat(page("/portal/api-keys", me)).contains("mk_test_");
        assertThat(page("/portal/webhooks", me)).contains("http://127.0.0.1:1/hooks");
    }

    @Test
    void portalNeverShowsAnotherMerchantsData() throws Exception {
        TestMerchant other = newMerchant("AGGREGATOR", "TEST", "http://127.0.0.1:1/other");
        String otherReference = "other-" + UUID.randomUUID();
        String otherPayment = createPayment(other, "0772123456", otherReference);
        awaitPaymentStatus(otherPayment, "SUCCESSFUL");
        awaitDeadWebhook(otherPayment);
        String otherWebhook = jdbc.queryForObject("select id::text from webhook_outbox where payment_id = ?::uuid",
                String.class, otherPayment);
        String otherKey = jdbc.queryForObject("select id::text from merchant_api_keys where merchant_id = ?::uuid",
                String.class, other.id());

        RequestPostProcessor me = portalUser(shop);
        assertThat(page("/portal/payments", me)).doesNotContain(otherReference);
        assertThat(page("/portal/payments?q=" + otherPayment, me)).contains("No transactions match");
        mvc.perform(get("/portal/payments/{id}", otherPayment).with(me)).andExpect(status().isNotFound());
        mvc.perform(get("/portal/webhooks/{id}", otherWebhook).with(me)).andExpect(status().isNotFound());
        mvc.perform(post("/portal/webhooks/{id}/replay", otherWebhook).with(me).with(csrf()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/portal/api-keys/{id}/revoke", otherKey).with(me).with(csrf()))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select revoked_at is null from merchant_api_keys where id = ?::uuid",
                Boolean.class, otherKey)).isTrue();
    }

    @Test
    void portalManagesKeysAndWebhooks() throws Exception {
        RequestPostProcessor me = portalUser(shop);

        String issued = htmxPost("/portal/api-keys", me, "environment", "TEST");
        assertThat(issued).contains("mk_test_");

        mvc.perform(post("/portal/webhooks/url").with(me).with(csrf()).param("webhookUrl", "ftp://nope"))
                .andExpect(redirectedUrl("/portal/webhooks"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash()
                        .attribute("error", "Webhook URL must be an absolute http(s) URL"));
        mvc.perform(post("/portal/webhooks/url").with(me).with(csrf())
                        .param("webhookUrl", "https://shop.example.com/hooks"))
                .andExpect(redirectedUrl("/portal/webhooks"));
        assertThat(jdbc.queryForObject("select webhook_url from merchants where id = ?::uuid", String.class, shop.id()))
                .isEqualTo("https://shop.example.com/hooks");

        String secret = htmxPost("/portal/webhooks/secret", me);
        assertThat(secret).contains("whsec_").doesNotContain(shop.webhookSecret());

        String test = htmxPost("/portal/webhooks/test", me);
        assertThat(test).contains("Test webhook queued").contains("webhook.test")
                .contains("hx-swap-oob=\"afterbegin:#deliveries-body\"");
    }

    @Test
    void htmxErrorsAreSwappedIntoTheFlashArea() throws Exception {
        RequestPostProcessor me = portalUser(shop);
        mvc.perform(post("/portal/webhooks/url").with(me).with(csrf()).param("webhookUrl", ""))
                .andExpect(redirectedUrl("/portal/webhooks"));

        String body = mvc.perform(post("/portal/webhooks/test").with(me).with(csrf()).header("HX-Request", "true"))
                .andExpect(status().isOk())
                .andExpect(header().string("HX-Retarget", "#flash"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("No webhook URL is configured");
    }

    @Test
    void userChangesOwnPassword() throws Exception {
        String username = "pw-" + UUID.randomUUID().toString().substring(0, 8);
        users.create(username, "initial-password", UserRole.MERCHANT, UUID.fromString(shop.id()));
        RequestPostProcessor me = user(users.loadUserByUsername(username));

        mvc.perform(post("/account/password").with(me).with(csrf()).param("currentPassword", "wrong-password")
                        .param("newPassword", "brand-new-password").param("confirmPassword", "brand-new-password"))
                .andExpect(redirectedUrl("/account/password"));
        mvc.perform(post("/account/password").with(me).with(csrf()).param("currentPassword", "initial-password")
                        .param("newPassword", "brand-new-password").param("confirmPassword", "brand-new-password"))
                .andExpect(redirectedUrl("/portal"));

        mvc.perform(formLogin("/login").user(username).password("brand-new-password")).andExpect(redirectedUrl("/"));
    }

    // --- helpers ---

    private RequestPostProcessor adminUser() {
        return user(users.loadUserByUsername(ADMIN_USER));
    }

    /** A portal login for the merchant, created on first use. */
    private RequestPostProcessor portalUser(TestMerchant m) {
        String username = "portal-" + m.code();
        try {
            users.loadUserByUsername(username);
        } catch (org.springframework.security.core.userdetails.UsernameNotFoundException e) {
            users.create(username, PORTAL_PASSWORD, UserRole.MERCHANT, UUID.fromString(m.id()));
        }
        return user(users.loadUserByUsername(username));
    }

    private String adminPage(String path) throws Exception {
        return page(path, adminUser());
    }

    private String page(String path, RequestPostProcessor who) throws Exception {
        return mvc.perform(get(path).with(who))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String htmxPost(String path, RequestPostProcessor who, String... params) throws Exception {
        var req = post(path).with(who).with(csrf()).header("HX-Request", "true");
        for (int i = 0; i < params.length; i += 2) {
            req.param(params[i], params[i + 1]);
        }
        return mvc.perform(req)
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("HX-Retarget"))
                .andReturn().getResponse().getContentAsString().strip();
    }

    private String createPayment(TestMerchant m, String msisdn, String reference) throws Exception {
        String res = mvc.perform(post("/api/v1/payments")
                        .header("Authorization", m.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 5000, "msisdn": "%s", "merchantReference": "%s"}
                                """.formatted(msisdn, reference)))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return parse(res).at("/id").asString();
    }

    private void awaitPaymentStatus(String id, String expected) {
        await().atMost(Duration.ofSeconds(5)).until(() -> expected.equals(
                jdbc.queryForObject("select status from payments where id = ?::uuid", String.class, id)));
    }

    /** Scheduling is off in tests, so retries are driven here (test schedule: 2 retries, 100ms apart). */
    private void awaitDeadWebhook(String id) {
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(150)).until(() -> {
            dispatcher.dispatchDue();
            return "DEAD".equals(jdbc.query("select status from webhook_outbox where payment_id = ?::uuid",
                    rs -> rs.next() ? rs.getString(1) : null, id));
        });
    }
}
