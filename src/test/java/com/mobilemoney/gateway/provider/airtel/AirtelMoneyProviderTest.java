package com.mobilemoney.gateway.provider.airtel;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderOutcome;
import com.mobilemoney.gateway.provider.ProviderRequest;
import com.mobilemoney.gateway.provider.ProviderResult;

/** Contract test of the Airtel adapter against a WireMock stand-in for the Airtel Money API. */
class AirtelMoneyProviderTest {

    static WireMockServer airtel;

    static final ProviderCredentials.Airtel CREDS = new ProviderCredentials.Airtel("client-1", "secret-1", null);
    static final String PAYMENTS = "/merchant/v1/payments/";

    AirtelMoneyProvider provider;

    @BeforeAll
    static void start() {
        airtel = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        airtel.start();
    }

    @AfterAll
    static void stop() {
        airtel.stop();
    }

    @BeforeEach
    void setUp() {
        airtel.resetAll();
        var config = new GatewayProperties.Airtel(true, airtel.baseUrl(), "UG", "UGX", null, null, null, false,
                Duration.ofSeconds(1), Duration.ofSeconds(1));
        provider = new AirtelMoneyProvider(config, RestClient.builder(), JsonMapper.builder().build(),
                Clock.systemUTC());
        // expires_in as a string, as Airtel sends it.
        airtel.stubFor(post("/auth/oauth2/token").willReturn(okJson(
                "{\"access_token\":\"tok-1\",\"expires_in\":\"180\",\"token_type\":\"bearer\"}")));
    }

    @Test
    void transactionIdRoundTrips() {
        String ref = UUID.randomUUID().toString();
        String id = AirtelMoneyProvider.transactionId(ref);
        assertThat(id).hasSize(32).doesNotContain("-");
        assertThat(AirtelMoneyProvider.providerRef(id)).isEqualTo(ref);
        assertThat(AirtelMoneyProvider.providerRef("not-ours")).isNull();
    }

    @Test
    void paymentRequestFollowsContract() {
        stubPayment(200, accepted());
        ProviderRequest req = request("Order 2001");

        ProviderResult r = provider.requestToPay(req, CREDS);

        assertThat(r.outcome()).isEqualTo(ProviderOutcome.PENDING);
        assertThat(r.rawStatus()).isEqualTo("DP00800001006");
        airtel.verify(postRequestedFor(urlEqualTo("/auth/oauth2/token")).withRequestBody(equalToJson(
                "{\"client_id\":\"client-1\",\"client_secret\":\"secret-1\",\"grant_type\":\"client_credentials\"}")));
        airtel.verify(postRequestedFor(urlEqualTo(PAYMENTS))
                .withHeader("Authorization", equalTo("Bearer tok-1"))
                .withHeader("X-Country", equalTo("UG"))
                .withHeader("X-Currency", equalTo("UGX"))
                .withRequestBody(equalToJson("""
                        {"reference":"Order 2001",
                         "subscriber":{"country":"UG","currency":"UGX","msisdn":"752123456"},
                         "transaction":{"amount":5000,"country":"UG","currency":"UGX","id":"%s"}}
                        """.formatted(AirtelMoneyProvider.transactionId(req.providerRef())))));
    }

    @Test
    void tokenCachedAndRefreshedOn401() {
        airtel.stubFor(post(PAYMENTS).inScenario("t").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(okJson(accepted())).willSetStateTo("expired"));
        airtel.stubFor(post(PAYMENTS).inScenario("t").whenScenarioStateIs("expired")
                .willReturn(aResponse().withStatus(401)).willSetStateTo("ok"));
        airtel.stubFor(post(PAYMENTS).inScenario("t").whenScenarioStateIs("ok")
                .willReturn(okJson(accepted())));

        provider.requestToPay(request(null), CREDS);
        provider.requestToPay(request(null), CREDS);

        airtel.verify(2, postRequestedFor(urlEqualTo("/auth/oauth2/token")));
        airtel.verify(3, postRequestedFor(urlEqualTo(PAYMENTS)));
    }

    @Test
    void businessErrorInA200IsRejected() {
        stubPayment(200, failure("DP00800001007", "ESB000001"));
        assertThatThrownBy(() -> provider.requestToPay(request(null), CREDS))
                .isInstanceOfSatisfying(ProviderException.class, e -> {
                    assertThat(e.kind()).isEqualTo(ProviderException.Kind.REJECTED);
                    assertThat(e.rawStatus()).isEqualTo("DP00800001007");
                    assertThat(e.getMessage()).isEqualTo("Insufficient balance");
                });
    }

    @Test
    void ambiguousOrServerErrorIsUncertain() {
        stubPayment(200, failure("DP00800001000", "ESB000001"));
        assertUncertain();
        stubPayment(500, "{}");
        assertUncertain();
        airtel.stubFor(post(PAYMENTS).willReturn(okJson(accepted()).withFixedDelay(2_000)));
        assertUncertain();
    }

