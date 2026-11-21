package com.mobilemoney.gateway.provider.airtel;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;

/** End to end with LIVE keys routed to the Airtel adapter, against a WireMock Airtel Money API. */
class AirtelPaymentFlowIntegrationTest extends IntegrationTest {

    static final WireMockServer airtel = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        airtel.start();
    }

    @DynamicPropertySource
    static void airtelProperties(DynamicPropertyRegistry r) {
        r.add("gateway.providers.airtel.enabled", () -> "true");
        r.add("gateway.providers.airtel.base-url", airtel::baseUrl);
        r.add("gateway.providers.airtel.client-id", () -> "platform-client");
        r.add("gateway.providers.airtel.client-secret", () -> "platform-secret");
        r.add("gateway.providers.airtel.read-timeout", () -> "2s");
    }

    @AfterAll
    static void stop() {
        airtel.stop();
    }

    @BeforeEach
    void stubs() {
        airtel.resetAll();
        airtel.stubFor(post("/auth/oauth2/token").willReturn(okJson(
                "{\"access_token\":\"tok\",\"expires_in\":\"180\",\"token_type\":\"bearer\"}")));
        airtel.stubFor(post("/merchant/v1/payments/").willReturn(okJson("""
                {"data":{"transaction":{"id":"x","status":"Success."}},
                 "status":{"code":"200","message":"Success.","result_code":"ESB000010",
                           "response_code":"DP00800001006","success":true}}
                """)));
    }

    @Test
    void callbackTriggersStatusCheckAndCompletesPayment() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        String paymentId = parse(createPayment(m, "0752123456").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.provider").value("AIRTEL"))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        String txnId = sentTransactionId();

        stubStatus(txnId, "TS", "MP210603.1234.L06941");
        callback("{\"transaction\":{\"id\":\"" + txnId + "\",\"message\":\"Paid\",\"status_code\":\"TS\","
                + "\"airtel_money_id\":\"MP210603.1234.L06941\"}}").andExpect(status().isOk());

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            JsonNode p = getPayment(m, paymentId);
            assertThat(p.at("/status").asString()).isEqualTo("SUCCESSFUL");
            assertThat(p.at("/providerTransactionId").asString()).isEqualTo("MP210603.1234.L06941");
        });
    }

    @Test
    void forgedCallbackCannotCompleteAPendingPayment() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        String paymentId = parse(createPayment(m, "0752123457").andReturn().getResponse().getContentAsString())
                .at("/id").asString();
        String txnId = sentTransactionId();
        stubStatus(txnId, "TIP", null);

        callback("{\"transaction\":{\"id\":\"" + txnId + "\",\"status_code\":\"TS\"}}").andExpect(status().isOk());

        await().atMost(Duration.ofSeconds(5)).until(() ->
                !airtel.findAll(getRequestedFor(urlEqualTo("/standard/v1/payments/" + txnId))).isEmpty());
        Thread.sleep(200);
        assertThat(getPayment(m, paymentId).at("/status").asString()).isEqualTo("PENDING");
    }

    @Test
    void directMerchantWithHashKeyRequiresValidCallbackHash() throws Exception {
        TestMerchant m = newMerchant("DIRECT", "LIVE");
        mvc.perform(put("/api/admin/merchants/{id}/credentials/AIRTEL", m.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"values\":{\"clientId\":\"merchant-client\",\"clientSecret\":\"merchant-secret\","
                                + "\"callbackHashKey\":\"hash-key\"}}"))
                .andExpect(status().is2xxSuccessful());
        String paymentId = parse(createPayment(m, "0752123458").andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        airtel.verify(postRequestedFor(urlEqualTo("/auth/oauth2/token")).withRequestBody(equalToJson(
                "{\"client_id\":\"merchant-client\",\"client_secret\":\"merchant-secret\","
                        + "\"grant_type\":\"client_credentials\"}")));
        String txnId = sentTransactionId();
        stubStatus(txnId, "TF", null);

        String txn = "{\"id\":\"" + txnId + "\",\"message\":\"Failed\",\"status_code\":\"TF\",\"airtel_money_id\":null}";
        callback("{\"transaction\":" + txn + "}").andExpect(status().isUnauthorized());
        callback("{\"transaction\":" + txn + ",\"hash\":\"" + hmac("wrong-key", txn) + "\"}")
                .andExpect(status().isUnauthorized());
        assertThat(airtel.findAll(getRequestedFor(urlEqualTo("/standard/v1/payments/" + txnId)))).isEmpty();

        callback("{\"transaction\":" + txn + ",\"hash\":\"" + hmac("hash-key", txn) + "\"}")
                .andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(getPayment(m, paymentId).at("/status").asString()).isEqualTo("FAILED"));
    }

    @Test
    void malformedAndUnknownCallbacksAreIgnored() throws Exception {
        callback("[]").andExpect(status().isBadRequest());
        callback("{\"transaction\":{\"id\":\"" + UUID.randomUUID().toString().replace("-", "") + "\"}}")
                .andExpect(status().isOk());
        callback("{\"transaction\":{\"id\":\"ABC123\"}}").andExpect(status().isOk());
    }

    @Test
    void rejectionAtInitiationFailsPayment() throws Exception {
        airtel.stubFor(post("/merchant/v1/payments/").willReturn(okJson("""
                {"data":{},"status":{"code":"200","message":"Refused","result_code":"ESB000001",
                 "response_code":"DP00800001007","success":false}}
                """)));
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        createPayment(m, "0752123459").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("Insufficient balance"));
    }

    // --- helpers ---

    private static String hmac(String key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    private String sentTransactionId() {
        var sent = airtel.findAll(postRequestedFor(urlEqualTo("/merchant/v1/payments/")));
        return parse(sent.getLast().getBodyAsString()).at("/transaction/id").asString();
    }

    private static void stubStatus(String txnId, String status, String airtelMoneyId) {
        airtel.stubFor(get("/standard/v1/payments/" + txnId).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("""
                        {"data":{"transaction":{"airtel_money_id":%s,"id":"%s","message":"m","status":"%s"}},
                         "status":{"code":"200","message":"SUCCESS","result_code":"ESB000010",
                                   "response_code":"DP00800001001","success":true}}
                        """.formatted(airtelMoneyId == null ? "null" : "\"" + airtelMoneyId + "\"", txnId, status))));
    }

    private static MockHttpServletRequestBuilder postJson(String url, String body) {
        return MockMvcRequestBuilders.post(url).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private ResultActions createPayment(TestMerchant m, String msisdn) throws Exception {
        return mvc.perform(postJson("/api/v1/payments", """
                {"amount": 5000, "msisdn": "%s", "merchantReference": "%s"}
                """.formatted(msisdn, UUID.randomUUID()))
                .header("Authorization", m.bearer())
                .header("Idempotency-Key", UUID.randomUUID().toString()));
    }

    private ResultActions callback(String body) throws Exception {
        return mvc.perform(postJson("/callbacks/airtel", body));
    }

    private JsonNode getPayment(TestMerchant m, String id) throws Exception {
        return parse(mvc.perform(MockMvcRequestBuilders.get("/api/v1/payments/{id}", id)
                        .header("Authorization", m.bearer()))
                .andReturn().getResponse().getContentAsString());
    }
}
