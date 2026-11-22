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
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.accounting.AccountingEntries;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.payment.PaymentRepository;

/** End to end with LIVE keys routed to the real MTN adapter, against a WireMock MoMo API. */
class MtnPaymentFlowIntegrationTest extends IntegrationTest {

    @Autowired
    org.springframework.jdbc.core.simple.JdbcClient jdbc;

    @Autowired
    AccountingEntries entries;

    @Autowired
    PaymentRepository payments;

    static final WireMockServer mtn = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        mtn.start();
    }

    @DynamicPropertySource
    static void mtnProperties(DynamicPropertyRegistry r) {
        r.add("gateway.public-base-url", () -> "https://gw.example.com");
        r.add("gateway.providers.mtn.enabled", () -> "true");
        r.add("gateway.providers.mtn.base-url", mtn::baseUrl);
        r.add("gateway.providers.mtn.subscription-key", () -> "platform-sub");
        r.add("gateway.providers.mtn.api-user", () -> "platform-user");
        r.add("gateway.providers.mtn.api-key", () -> "platform-key");
        r.add("gateway.providers.mtn.read-timeout", () -> "2s");
    }

    @AfterAll
    static void stop() {
        mtn.stop();
    }

    @BeforeEach
    void stubs() {
        mtn.resetAll();
        mtn.stubFor(post("/collection/token/").willReturn(okJson(
                "{\"access_token\":\"tok\",\"token_type\":\"access_token\",\"expires_in\":3600}")));
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(202)));
    }

    @Test
    void callbackTriggersStatusCheckAndCompletesPayment() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        JsonNode created = parse(createPayment(m, "0772123456").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.provider").value("MTN"))
                .andReturn().getResponse().getContentAsString());
        String paymentId = created.at("/id").asString();

        LoggedRequest rtp = mtn.findAll(postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay"))).getFirst();
        assertThat(rtp.getHeader("X-Callback-Url")).isEqualTo("https://gw.example.com/callbacks/mtn");
        assertThat(rtp.getHeader("Ocp-Apim-Subscription-Key")).isEqualTo("platform-sub");
        String ref = rtp.getHeader("X-Reference-Id");
        assertThat(parse(rtp.getBodyAsString()).at("/externalId").asString()).isEqualTo(paymentId);

        // The customer approves; MTN calls back. The callback body itself is not trusted:
        // a forged "FAILED" here must not matter, because the gateway re-reads the status.
        mtn.stubFor(get("/collection/v1_0/requesttopay/" + ref).willReturn(okJson(
                "{\"status\":\"SUCCESSFUL\",\"financialTransactionId\":\"987654321\",\"externalId\":\"" + paymentId
                        + "\"}")));
        callback("{\"externalId\":\"" + paymentId + "\",\"status\":\"FAILED\"}").andExpect(status().isOk());

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            JsonNode p = getPayment(m, paymentId);
            assertThat(p.at("/status").asString()).isEqualTo("SUCCESSFUL");
            assertThat(p.at("/providerTransactionId").asString()).isEqualTo("987654321");
        });

        // A successful LIVE aggregator payment is owed to the merchant, less our 3% fee, exactly once. Its day is not
        // booked in Fineract yet, so it is pending.
        callback("{\"externalId\":\"" + paymentId + "\"}").andExpect(status().isOk());
        JsonNode balance = parse(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/balance").header("Authorization", m.bearer()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(balance.at("/balances/0/currency").asString()).isEqualTo("UGX");
        assertThat(balance.at("/balances/0/balance").asLong()).isEqualTo(4850);
        assertThat(balance.at("/balances/0/pending").asLong()).isEqualTo(4850);
        assertThat(balance.at("/balances/0/booked").asLong()).isZero();
        assertThat(balance.at("/balances/0/credits").asLong()).isEqualTo(5000);
        assertThat(balance.at("/balances/0/debits").asLong()).isEqualTo(150);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/admin/merchants/{id}/ledger", m.id()).with(admin()))
                .andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.entries[0].paymentId").value(paymentId))
                .andExpect(jsonPath("$.entries[0].entryType").value("CREDIT"));

        // Its fee (3% default) is fixed on the payment and an entry is recorded for its day's booking in Fineract.
        assertThat(payments.findById(UUID.fromString(paymentId)).orElseThrow().getFeeAmount()).isEqualTo(150);
        var posting = entries.forPayment(UUID.fromString(paymentId)).orElseThrow();
        assertThat(posting.kind()).isEqualTo(AccountingEntries.Kind.AGGREGATOR_PAYMENT);
        assertThat(posting.product()).isEqualTo(SavingsProduct.MERCHANT_SETTLEMENT);
        assertThat(posting.amount()).isEqualTo(5000);
        assertThat(posting.fee()).isEqualTo(150);
        assertThat(posting.vat()).isZero();
        assertThat(posting.providerRef()).isEqualTo(ref);
        assertThat(posting.bookingId()).isNull(); // booked once its day is over

        // Reconciliation flags a payment that should be booked but has no entry.
        jdbc.sql("delete from accounting_entries where payment_id = :p").param("p", UUID.fromString(paymentId)).update();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/admin/reconciliation/report").with(admin()))
                .andExpect(jsonPath("$.missingAccountingEntries[*].paymentId").value(org.hamcrest.Matchers.hasItem(paymentId)));
    }

    @Test
    void aSuccessfulDirectPaymentQueuesItsPlatformFee() throws Exception {
        TestMerchant m = newMerchant("DIRECT", "LIVE");
        mvc.perform(put("/api/admin/merchants/{id}/credentials/MTN", m.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"values\":{\"subscriptionKey\":\"merchant-sub\",\"apiUser\":\"merchant-user\","
                                + "\"apiKey\":\"merchant-key\"}}"))
                .andExpect(status().is2xxSuccessful());
        String paymentId = parse(createPayment(m, "0772123451").andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        String ref = mtn.findAll(postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay"))).getLast()
                .getHeader("X-Reference-Id");
        mtn.stubFor(get("/collection/v1_0/requesttopay/" + ref).willReturn(okJson(
                "{\"status\":\"SUCCESSFUL\",\"financialTransactionId\":\"55\",\"externalId\":\"" + paymentId + "\"}")));
        callback("{\"externalId\":\"" + paymentId + "\"}").andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(getPayment(m, paymentId).at("/status").asString()).isEqualTo("SUCCESSFUL"));

        // 0.5% of 5,000 is 25, raised to the UGX 100 minimum. The money went to the merchant, so only the fee
        // is booked, on its billing account.
        var posting = entries.forPayment(UUID.fromString(paymentId)).orElseThrow();
        assertThat(posting.kind()).isEqualTo(AccountingEntries.Kind.DIRECT_PAYMENT_FEE);
        assertThat(posting.product()).isEqualTo(SavingsProduct.MERCHANT_BILLING);
        assertThat(posting.amount()).isZero();
        assertThat(posting.fee()).isEqualTo(100);
    }

    @Test
    void forgedCallbackCannotFailAPendingPayment() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        String paymentId = parse(createPayment(m, "0772123457").andReturn().getResponse().getContentAsString())
                .at("/id").asString();
        String ref = mtn.findAll(postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay"))).getFirst()
                .getHeader("X-Reference-Id");
        mtn.stubFor(get("/collection/v1_0/requesttopay/" + ref).willReturn(okJson("{\"status\":\"PENDING\"}")));

        callback("{\"externalId\":\"" + paymentId + "\",\"status\":\"FAILED\",\"reason\":\"APPROVAL_REJECTED\"}")
                .andExpect(status().isOk());

        await().atMost(Duration.ofSeconds(5)).until(() ->
                !mtn.findAll(getRequestedFor(
                        urlEqualTo("/collection/v1_0/requesttopay/" + ref))).isEmpty());
        Thread.sleep(200);
        assertThat(getPayment(m, paymentId).at("/status").asString()).isEqualTo("PENDING");
    }

    @Test
    void malformedAndUnknownCallbacksAreIgnored() throws Exception {
        callback("not json").andExpect(status().isBadRequest());
        callback("{\"externalId\":\"" + UUID.randomUUID() + "\"}").andExpect(status().isOk());
        callback("{\"externalId\":\"nope\"}").andExpect(status().isOk());
    }

    @Test
    void rejectionAtInitiationFailsPayment() throws Exception {
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"code\":\"PAYER_NOT_FOUND\",\"message\":\"Payer not found\"}")));
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        createPayment(m, "0772123458").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("Mobile money account not found for this number"));
    }

    @Test
    void directMerchantUsesItsOwnCredentials() throws Exception {
        TestMerchant m = newMerchant("DIRECT", "LIVE");
        createPayment(m, "0772123459").andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("PROVIDER_NOT_CONFIGURED"));

        mvc.perform(put("/api/admin/merchants/{id}/credentials/MTN", m.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"values\":{\"subscriptionKey\":\"merchant-sub\",\"apiUser\":\"merchant-user\","
                                + "\"apiKey\":\"merchant-key\"}}"))
                .andExpect(status().is2xxSuccessful());
        createPayment(m, "0772123450").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"));

        // base64("merchant-user:merchant-key")
        mtn.verify(postRequestedFor(urlEqualTo("/collection/token/"))
                .withHeader("Authorization", equalTo("Basic bWVyY2hhbnQtdXNlcjptZXJjaGFudC1rZXk="))
                .withHeader("Ocp-Apim-Subscription-Key", equalTo("merchant-sub")));
        mtn.verify(postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay"))
                .withHeader("Ocp-Apim-Subscription-Key", equalTo("merchant-sub")));
    }

    @Test
    void sandboxUserProvisioning() throws Exception {
        mtn.stubFor(post("/v1_0/apiuser").willReturn(aResponse().withStatus(201)));
        mtn.stubFor(post(urlMatching("/v1_0/apiuser/.+/apikey"))
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                        .withBody("{\"apiKey\":\"generated-key\"}")));

        String res = mvc.perform(postJson(
                        "/api/admin/dev/mtn/sandbox-user", "{\"subscriptionKey\":\"my-sub\"}").with(admin()))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode user = parse(res);
        assertThat(user.at("/apiKey").asString()).isEqualTo("generated-key");
        assertThat(user.at("/providerCallbackHost").asString()).isEqualTo("gw.example.com");
        mtn.verify(postRequestedFor(urlEqualTo("/v1_0/apiuser"))
                .withHeader("X-Reference-Id", equalTo(user.at("/apiUser").asString()))
                .withHeader("Ocp-Apim-Subscription-Key", equalTo("my-sub"))
                .withRequestBody(equalToJson("{\"providerCallbackHost\":\"gw.example.com\"}")));
    }

    // --- helpers ---

    static MockHttpServletRequestBuilder postJson(String url, String body) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private ResultActions createPayment(TestMerchant m, String msisdn) throws Exception {
        return mvc.perform(postJson("/api/v1/payments", """
                {"amount": 5000, "msisdn": "%s", "merchantReference": "%s"}
                """.formatted(msisdn, UUID.randomUUID()))
                .header("Authorization", m.bearer())
                .header("Idempotency-Key", UUID.randomUUID().toString()));
    }

    private ResultActions callback(String body) throws Exception {
        return mvc.perform(postJson("/callbacks/mtn", body));
    }

    private JsonNode getPayment(TestMerchant m, String id) throws Exception {
        return parse(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/payments/{id}", id).header("Authorization", m.bearer()))
                .andReturn().getResponse().getContentAsString());
    }
}
