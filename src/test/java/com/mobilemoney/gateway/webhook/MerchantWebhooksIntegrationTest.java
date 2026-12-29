package com.mobilemoney.gateway.webhook;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** Missed webhooks: corrected URLs, events that had no URL, the notice, and the check shown before going live. */
class MerchantWebhooksIntegrationTest extends IntegrationTest {

    static final WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    @Autowired
    WebhookDispatcher dispatcher;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    UserService users;

    @BeforeAll
    static void start() {
        server.start();
        for (String path : List.of("/good", "/callback")) {
            server.stubFor(WireMock.post(urlEqualTo(path)).willReturn(aResponse().withStatus(200)));
        }
        server.stubFor(WireMock.post(urlEqualTo("/bad")).willReturn(aResponse().withStatus(500).withBody("broken")));
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    @Test
    void retriesAndReplaysGoToTheCorrectedUrlAndTheMerchantIsToldOnceADay() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/bad"));
        String first = pay(m, null);
        String second = pay(m, null);
        awaitStatus(first, "DEAD");
        awaitStatus(second, "DEAD");
        List<String> notices = jdbc.queryForList("select body from notifications where merchant_id = ?::uuid "
                + "and purpose = 'WEBHOOK_FAILING'", String.class, m.id());
        assertThat(notices).hasSize(2).allSatisfy(b -> assertThat(b).contains("TEST").contains(m.code()));
        check(m).andExpect(jsonPath("$.state").value("FAILING"))
                .andExpect(jsonPath("$.lastError").value("HTTP 500: broken"))
                .andExpect(jsonPath("$.missed").value(2));

        setUrl(m, url("/good"));
        check(m).andExpect(jsonPath("$.state").value("UNTESTED"));
        mvc.perform(post("/api/admin/webhooks/{id}/replay", delivery(first)).with(admin())).andExpect(status().isOk());
        awaitStatus(first, "DELIVERED");
        assertThat(jdbc.queryForObject("select target_url from webhook_outbox where payment_id = ?::uuid", String.class,
                first)).isEqualTo(url("/good"));
        check(m).andExpect(jsonPath("$.state").value("WORKING")).andExpect(jsonPath("$.missed").value(1))
                .andExpect(jsonPath("$.lastDeliveredAt").isNotEmpty());
    }

