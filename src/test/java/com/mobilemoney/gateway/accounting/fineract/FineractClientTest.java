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
