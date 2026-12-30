package com.mobilemoney.gateway.provider.mtn;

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

/** Contract test of the MTN adapter against a WireMock stand-in for the MoMo API. */
class MtnMomoProviderTest {

    static WireMockServer mtn;

    static final ProviderCredentials.Mtn CREDS = new ProviderCredentials.Mtn("sub-key", "api-user", "api-key");
    // base64("api-user:api-key")
    static final String BASIC = "Basic YXBpLXVzZXI6YXBpLWtleQ==";

    MtnMomoProvider provider;

    @BeforeAll
    static void start() {
        mtn = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        mtn.start();
    }

    @AfterAll
    static void stop() {
        mtn.stop();
    }

    @BeforeEach
    void setUp() {
        mtn.resetAll();
        var config = new GatewayProperties.Mtn(true, mtn.baseUrl() + "/", "sandbox", "EUR", null, null, null, false,
                Duration.ofSeconds(1), Duration.ofSeconds(1));
        provider = new MtnMomoProvider(config, RestClient.builder(), JsonMapper.builder().build(), Clock.systemUTC());
        stubToken("token-1", 3600);
    }

    @Test
    void requestToPaySendsContractHeadersAndBody() {
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(202)));
        ProviderRequest req = request("Order 1001");

        ProviderResult r = provider.requestToPay(req, CREDS);

        assertThat(r.outcome()).isEqualTo(ProviderOutcome.PENDING);
        mtn.verify(postRequestedFor(urlEqualTo("/collection/token/"))
                .withHeader("Authorization", equalTo(BASIC))
                .withHeader("Ocp-Apim-Subscription-Key", equalTo("sub-key")));
        mtn.verify(postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay"))
                .withHeader("Authorization", equalTo("Bearer token-1"))
                .withHeader("Ocp-Apim-Subscription-Key", equalTo("sub-key"))
                .withHeader("X-Reference-Id", equalTo(req.providerRef()))
                .withHeader("X-Target-Environment", equalTo("sandbox"))
                .withHeader("X-Callback-Url", equalTo("https://gw.example.com/callbacks/mtn"))
                .withRequestBody(equalToJson("""
                        {"amount":"5000","currency":"EUR","externalId":"%s",
                         "payer":{"partyIdType":"MSISDN","partyId":"256772123456"},
                         "payerMessage":"Order 1001","payeeNote":"Order 1001"}
                        """.formatted(req.paymentId()))));
    }

    @Test
    void messagesCarryNoPunctuation() {
        // MTN's firewall refuses the request otherwise.
        assertThat(MtnMomoProvider.messageText("Order #12 - Tea & milk (2)", "Payment")).isEqualTo("Order 12 Tea milk 2");
        assertThat(MtnMomoProvider.messageText("Café <b>'x'</b>\n", "Payment")).isEqualTo("Cafe b x b");
        assertThat(MtnMomoProvider.messageText(" #-& ", "Payment")).isEqualTo("Payment");
        assertThat(MtnMomoProvider.messageText(null, "Payment")).isEqualTo("Payment");
        assertThat(MtnMomoProvider.messageText("a".repeat(200), "Payment")).hasSize(160);

        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(202)));
        provider.requestToPay(request("Order #12 (2)"), CREDS);
        mtn.verify(postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay")).withRequestBody(equalToJson(
                "{\"payerMessage\":\"Order 12 2\",\"payeeNote\":\"Order 12 2\"}", true, true)));
    }

    @Test
    void tokenIsCachedAcrossCalls() {
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(202)));
        provider.requestToPay(request(null), CREDS);
        provider.requestToPay(request(null), CREDS);
        mtn.verify(1, postRequestedFor(urlEqualTo("/collection/token/")));

        // Different credentials get their own token.
        provider.requestToPay(request(null), new ProviderCredentials.Mtn("sub-key", "other-user", "other-key"));
        mtn.verify(2, postRequestedFor(urlEqualTo("/collection/token/")));
    }

    @Test
    void expiredTokenIsRefreshedAndCallRetriedOnce() {
        mtn.stubFor(post("/collection/v1_0/requesttopay").inScenario("token")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(401)).willSetStateTo("refreshed"));
        mtn.stubFor(post("/collection/v1_0/requesttopay").inScenario("token")
                .whenScenarioStateIs("refreshed")
                .willReturn(aResponse().withStatus(202)));

        assertThat(provider.requestToPay(request(null), CREDS).outcome()).isEqualTo(ProviderOutcome.PENDING);
        mtn.verify(2, postRequestedFor(urlEqualTo("/collection/token/")));
        mtn.verify(2, postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay")));
    }

    @Test
    void badRequestIsRejected() {
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"code\":\"INVALID_CURRENCY\",\"message\":\"Currency not supported.\"}")));

        assertThatThrownBy(() -> provider.requestToPay(request(null), CREDS))
                .isInstanceOfSatisfying(ProviderException.class, e -> {
                    assertThat(e.kind()).isEqualTo(ProviderException.Kind.REJECTED);
                    assertThat(e.rawStatus()).isEqualTo("INVALID_CURRENCY");
                    assertThat(e.getMessage()).isEqualTo("Currency not supported by the provider");
                });
    }

    @Test
    void serverErrorAndTimeoutAreUncertain() {
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(500)
                .withBody("{\"code\":\"INTERNAL_PROCESSING_ERROR\"}")));
        assertThatThrownBy(() -> provider.requestToPay(request(null), CREDS))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.kind()).isEqualTo(ProviderException.Kind.UNAVAILABLE));

        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(202)
                .withFixedDelay(2_000)));
        assertThatThrownBy(() -> provider.requestToPay(request(null), CREDS))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.kind()).isEqualTo(ProviderException.Kind.UNAVAILABLE));
    }

    @Test
    void duplicateReferenceIsTreatedAsPending() {
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(409)
                .withBody("{\"code\":\"RESOURCE_ALREADY_EXIST\"}")));
        assertThat(provider.requestToPay(request(null), CREDS).outcome()).isEqualTo(ProviderOutcome.PENDING);
    }

    @Test
    void badCredentialsFailWithoutSendingThePayment() {
        mtn.stubFor(post("/collection/token/").willReturn(aResponse().withStatus(401)
                .withBody("{\"error\":\"login_failed\"}")));

        assertThatThrownBy(() -> provider.requestToPay(request(null), CREDS))
                .isInstanceOfSatisfying(ProviderException.class, e -> {
                    assertThat(e.kind()).isEqualTo(ProviderException.Kind.REJECTED);
                    assertThat(e.rawStatus()).isEqualTo("MTN_AUTH_FAILED");
                });
        mtn.verify(0, postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay")));
    }

    @Test
    void statusSuccessful() {
        stubStatus("ref-ok", """
                {"amount":"5000","currency":"EUR","financialTransactionId":"1234567890","externalId":"x",
                 "payer":{"partyIdType":"MSISDN","partyId":"256772123456"},"status":"SUCCESSFUL"}
                """);
        ProviderResult r = provider.checkStatus("ref-ok", CREDS);
        assertThat(r.outcome()).isEqualTo(ProviderOutcome.SUCCESSFUL);
        assertThat(r.providerTransactionId()).isEqualTo("1234567890");
        mtn.verify(getRequestedFor(urlEqualTo("/collection/v1_0/requesttopay/ref-ok"))
                .withHeader("Authorization", equalTo("Bearer token-1"))
                .withHeader("X-Target-Environment", equalTo("sandbox")));
    }

    @Test
    void statusFailedWithReasonAsObjectOrString() {
        stubStatus("ref-obj", """
                {"status":"FAILED","reason":{"code":"NOT_ENOUGH_FUNDS","message":"The payer does not have enough funds."}}
                """);
        ProviderResult r = provider.checkStatus("ref-obj", CREDS);
        assertThat(r.outcome()).isEqualTo(ProviderOutcome.FAILED);
        assertThat(r.rawStatus()).isEqualTo("FAILED/NOT_ENOUGH_FUNDS");
        assertThat(r.reason()).isEqualTo("Insufficient balance");

        stubStatus("ref-str", "{\"status\":\"FAILED\",\"reason\":\"APPROVAL_REJECTED\"}");
        assertThat(provider.checkStatus("ref-str", CREDS).reason()).isEqualTo("Customer declined the payment");

        stubStatus("ref-unknown", "{\"status\":\"FAILED\",\"reason\":{\"code\":\"SOMETHING_NEW\",\"message\":\"New thing\"}}");
        assertThat(provider.checkStatus("ref-unknown", CREDS).reason()).isEqualTo("New thing");
    }

    @Test
    void statusPendingNotFoundAndUnknown() {
        stubStatus("ref-pending", "{\"status\":\"PENDING\"}");
        assertThat(provider.checkStatus("ref-pending", CREDS).outcome()).isEqualTo(ProviderOutcome.PENDING);

        mtn.stubFor(get("/collection/v1_0/requesttopay/ref-missing").willReturn(aResponse().withStatus(404)
                .withBody("{\"code\":\"RESOURCE_NOT_FOUND\"}")));
        assertThat(provider.checkStatus("ref-missing", CREDS).outcome()).isEqualTo(ProviderOutcome.NOT_FOUND);

        stubStatus("ref-weird", "{\"status\":\"PROCESSING_SOMEHOW\"}");
        assertThat(provider.checkStatus("ref-weird", CREDS).outcome()).isEqualTo(ProviderOutcome.AMBIGUOUS);

        mtn.stubFor(get("/collection/v1_0/requesttopay/ref-down").willReturn(aResponse().withStatus(503)));
        assertThatThrownBy(() -> provider.checkStatus("ref-down", CREDS))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.kind()).isEqualTo(ProviderException.Kind.UNAVAILABLE));
    }

    // --- helpers ---

    private static void stubToken(String token, long expiresIn) {
        mtn.stubFor(post("/collection/token/").willReturn(okJson("""
                {"access_token":"%s","token_type":"access_token","expires_in":%d}
                """.formatted(token, expiresIn))));
    }

    private static void stubStatus(String ref, String body) {
        mtn.stubFor(get("/collection/v1_0/requesttopay/" + ref).willReturn(okJson(body)));
    }

    private static ProviderRequest request(String description) {
        UUID paymentId = UUID.randomUUID();
        return new ProviderRequest(paymentId, UUID.randomUUID().toString(), ProviderCode.MTN, 5000, "UGX",
                Msisdn.parse("0772123456"), description, "https://gw.example.com/callbacks/mtn");
    }
}
