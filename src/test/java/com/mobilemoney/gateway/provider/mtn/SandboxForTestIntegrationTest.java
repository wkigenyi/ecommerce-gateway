package com.mobilemoney.gateway.provider.mtn;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;

/** The mock is on, TEST MTN payments still go to MTN's sandbox (WireMock here), and Airtel stays simulated. */
class SandboxForTestIntegrationTest extends IntegrationTest {

    static final WireMockServer mtn = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        mtn.start();
    }

    @DynamicPropertySource
    static void mtnProperties(DynamicPropertyRegistry r) {
        r.add("gateway.providers.mtn.enabled", () -> "true");
        r.add("gateway.providers.mtn.base-url", mtn::baseUrl);
        r.add("gateway.providers.mtn.subscription-key", () -> "platform-sub");
        r.add("gateway.providers.mtn.api-user", () -> "platform-user");
        r.add("gateway.providers.mtn.api-key", () -> "platform-key");
        r.add("gateway.providers.mtn.for-test-payments", () -> "true");
    }

    @AfterAll
    static void stop() {
        mtn.stop();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void onlyTestMtnPaymentsGoToTheSandbox() throws Exception {
        mtn.stubFor(post("/collection/token/").willReturn(okJson(
                "{\"access_token\":\"tok\",\"token_type\":\"access_token\",\"expires_in\":3600}")));
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(202)));
        var requests = postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay"));

        TestMerchant test = newMerchant("AGGREGATOR", "TEST");
        String id = parse(pay(test, "0772123456").andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        mtn.verify(1, requests);
        assertThat(payment(id)).containsEntry("provider", "MTN").containsEntry("simulated", false);

        String ref = mtn.findAll(requests).getFirst().getHeader("X-Reference-Id");
        mtn.stubFor(get("/collection/v1_0/requesttopay/" + ref).willReturn(okJson(
                "{\"status\":\"SUCCESSFUL\",\"financialTransactionId\":\"42\",\"externalId\":\"" + id + "\"}")));
        mvc.perform(MtnPaymentFlowIntegrationTest.postJson("/callbacks/mtn", "{\"externalId\":\"" + id + "\"}"))
                .andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(payment(id)).containsEntry("status", "SUCCESSFUL"));

        String airtel = parse(pay(test, "0752123456").andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        assertThat(payment(airtel)).containsEntry("provider", "AIRTEL").containsEntry("simulated", true);

        pay(newMerchant("AGGREGATOR", "LIVE"), "0772123456").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PROVIDER_UNAVAILABLE"));
        mtn.verify(1, requests);
    }

    private ResultActions pay(TestMerchant m, String msisdn) throws Exception {
        return mvc.perform(MtnPaymentFlowIntegrationTest.postJson("/api/v1/payments",
                        "{\"amount\":5000,\"msisdn\":\"" + msisdn + "\",\"merchantReference\":\"" + uniqueCode("sbx")
                                + "\"}")
                .header("Authorization", m.bearer()).header("Idempotency-Key", UUID.randomUUID().toString()));
    }

    private Map<String, Object> payment(String id) {
        return jdbc.queryForMap("select provider, simulated, status from payments where id = ?::uuid", id);
    }
}