    @Test
    void eventsWithoutAUrlAreKeptAndSentOnceThereIsOne() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST");
        String user = users.create(uniqueCode("wh"), "correct-password", UserRole.MERCHANT, UUID.fromString(m.id()))
                .getId().toString();
        String payment = pay(m, null);
        awaitStatus(payment, "SKIPPED");
        mvc.perform(as(user, get("/api/ui/portal/webhook-settings/check"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("NOT_SET")).andExpect(jsonPath("$.missed").value(1));
        mvc.perform(as(user, get("/api/ui/portal/webhooks").param("status", "SKIPPED")))
                .andExpect(jsonPath("$.totalItems").value(1));
        // Nowhere to send it yet.
        mvc.perform(as(user, post("/api/ui/portal/webhook-settings/resend-missed"))).andExpect(status().isBadRequest());
        mvc.perform(as(user, post("/api/ui/portal/webhooks/{id}/replay", delivery(payment))))
                .andExpect(status().isBadRequest());

        setUrl(m, url("/good"));
        // Older than the window: left alone.
        String old = UUID.randomUUID().toString();
        jdbc.update("insert into webhook_outbox (id, merchant_id, payment_id, event_type, payload, status, "
                + "next_attempt_at, created_at) select ?::uuid, merchant_id, payment_id, event_type, payload, 'SKIPPED', "
                + "now(), now() - interval '8 days' from webhook_outbox where payment_id = ?::uuid", old, payment);
        mvc.perform(as(user, post("/api/ui/portal/webhook-settings/resend-missed"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.queued").value(1));
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            dispatcher.dispatchDue();
            assertThat(jdbc.queryForObject("select count(*) from webhook_outbox where payment_id = ?::uuid "
                    + "and status = 'DELIVERED'", Integer.class, payment)).isEqualTo(1);
        });
        assertThat(jdbc.queryForObject("select status from webhook_outbox where id = ?::uuid", String.class, old))
                .isEqualTo("SKIPPED");
    }

    /** A newer event failed; once the endpoint is fixed, an older one resent to it shows that it works. */
    @Test
    void theCheckGoesByTheLatestAttemptNotTheNewestEvent() throws Exception {
        server.stubFor(WireMock.post(urlEqualTo("/fixed-later")).willReturn(aResponse().withStatus(503)));
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/fixed-later"));
        String older = pay(m, null);
        awaitStatus(older, "DEAD");
        String newer = pay(m, null);
        awaitStatus(newer, "DEAD");
        check(m).andExpect(jsonPath("$.state").value("FAILING"));

        server.stubFor(WireMock.post(urlEqualTo("/fixed-later")).willReturn(aResponse().withStatus(200)));
        mvc.perform(post("/api/admin/webhooks/{id}/replay", delivery(older)).with(admin())).andExpect(status().isOk());
        awaitStatus(older, "DELIVERED");
        check(m).andExpect(jsonPath("$.state").value("WORKING")).andExpect(jsonPath("$.lastError").doesNotExist());
    }

    @Test
    void aPaymentsOwnCallbackUrlStaysItsTarget() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/good"));
        String payment = pay(m, url("/callback"));
        awaitStatus(payment, "DELIVERED");
        int before = server.findAll(postRequestedFor(urlEqualTo("/callback"))).size();
        mvc.perform(post("/api/admin/webhooks/{id}/replay", delivery(payment)).with(admin())).andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                assertThat(server.findAll(postRequestedFor(urlEqualTo("/callback")))).hasSize(before + 1));
    }

    @Test
    void anAdminTestsAMerchantsWebhookBeforeApprovingIt() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/good"));
        check(m).andExpect(jsonPath("$.state").value("UNTESTED"));
        mvc.perform(post("/api/admin/merchants/{id}/webhooks/test", m.id()).with(admin()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.webhookId").isNotEmpty());
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                check(m).andExpect(jsonPath("$.state").value("WORKING")).andExpect(jsonPath("$.missed").value(0)));
        // Removing the URL while a delivery waits: it is kept as SKIPPED, not sent.
        String payment = pay(m, null);
        awaitStatus(payment, "DELIVERED");
        jdbc.update("update webhook_outbox set status = 'PENDING', next_attempt_at = now() where payment_id = ?::uuid", payment);
        setUrl(m, "");
        awaitStatus(payment, "SKIPPED");
    }

    private void awaitStatus(String paymentId, String expected) {
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(120)).untilAsserted(() -> {
            dispatcher.dispatchDue();
            assertThat(jdbc.queryForList("select status from webhook_outbox where payment_id = ?::uuid", String.class,
                    paymentId)).containsExactly(expected);
        });
    }

    private String delivery(String paymentId) {
        return jdbc.queryForObject("select id::text from webhook_outbox where payment_id = ?::uuid", String.class, paymentId);
    }

    private ResultActions check(TestMerchant m) throws Exception {
        return mvc.perform(get("/api/admin/merchants/{id}/webhooks/check", m.id()).with(admin())).andExpect(status().isOk());
    }

    private void setUrl(TestMerchant m, String url) throws Exception {
        mvc.perform(patch("/api/admin/merchants/{id}", m.id()).with(admin()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"webhookUrl\":\"" + url + "\"}")).andExpect(status().isOk());
    }

    private String pay(TestMerchant m, String callbackUrl) throws Exception {
        return parse(mvc.perform(post("/api/v1/payments").header("Authorization", m.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"" + UUID.randomUUID()
                                + "\"" + (callbackUrl == null ? "" : ",\"callbackUrl\":\"" + callbackUrl + "\"") + "}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).at("/id").asString();
    }

    private static String url(String path) {
        return "http://localhost:" + server.port() + path;
    }

    private static MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer test-ui-token").header("X-UI-User", userId);
    }
}
