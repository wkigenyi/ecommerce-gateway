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
        assertThat(UUID.fromString(ref).version()).isEqualTo(4); // MTN takes no other version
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

    // --- prompts from checkout links, per phone number ---

    @Test
    void oneNumberIsNotAskedAgainAndAgainWhicheverShopsLinkItIs() throws Exception {
        String number = "0772610001";
        rejectAtOnce();
        for (int i = 0; i < 5; i++) {
            payLink(newLink(newMerchant("AGGREGATOR", "LIVE")), number).andExpect(status().isOk());
        }
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        String link = newLink(m);
        mtn.resetRequests();
        payLink(link, "+256 772 610001").andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("CHECKOUT_NUMBER_LIMITED"))
                .andExpect(jsonPath("$.fields.msisdn").value(
                        "This number was asked to pay too many times. Try again in 60 minutes, or use another number."));
        mtn.verify(0, postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay")));

        // It used no attempt and left no payment, and the link still works for another number.
        assertThat(jdbc.sql("select count(*) from payments where merchant_id = :m").param("m", UUID.fromString(m.id()))
                .query(Integer.class).single()).isZero();
        payLink(link, "0772610002").andExpect(status().isOk()).andExpect(jsonPath("$.attemptsRemaining").value(4));
        // What a merchant asks for with its own key is its own business.
        createPayment(m, number).andExpect(status().isAccepted());

        // An hour after the first of them there is room for one more.
        jdbc.sql("""
                update payments set created_at = created_at - interval '1 hour' where id = (select id from payments
                where msisdn = '256772610001' and checkout_session_id is not null order by created_at limit 1)
                """).update();
        payLink(newLink(m), number).andExpect(status().isOk());
        payLink(newLink(m), number).andExpect(status().isTooManyRequests());
    }

    @Test
    void approvedPromptsAndSimulatedOnesDontCount() throws Exception {
        rejectAtOnce();
        TestMerchant live = newMerchant("AGGREGATOR", "LIVE");
        for (int i = 0; i < 5; i++) {
            payLink(newLink(live), "0772610003").andExpect(status().isOk());
        }
        jdbc.sql("update payments set status = 'SUCCESSFUL' where msisdn = '256772610003'").update();
        payLink(newLink(live), "0772610003").andExpect(status().isOk());

        TestMerchant test = newMerchant("AGGREGATOR", "TEST");
        for (int i = 0; i < 7; i++) {
            payLink(newLink(test), "0772610013").andExpect(status().isOk());
        }
        payLink(newLink(live), "0772610013").andExpect(status().isOk());
    }

    @Test
    void linksOpenedAtTheSameMomentAreCountedToo() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "LIVE");
        java.util.List<String> links = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            links.add(newLink(m));
        }
        var go = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(10)) {
            var answers = links.stream().map(link -> pool.submit(() -> {
                go.await();
                return payLink(link, "0772610004").andReturn().getResponse().getStatus();
            })).toList();
            go.countDown();
            java.util.List<Integer> statuses = new java.util.ArrayList<>();
            for (var answer : answers) {
                statuses.add(answer.get());
            }
            assertThat(statuses).filteredOn(s -> s == 200).hasSize(5);
            assertThat(statuses).filteredOn(s -> s == 429).hasSize(5);
        }
        mtn.verify(5, postRequestedFor(urlEqualTo("/collection/v1_0/requesttopay")));
    }

    // --- helpers ---

    /** The network refuses at once, so nothing is left waiting. */
    private void rejectAtOnce() {
        mtn.stubFor(post("/collection/v1_0/requesttopay").willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json").withBody("{\"code\":\"PAYER_NOT_FOUND\"}")));
    }

    /** The token of a new checkout link. */
    private String newLink(TestMerchant m) throws Exception {
        String url = parse(mvc.perform(postJson("/api/v1/checkout-sessions",
                        "{\"amount\": 5000, \"merchantReference\": \"" + UUID.randomUUID() + "\"}")
                        .header("Authorization", m.bearer()).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/url").asString();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    /** Each time from another address, as the limit per address is not what is looked at. */
    private ResultActions payLink(String token, String msisdn) throws Exception {
        var random = java.util.concurrent.ThreadLocalRandom.current();
        String address = "10." + random.nextInt(1, 255) + "." + random.nextInt(1, 255) + "." + random.nextInt(1, 255);
        return mvc.perform(postJson("/api/public/checkout/" + token + "/pay", "{\"msisdn\":\"" + msisdn + "\"}")
                .with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                }));
    }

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