    @Test
    void badCredentialsFailWithoutSendingThePayment() {
        airtel.stubFor(post("/auth/oauth2/token").willReturn(aResponse().withStatus(401)
                .withBody("{\"error\":\"invalid_client\"}")));
        assertThatThrownBy(() -> provider.requestToPay(request(null), CREDS))
                .isInstanceOfSatisfying(ProviderException.class, e -> {
                    assertThat(e.kind()).isEqualTo(ProviderException.Kind.REJECTED);
                    assertThat(e.rawStatus()).isEqualTo("AIRTEL_AUTH_FAILED");
                });
        airtel.verify(0, postRequestedFor(urlEqualTo(PAYMENTS)));
    }

    @Test
    void statusMapping() {
        stubStatus("ts", "TS", "DP00800001001", "MP210603.1234.L06941", "success");
        ProviderResult ok = provider.checkStatus(ref("ts"), CREDS);
        assertThat(ok.outcome()).isEqualTo(ProviderOutcome.SUCCESSFUL);
        assertThat(ok.providerTransactionId()).isEqualTo("MP210603.1234.L06941");
        airtel.verify(getRequestedFor(urlEqualTo("/standard/v1/payments/" + id("ts")))
                .withHeader("X-Country", equalTo("UG")).withHeader("X-Currency", equalTo("UGX")));

        stubStatus("tf", "TF", "DP00800001008", null, "Transaction refused");
        ProviderResult failed = provider.checkStatus(ref("tf"), CREDS);
        assertThat(failed.outcome()).isEqualTo(ProviderOutcome.FAILED);
        assertThat(failed.reason()).isEqualTo("Customer declined the payment");
        assertThat(failed.rawStatus()).isEqualTo("TF/DP00800001008");

        stubStatus("tip", "TIP", "DP00800001006", null, "In progress");
        assertThat(provider.checkStatus(ref("tip"), CREDS).outcome()).isEqualTo(ProviderOutcome.PENDING);

        stubStatus("ta", "TA", "DP00800001000", null, "Ambiguous");
        assertThat(provider.checkStatus(ref("ta"), CREDS).outcome()).isEqualTo(ProviderOutcome.AMBIGUOUS);
    }

    @Test
    void statusNotFoundAndErrors() {
        airtel.stubFor(get("/standard/v1/payments/" + id("nf")).willReturn(okJson(
                failure("DP00800001025", "ESB000008"))));
        assertThat(provider.checkStatus(ref("nf"), CREDS).outcome()).isEqualTo(ProviderOutcome.NOT_FOUND);

        airtel.stubFor(get("/standard/v1/payments/" + id("down")).willReturn(aResponse().withStatus(502)));
        assertThatThrownBy(() -> provider.checkStatus(ref("down"), CREDS))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.kind()).isEqualTo(ProviderException.Kind.UNAVAILABLE));
    }

    // --- helpers ---

    private void assertUncertain() {
        assertThatThrownBy(() -> provider.requestToPay(request(null), CREDS))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.kind()).isEqualTo(ProviderException.Kind.UNAVAILABLE));
    }

    private static void stubPayment(int status, String body) {
        airtel.stubFor(post(PAYMENTS).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private static void stubStatus(String name, String txnStatus, String responseCode, String airtelId,
                                   String message) {
        airtel.stubFor(get("/standard/v1/payments/" + id(name)).willReturn(okJson("""
                {"data":{"transaction":{"airtel_money_id":%s,"id":"%s","message":"%s","status":"%s"}},
                 "status":{"code":"200","message":"SUCCESS","result_code":"ESB000010",
                           "response_code":"%s","success":true}}
                """.formatted(airtelId == null ? "null" : "\"" + airtelId + "\"", id(name), message, txnStatus,
                responseCode))));
    }

    private static String accepted() {
        return """
                {"data":{"transaction":{"id":"x","status":"Success."}},
                 "status":{"code":"200","message":"Success.","result_code":"ESB000010",
                           "response_code":"DP00800001006","success":true}}
                """;
    }

    private static String failure(String responseCode, String resultCode) {
        return """
                {"data":{},"status":{"code":"200","message":"Failed","result_code":"%s",
                 "response_code":"%s","success":false}}
                """.formatted(resultCode, responseCode);
    }

    /** Deterministic UUID refs per test name, so stubs can be keyed by the Airtel id. */
    private static String ref(String name) {
        return UUID.nameUUIDFromBytes(name.getBytes()).toString();
    }

    private static String id(String name) {
        return AirtelMoneyProvider.transactionId(ref(name));
    }

    private static ProviderRequest request(String description) {
        return new ProviderRequest(UUID.randomUUID(), UUID.randomUUID().toString(), ProviderCode.AIRTEL, 5000,
                "UGX", Msisdn.parse("0752123456"), description, null);
    }
}
