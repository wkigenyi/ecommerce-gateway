package com.mobilemoney.gateway.provider.card.flutterwave;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;

/** A demonstration set-up: the mock is on, and TEST cards still go to Flutterwave's test account (WireMock here). */
class FlutterwaveTestCardsIntegrationTest extends IntegrationTest {

    static final WireMockServer flutterwave = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final String PAGE = "https://checkout.flutterwave.com/v3/hosted/pay/flwlnk-02test";

    static {
        flutterwave.start();
    }

    @DynamicPropertySource
    static void flutterwaveProperties(DynamicPropertyRegistry registry) {
        registry.add("gateway.providers.flutterwave.enabled", () -> "true");
        registry.add("gateway.providers.flutterwave.base-url", flutterwave::baseUrl);
        registry.add("gateway.providers.flutterwave.test-secret-key", () -> "FLWSECK_TEST-key-X");
        registry.add("gateway.providers.flutterwave.test-webhook-hash", () -> "test-hash");
        registry.add("gateway.providers.flutterwave.customer-email", () -> "payments@example.com");
        registry.add("gateway.providers.flutterwave.for-test-payments", () -> "true");
    }

    @AfterAll
    static void stop() {
        flutterwave.stop();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void testCardsGoToFlutterwaveAndMobileMoneyStaysSimulated() throws Exception {
        flutterwave.stubFor(post(urlEqualTo("/v3/payments")).willReturn(okJson(
                "{\"status\":\"success\",\"data\":{\"link\":\"" + PAGE + "\"}}")));
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(patch("/api/admin/merchants/{id}", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":true}"))
                .andExpect(status().isOk());

        JsonNode card = newSession(shop);
        assertThat(pay(card, "{\"method\":\"CARD\"}").at("/redirectUrl").asString()).isEqualTo(PAGE);
        flutterwave.verify(postRequestedFor(urlEqualTo("/v3/payments"))
                .withHeader("Authorization", equalTo("Bearer FLWSECK_TEST-key-X")));
        Map<String, Object> p = payment(card);
        assertThat(p).containsEntry("provider", "FLUTTERWAVE").containsEntry("environment", "TEST")
                .containsEntry("simulated", false);

        String ref = (String) p.get("provider_ref");
        flutterwave.stubFor(get(urlPathEqualTo("/v3/transactions/verify_by_reference"))
                .withQueryParam("tx_ref", equalTo(ref)).willReturn(okJson("""
                        {"status":"success","data":{"id":77,"tx_ref":"%s","amount":20000,"currency":"UGX",
                         "status":"successful","card":{"last_4digits":"4246","type":"VISA"}}}
                        """.formatted(ref))));
        mvc.perform(MockMvcRequestBuilders.post("/callbacks/cards/flutterwave").header("verif-hash", "test-hash")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"event\":\"charge.completed\",\"data\":"
                                + "{\"id\":77,\"tx_ref\":\"" + ref + "\",\"status\":\"successful\"}}"))
                .andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(payment(card)).containsEntry("status", "SUCCESSFUL").containsEntry("card_last4", "4246"));

        JsonNode momo = newSession(shop);
        pay(momo, "{\"method\":\"MOBILE_MONEY\",\"msisdn\":\"0772123456\"}");
        assertThat(payment(momo)).containsEntry("simulated", true);
    }

    private JsonNode pay(JsonNode session, String body) throws Exception {
        String url = session.at("/url").asString();
        return parse(mvc.perform(MockMvcRequestBuilders.post("/api/public/checkout/{token}/pay",
                                url.substring(url.lastIndexOf('/') + 1))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private Map<String, Object> payment(JsonNode session) {
        return jdbc.queryForMap("select provider, environment, simulated, provider_ref, status, card_last4 from payments "
                + "where checkout_session_id = ?::uuid", session.at("/id").asString());
    }

    private JsonNode newSession(TestMerchant m) throws Exception {
        return parse(mvc.perform(MockMvcRequestBuilders.post("/api/v1/checkout-sessions")
                        .header("Authorization", m.bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":20000,\"merchantReference\":\"" + uniqueCode("fwt") + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }
}
