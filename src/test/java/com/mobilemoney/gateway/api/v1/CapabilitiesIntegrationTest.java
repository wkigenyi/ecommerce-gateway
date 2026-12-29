package com.mobilemoney.gateway.api.v1;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;

/** What a shop reads when it connects must be what payments then accept. */
class CapabilitiesIntegrationTest extends IntegrationTest {

    private static final String MOMO = "$.paymentMethods[0]";
    private static final String CARD = "$.paymentMethods[1]";

    static final WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    @Autowired
    JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
        server.start();
        server.stubFor(WireMock.post(urlEqualTo("/ok")).willReturn(aResponse().withStatus(200)));
        server.stubFor(WireMock.post(urlEqualTo("/wrong-secret")).willReturn(aResponse().withStatus(400)));
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    @Test
    void theReportedLimitsAreTheOnesPaymentsAreHeldTo() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST");
        capabilities(m)
                .andExpect(jsonPath("$.merchantCode").value(m.code()))
                .andExpect(jsonPath("$.environment").value("TEST"))
                .andExpect(jsonPath("$.currencies.length()").value(1))
                .andExpect(jsonPath("$.currencies[0]").value("UGX"))
                .andExpect(jsonPath(MOMO + ".method").value("MOBILE_MONEY"))
                .andExpect(jsonPath(MOMO + ".available").value(true))
                .andExpect(jsonPath(MOMO + ".limits[0].maxAmount").value(5_000_000))
                .andExpect(jsonPath(MOMO + ".networks[0].network").value("MTN"))
                .andExpect(jsonPath(MOMO + ".networks[1].available").value(true))
                .andExpect(jsonPath(CARD + ".method").value("CARD"))
                .andExpect(jsonPath(CARD + ".available").value(false))
                .andExpect(jsonPath(CARD + ".unavailableCode").value("PAYMENT_METHOD_NOT_ENABLED"))
                .andExpect(jsonPath(CARD + ".networks").doesNotExist());

        change(m, "{\"maxAmount\":20000,\"cardsEnabled\":true,\"cardMaxAmount\":30000}");
        capabilities(m)
                .andExpect(jsonPath(MOMO + ".limits[0].currency").value("UGX"))
                .andExpect(jsonPath(MOMO + ".limits[0].minAmount").value(500))
                .andExpect(jsonPath(MOMO + ".limits[0].maxAmount").value(20_000))
                .andExpect(jsonPath(CARD + ".available").value(true))
                .andExpect(jsonPath(CARD + ".limits[0].maxAmount").value(30_000));
        pay(m, 500, "UGX").andExpect(status().isAccepted());
        pay(m, 20_000, "UGX").andExpect(status().isAccepted());
        pay(m, 499, "UGX").andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));
        pay(m, 20_001, "UGX").andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));
        pay(m, 1_000, "KES").andExpect(jsonPath("$.code").value("UNSUPPORTED_CURRENCY"));

        // Below the platform's minimum: nothing can be paid, so it is not offered.
        change(m, "{\"maxAmount\":100}");
        capabilities(m).andExpect(jsonPath(MOMO + ".available").value(false))
                .andExpect(jsonPath(MOMO + ".unavailableCode").value("AMOUNT_LIMIT_EXCEEDED"))
                .andExpect(jsonPath(MOMO + ".limits.length()").value(0));
    }

    @Test
    void aLiveKeyReportsWhatIsMissingForLivePayments() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE", url("/ok"));
        change(m, "{\"cardsEnabled\":true}");
        capabilities(m)
                .andExpect(jsonPath("$.environment").value("LIVE"))
                .andExpect(jsonPath(MOMO + ".available").value(false))
                .andExpect(jsonPath(MOMO + ".unavailableCode").value("PROVIDER_UNAVAILABLE"))
                .andExpect(jsonPath(MOMO + ".networks[0].available").value(false))
                .andExpect(jsonPath(CARD + ".unavailableCode").value("CARD_PAYMENTS_TEST_ONLY"));

        jdbc.update("insert into merchant_billing (merchant_id, blocked_reason, blocked_at, updated_at) "
                + "values (?::uuid, 'invoice INV-1 is overdue', now(), now())", m.id());
        capabilities(m).andExpect(jsonPath(MOMO + ".unavailableCode").value("BILLING_BLOCKED"))
                .andExpect(jsonPath(CARD + ".unavailableCode").value("BILLING_BLOCKED"));
        // The block is on LIVE payments only.
        capabilities("Bearer " + issueApiKey(m.id(), "TEST")).andExpect(jsonPath(MOMO + ".available").value(true));
    }

    @Test
    void aTestWebhookCanBeFollowedByItsId() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST");
        capabilities(m).andExpect(jsonPath("$.webhook.state").value("NOT_SET"));

        change(m, "{\"webhookUrl\":\"" + url("/wrong-secret") + "\"}");
        String refused = sendTest(m);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> delivery(m, refused)
                .andExpect(jsonPath("$.event").value("webhook.test"))
                .andExpect(jsonPath("$.attempts").value(org.hamcrest.Matchers.greaterThan(0)))
                .andExpect(jsonPath("$.lastResponseCode").value(400)));
        capabilities(m).andExpect(jsonPath("$.webhook.state").value("FAILING"));

        change(m, "{\"webhookUrl\":\"" + url("/ok") + "\"}");
        String accepted = sendTest(m);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> delivery(m, accepted)
                .andExpect(jsonPath("$.status").value("DELIVERED")));
        capabilities(m).andExpect(jsonPath("$.webhook.state").value("WORKING"))
                .andExpect(jsonPath("$.webhook.url").value(url("/ok")));

        // Not another merchant's, nor another environment's.
        delivery(newMerchant("AGGREGATOR", "TEST"), accepted).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/webhooks/{id}", accepted)
                .header("Authorization", "Bearer " + issueApiKey(m.id(), "LIVE"))).andExpect(status().isNotFound());
        delivery(m, UUID.randomUUID().toString()).andExpect(status().isNotFound());
    }

    @Test
    void aKeyIsNeeded() throws Exception {
        mvc.perform(get("/api/v1/capabilities")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/webhooks/{id}", UUID.randomUUID())).andExpect(status().isUnauthorized());
    }

    private ResultActions capabilities(TestMerchant m) throws Exception {
        return capabilities(m.bearer());
    }

    private ResultActions capabilities(String bearer) throws Exception {
        return mvc.perform(get("/api/v1/capabilities").header("Authorization", bearer)).andExpect(status().isOk());
    }

    private ResultActions delivery(TestMerchant m, String id) throws Exception {
        return mvc.perform(get("/api/v1/webhooks/{id}", id).header("Authorization", m.bearer()));
    }

    private String sendTest(TestMerchant m) throws Exception {
        return parse(mvc.perform(post("/api/v1/webhooks/test").header("Authorization", m.bearer()))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString())
                .at("/webhookId").asString();
    }

    private void change(TestMerchant m, String body) throws Exception {
        mvc.perform(patch("/api/admin/merchants/{id}", m.id()).with(admin())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
    }

    private ResultActions pay(TestMerchant m, long amount, String currency) throws Exception {
        return mvc.perform(post("/api/v1/payments").header("Authorization", m.bearer())
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + ",\"currency\":\"" + currency
                        + "\",\"msisdn\":\"0772123456\",\"merchantReference\":\"" + uniqueCode("r") + "\"}"));
    }

    private static String url(String path) {
        return "http://localhost:" + server.port() + path;
    }
}
