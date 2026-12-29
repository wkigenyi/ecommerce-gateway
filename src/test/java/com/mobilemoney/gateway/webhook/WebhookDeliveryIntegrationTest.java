package com.mobilemoney.gateway.webhook;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;

class WebhookDeliveryIntegrationTest extends IntegrationTest {

    static WireMockServer merchantServer;

    @Autowired
    WebhookDispatcher dispatcher;

    @BeforeAll
    static void startMerchantServer() {
        merchantServer = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        merchantServer.start();
    }

    @AfterAll
    static void stopMerchantServer() {
        merchantServer.stop();
    }

    @Test
    void successfulPaymentDeliversSignedWebhook() throws Exception {
        stub("/hooks/success", 200);
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/hooks/success"));
        String paymentId = createPayment(m, "0772123456", null);

        LoggedRequest req = awaitRequests("/hooks/success", 1).getFirst();
        String body = req.getBodyAsString();
        long now = Instant.now().getEpochSecond();
        assertThat(WebhookSigner.verify(req.getHeader("X-Signature"), m.webhookSecret(), body, now, 300)).isTrue();
        assertThat(req.getHeader("Content-Type")).startsWith("application/json");
        assertThat(req.getHeader("X-Webhook-Event")).isEqualTo("payment.succeeded");

        JsonNode event = parse(body);
        assertThat(event.at("/type").asString()).isEqualTo("payment.succeeded");
        assertThat(event.at("/id").asString()).isEqualTo(req.getHeader("X-Webhook-Id"));
        assertThat(event.at("/environment").asString()).isEqualTo("TEST");
        assertThat(event.at("/data/id").asString()).isEqualTo(paymentId);
        assertThat(event.at("/data/status").asString()).isEqualTo("SUCCESSFUL");
        assertThat(event.at("/data/amount").asLong()).isEqualTo(5000);

        JsonNode delivery = firstDelivery(paymentId);
        assertThat(delivery.at("/status").asString()).isEqualTo("DELIVERED");
        assertThat(delivery.at("/attempts").asInt()).isEqualTo(1);
        assertThat(delivery.at("/lastResponseCode").asInt()).isEqualTo(200);
    }

    @Test
    void failedPaymentSendsFailureEvent() throws Exception {
        stub("/hooks/failed", 204);
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/hooks/failed"));
        createPayment(m, "0772000001", null);

        JsonNode event = parse(awaitRequests("/hooks/failed", 1).getFirst().getBodyAsString());
        assertThat(event.at("/type").asString()).isEqualTo("payment.failed");
        assertThat(event.at("/data/failureReason").asString()).contains("declined");
    }

    @Test
    void perPaymentCallbackUrlOverridesMerchantUrl() throws Exception {
        stub("/hooks/merchant-default", 200);
        stub("/hooks/override", 200);
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/hooks/merchant-default"));
        createPayment(m, "0772123456", url("/hooks/override"));

        awaitRequests("/hooks/override", 1);
        assertThat(merchantServer.findAll(postRequestedFor(urlEqualTo("/hooks/merchant-default")))).isEmpty();
    }

    @Test
    void retriesThenDeadThenAdminReplay() throws Exception {
        stub("/hooks/flaky", 500);
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/hooks/flaky"));
        String paymentId = createPayment(m, "0772123456", null);

        // Test schedule is 2 retries (100ms apart): 3 attempts in total, then DEAD.
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(150)).untilAsserted(() -> {
            dispatcher.dispatchDue();
            assertThat(firstDelivery(paymentId).at("/status").asString()).isEqualTo("DEAD");
        });
        JsonNode dead = firstDelivery(paymentId);
        assertThat(dead.at("/attempts").asInt()).isEqualTo(3);
        assertThat(dead.at("/lastResponseCode").asInt()).isEqualTo(500);
        assertThat(merchantServer.findAll(postRequestedFor(urlEqualTo("/hooks/flaky")))).hasSize(3);

