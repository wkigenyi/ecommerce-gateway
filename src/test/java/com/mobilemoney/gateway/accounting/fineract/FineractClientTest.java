package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.fineract.FineractClient.BatchRequest;
import com.mobilemoney.gateway.accounting.fineract.FineractClient.BatchResponse;
import com.mobilemoney.gateway.common.config.GatewayProperties;

class FineractClientTest {

    static WireMockServer fineract;

    FineractClient client;

    @BeforeAll
    static void start() {
        fineract = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        fineract.start();
    }

    @AfterAll
    static void stop() {
        fineract.stop();
    }

    @BeforeEach
    void setUp() {
        fineract.resetAll();
        var config = new GatewayProperties.Fineract(true, fineract.baseUrl() + "/api/v1/", "default", "mifos",
                "password", java.time.ZoneId.of("Africa/Kampala"), Duration.ofSeconds(2), Duration.ofSeconds(5),
                Duration.ofSeconds(60), Duration.ofSeconds(15), Duration.ofSeconds(5), false);
        client = new FineractClient(RestClient.builder(), config, JsonMapper.builder().build());
    }

    @Test
    void sendsABatchInOneTransactionWithAKeyPerRequest() {
        // As Fineract 1.16.1 answers a replay: the same responses, flagged as served from its cache.
        fineract.stubFor(post(urlEqualTo("/api/v1/batches?enclosingTransaction=true")).willReturn(okJson("""
                [{"requestId":1,"statusCode":200,"headers":[{"name":"x-served-from-cache","value":"true"}],
                  "body":"{\\"savingsId\\":2,\\"resourceId\\":6}"},
                 {"requestId":2,"statusCode":200,"headers":[],"body":"{\\"resourceId\\":6,\\"transactionId\\":\\"9\\"}"}]
                """)));

        List<BatchResponse> responses = client.batch(List.of(
                new BatchRequest(1, null, "POST", "savingsaccounts/2/charges", chargeBody(), "fee-1:1"),
                new BatchRequest(2, 1, "POST", "savingsaccounts/2/charges/$.resourceId?command=paycharge",
                        Map.of("amount", 50), "fee-1:2")));

        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/batches?enclosingTransaction=true"))
                .withRequestBody(matchingJsonPath("$[0].headers[?(@.name == 'Idempotency-Key')].value", equalTo("fee-1:1")))
                .withRequestBody(matchingJsonPath("$[1].reference", equalTo("1")))
                .withRequestBody(matchingJsonPath("$[0].body", equalTo(
                        "{\"chargeId\":2,\"amount\":50,\"dueDate\":\"22 November 2026\"}"))));
        assertThat(responses).hasSize(2).allMatch(BatchResponse::ok);
        assertThat(responses.get(0).fromCache()).isTrue();
        assertThat(responses.get(1).fromCache()).isFalse();
        assertThat(responses.get(1).body().path("transactionId").asString()).isEqualTo("9");
    }

    private static Map<String, Object> chargeBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chargeId", 2);
        body.put("amount", 50);
        body.put("dueDate", FineractClient.date(LocalDate.of(2026, 11, 22)));
        return body;
    }

    /** Maker-checker: 200, but nothing was done. Seen on Micropay's Fineract. */
    @Test
    void aRequestHeldForASecondApproverIsNotASuccess() {
        fineract.stubFor(post(urlEqualTo("/api/v1/clients")).willReturn(okJson(
                "{\"commandId\":13,\"rollbackTransaction\":true}")));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.post("/clients", Map.of()))
                .isInstanceOfSatisfying(FineractException.class, e -> {
                    assertThat(e.held()).isTrue();
                    assertThat(e.retryable()).isFalse();
                })
                .hasMessageContaining("second approver").hasMessageContaining("Approve it in Fineract, then retry");
    }

    @Test
    void saysWhenTheAddressIsNotFineract() {
        String page = "<!doctype html><html><body>Welcome</body></html>";
        // Another website, whatever its status; Fineract itself on a wrong path (as 1.16.1 answers); a redirect.
        notFineract(200, page, "isn't Fineract. Check the domain and the path");
        notFineract(404, page, "isn't Fineract. Check the domain and the path");
        notFineract(403, page, "isn't Fineract. Check the domain and the path");
        notFineract(404, "{\"status\":404,\"error\":\"Not Found\",\"path\":\"/x\"}", "isn't Fineract");
        notFineract(301, "", "isn't Fineract");
        // A proxy in front of a Fineract that is down: the address may well be right.
        notFineract(502, page, "Fineract may be down");
    }

    private void notFineract(int status, String body, String says) {
        assertThatThrownBy(() -> answer(status, body)).isInstanceOfSatisfying(FineractException.class, e -> {
            assertThat(e.notFineract()).isTrue();
            assertThat(e.retryable()).isTrue();
            assertThat(e.status()).isEqualTo(status);
            assertThat(e.getMessage()).startsWith(fineract.baseUrl()).contains(says);
        });
    }

    @Test
    void keepsFineractsOwnErrorsAndNamesAnUnknownTenant() {
        assertThatThrownBy(() -> answer(404, "{\"developerMessage\":\"x\",\"errors\":[{\"developerMessage\":"
                + "\"Office with identifier 9 does not exist\"}]}"))
                .isInstanceOfSatisfying(FineractException.class, e -> assertThat(e.notFineract()).isFalse())
                .hasMessageContaining("Office with identifier 9 does not exist");
        // As 1.16.1 answers an unknown tenant.
        assertThatThrownBy(() -> answer(400, "{\"status\":400,\"error\":\"Bad Request\",\"path\":\"/x\"}"))
                .isInstanceOfSatisfying(FineractException.class, e -> assertThat(e.retryable()).isFalse())
                .hasMessageContaining("no tenant \"default\"");
    }

    private void answer(int status, String body) {
        fineract.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo("/api/v1/offices"))
                .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(status)
                        .withBody(body)));
        client.get("/offices");
    }

    @Test
    void networkErrorsAreRetryable() {
        fineract.stop();
        try {
            assertThatThrownBy(() -> client.get("/offices"))
                    .isInstanceOfSatisfying(FineractException.class, e -> assertThat(e.retryable()).isTrue());
        } finally {
            fineract.start();
        }
    }
}