        // Merchant fixes their endpoint; admin replays.
        stub("/hooks/flaky", 200);
        mvc.perform(post("/api/admin/webhooks/{id}/replay", dead.at("/id").asString()).with(admin()))
                .andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(firstDelivery(paymentId).at("/status").asString()).isEqualTo("DELIVERED"));
    }

    @Test
    void slowEndpointCountsAsFailedAttempt() throws Exception {
        merchantServer.stubFor(WireMock.post("/hooks/slow")
                .willReturn(aResponse().withStatus(200).withFixedDelay(3_000)));
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", url("/hooks/slow"));
        String paymentId = createPayment(m, "0772123456", null);

        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            JsonNode d = firstDelivery(paymentId);
            assertThat(d.at("/attempts").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(d.at("/lastError").asString()).startsWith("Timed out");
        });
    }

    @Test
    void merchantWithoutWebhookUrlHasItsEventKeptButNotSent() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", null);
        String paymentId = createPayment(m, "0772123456", null);
        awaitPaymentStatus(m, paymentId, "SUCCESSFUL");
        JsonNode kept = firstDelivery(paymentId);
        assertThat(kept.at("/status").asString()).isEqualTo("SKIPPED");
        assertThat(kept.at("/attempts").asInt()).isZero();
        assertThat(kept.at("/targetUrl").isMissingNode()).isTrue();
    }

    @Test
    void merchantCanSendTestWebhook() throws Exception {
        stub("/hooks/test-event", 200);
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE", url("/hooks/test-event"));
        mvc.perform(post("/api/v1/webhooks/test").header("Authorization", m.bearer()))
                .andExpect(status().isAccepted());

        LoggedRequest req = awaitRequests("/hooks/test-event", 1).getFirst();
        JsonNode event = parse(req.getBodyAsString());
        assertThat(event.at("/type").asString()).isEqualTo("webhook.test");
        assertThat(event.at("/environment").asString()).isEqualTo("LIVE");
        assertThat(WebhookSigner.verify(req.getHeader("X-Signature"), m.webhookSecret(), req.getBodyAsString(),
                Instant.now().getEpochSecond(), 300)).isTrue();
    }

    // --- helpers ---

    private static void stub(String path, int status) {
        merchantServer.stubFor(WireMock.post(path).willReturn(aResponse().withStatus(status)));
    }

    private static String url(String path) {
        return "http://localhost:" + merchantServer.port() + path;
    }

    private static List<LoggedRequest> awaitRequests(String path, int count) {
        await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(100)).until(() ->
                merchantServer.findAll(postRequestedFor(urlEqualTo(path))).size() >= count);
        return merchantServer.findAll(postRequestedFor(urlEqualTo(path)));
    }

    private String createPayment(TestMerchant m, String msisdn, String callbackUrl) throws Exception {
        String body = """
                {"amount": 5000, "msisdn": "%s", "merchantReference": "%s"%s}
                """.formatted(msisdn, UUID.randomUUID(),
                callbackUrl == null ? "" : ",\"callbackUrl\":\"" + callbackUrl + "\"");
        String res = mvc.perform(post("/api/v1/payments").header("Authorization", m.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return parse(res).at("/id").asString();
    }

    private void awaitPaymentStatus(TestMerchant m, String id, String expected) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(parse(mvc.perform(
                        get("/api/v1/payments/{id}", id).header("Authorization", m.bearer()))
                .andReturn().getResponse().getContentAsString()).at("/status").asString()).isEqualTo(expected));
    }

    /** Asserts (so Awaitility keeps polling) that a delivery exists yet, and returns it. */
    private JsonNode firstDelivery(String paymentId) throws Exception {
        List<JsonNode> all = deliveriesFor(paymentId);
        assertThat(all).as("webhook deliveries for payment %s", paymentId).isNotEmpty();
        return all.getFirst();
    }

    private List<JsonNode> deliveriesFor(String paymentId) throws Exception {
        String res = mvc.perform(get("/api/admin/webhooks").param("paymentId", paymentId).with(admin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<JsonNode> list = new java.util.ArrayList<>();
        parse(res).forEach(list::add);
        return list;
    }
}
