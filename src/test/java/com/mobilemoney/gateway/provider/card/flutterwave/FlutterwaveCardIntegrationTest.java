package com.mobilemoney.gateway.provider.card.flutterwave;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.accounting.CardDisputes;
import com.mobilemoney.gateway.accounting.CardReconciliation;
import com.mobilemoney.gateway.accounting.CardRefundChecks;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/**
 * A LIVE card payment through Flutterwave's hosted checkout, end to end against a WireMock stand-in for its API:
 * the page, the payer's return, the webhook (authenticated by its secret hash, then re-checked), the books, a refund
 * through Flutterwave, and the nightly import of settlements and chargebacks.
 */
class FlutterwaveCardIntegrationTest extends IntegrationTest {

    static final WireMockServer flutterwave = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final String LIVE_KEY = "FLWSECK-live-key-X";
    static final String LIVE_HASH = "live-webhook-hash";
    static final String PAGE = "https://checkout.flutterwave.com/v3/hosted/pay/flwlnk-01test";

    static {
        flutterwave.start();
    }

    @DynamicPropertySource
    static void flutterwaveProperties(DynamicPropertyRegistry registry) {
        registry.add("gateway.providers.flutterwave.enabled", () -> "true");
        registry.add("gateway.providers.flutterwave.base-url", flutterwave::baseUrl);
        registry.add("gateway.providers.flutterwave.live-secret-key", () -> LIVE_KEY);
        registry.add("gateway.providers.flutterwave.live-webhook-hash", () -> LIVE_HASH);
        registry.add("gateway.providers.flutterwave.customer-email", () -> "payments@example.com");
    }

    @AfterAll
    static void stop() {
        flutterwave.stop();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    FlutterwaveSync sync;

    @Autowired
    UserService users;

    @Autowired
    CardRefundChecks checks;

    @Autowired
    CardDisputes disputes;

    @Autowired
    CardReconciliation reconciliation;

    @Autowired
    PaymentRepository payments;

    @Autowired
    TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        flutterwave.resetAll();
        flutterwave.stubFor(post(urlEqualTo("/v3/payments")).willReturn(okJson(
                "{\"status\":\"success\",\"message\":\"Hosted Link\",\"data\":{\"link\":\"" + PAGE + "\"}}")));
    }

    @Test
    void aLiveCardPaymentIsPaidOnFlutterwavesPageCheckedAndBooked() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "LIVE");
        enableCards(shop);
        JsonNode session = newSession(shop, 20_000);
        assertThat(session.at("/paymentMethods").toString()).contains("CARD");

        // The payer chooses card and is sent to Flutterwave's page.
        String redirect = parse(mvc.perform(MockMvcRequestBuilders.post("/api/public/checkout/{token}/pay",
                                tokenOf(session))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"method\":\"CARD\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).at("/redirectUrl").asString();
        assertThat(redirect).isEqualTo(PAGE);
        String paymentId = jdbc.queryForObject("select id::text from payments where checkout_session_id = ?::uuid",
                String.class, session.at("/id").asString());
        String ref = jdbc.queryForObject("select provider_ref from payments where id = ?::uuid", String.class, paymentId);
        flutterwave.verify(postRequestedFor(urlEqualTo("/v3/payments"))
                .withHeader("Authorization", equalTo("Bearer " + LIVE_KEY))
                .withRequestBody(matchingJsonPath("$.tx_ref", equalTo(ref)))
                .withRequestBody(matchingJsonPath("$.amount", equalTo("20000")))
                .withRequestBody(matchingJsonPath("$.currency", equalTo("UGX")))
                .withRequestBody(matchingJsonPath("$.payment_options", equalTo("card")))
                .withRequestBody(matchingJsonPath("$.customer.email", equalTo("payments@example.com")))
                .withRequestBody(matchingJsonPath("$.configuration.session_duration", equalTo("30")))
                .withRequestBody(matchingJsonPath("$.meta.payment_id", equalTo(paymentId))));

        // Flutterwave says it is paid. Not believed without its secret hash; with it, re-checked, then believed.
        flutterwave.stubFor(get(urlPathEqualTo("/v3/transactions/verify_by_reference"))
                .withQueryParam("tx_ref", equalTo(ref))
                .willReturn(okJson("""
                        {"status":"success","message":"Transaction fetched successfully","data":{"id":4242,
                         "tx_ref":"%s","flw_ref":"FLW-MOCK-1","amount":20000,"currency":"UGX","charged_amount":20000,
                         "app_fee":960,"status":"successful","payment_type":"card",
                         "card":{"first_6digits":"553188","last_4digits":"4321","issuer":"MASTERCARD","country":"UG",
                                 "type":"MASTERCARD","expiry":"09/32"}}}
                        """.formatted(ref))));
        String webhook = """
                {"event":"charge.completed","data":{"id":4242,"tx_ref":"%s","amount":20000,"currency":"UGX",
                 "status":"successful","card":{"first_6digits":"553188","last_4digits":"4321"}}}
                """.formatted(ref);
        mvc.perform(MockMvcRequestBuilders.post("/callbacks/cards/flutterwave").header("verif-hash", "wrong")
                        .contentType(MediaType.APPLICATION_JSON).content(webhook))
                .andExpect(status().isUnauthorized());
        assertThat(statusOf(paymentId)).isEqualTo("PENDING");
        mvc.perform(MockMvcRequestBuilders.post("/callbacks/cards/flutterwave").header("verif-hash", LIVE_HASH)
                        .contentType(MediaType.APPLICATION_JSON).content(webhook))
                .andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(statusOf(paymentId)).isEqualTo("SUCCESSFUL"));

        Map<String, Object> p = jdbc.queryForMap("select environment, account_mode, provider, provider_transaction_id, "
                + "card_brand, card_last4, fee_amount from payments where id = ?::uuid", paymentId);
        assertThat(p).containsEntry("environment", "LIVE").containsEntry("account_mode", "AGGREGATOR")
                .containsEntry("provider", "FLUTTERWAVE").containsEntry("provider_transaction_id", "4242")
                .containsEntry("card_brand", "MASTERCARD").containsEntry("card_last4", "4321")
                .containsEntry("fee_amount", 1100L);
        assertThat(jdbc.queryForObject("select kind from accounting_entries where payment_id = ?::uuid", String.class,
                paymentId)).isEqualTo("CARD_PAYMENT");

        // A refund through Flutterwave, its refund id kept as the reference.
        flutterwave.stubFor(post(urlEqualTo("/v3/transactions/4242/refund")).willReturn(okJson(
                "{\"status\":\"success\",\"message\":\"Transaction refund initiated\",\"data\":{\"id\":8612,"
                        + "\"tx_id\":4242,\"amount_refunded\":5000,\"status\":\"completed\"}}")));
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/payments/{id}/refunds", paymentId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"reason\":\"Returned\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.processorReference").value("8612"))
                .andExpect(jsonPath("$.booked").value(true));
        flutterwave.verify(postRequestedFor(urlEqualTo("/v3/transactions/4242/refund"))
                .withHeader("Authorization", equalTo("Bearer " + LIVE_KEY))
                .withRequestBody(matchingJsonPath("$.amount", equalTo("5000"))));
        // Refused by Flutterwave: nothing recorded.
        flutterwave.stubFor(post(urlEqualTo("/v3/transactions/4242/refund")).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"status\":\"error\",\"message\":\"Insufficient balance\",\"data\":null}")));
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/payments/{id}/refunds", paymentId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"reason\":\"Again\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("PROVIDER_REJECTED"));
        assertThat(jdbc.queryForObject("select count(*) from card_refunds where payment_id = ?::uuid", Integer.class,
                paymentId)).isEqualTo(1);

        // The nightly import: the settlement that paid it, and a chargeback raised on it.
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Kampala"));
        String settlementId = "77" + (System.nanoTime() % 100000);
        flutterwave.stubFor(get(urlPathEqualTo("/v3/settlements")).willReturn(okJson("""
                {"status":"success","message":"Settlements fetched","data":[{"id":%s,"status":"completed",
                 "processed_date":"%sT10:00:00.000Z","currency":"UGX","gross_amount":20000,"net_amount":14090}]}
                """.formatted(settlementId, today))));
        flutterwave.stubFor(get(urlPathEqualTo("/v3/settlements")).withQueryParam("page", equalTo("2"))
                .willReturn(okJson("{\"status\":\"success\",\"data\":[]}")));
        flutterwave.stubFor(get(urlEqualTo("/v3/settlements/" + settlementId)).willReturn(okJson("""
                {"status":"success","data":{"id":%s,"status":"completed","processed_date":"%sT10:00:00.000Z",
                 "currency":"UGX","gross_amount":20000,"app_fee":960,"merchant_fee":0,"chargeback":0,"refund":5000,
                 "stampduty_charge":0,"net_amount":14040,"processor_ref":"STB-IN-1",
                 "transactions":[{"tx_ref":"%s","id":4242,"charged_amount":20000,"app_fee":960,
                                  "settlement_amount":19040}]}}
                """.formatted(settlementId, today, ref))));
        flutterwave.stubFor(get(urlPathEqualTo("/v3/chargebacks")).willReturn(okJson("""
                {"status":"success","message":"Chargebacks fetched","data":[{"id":501,"amount":3000,
                 "status":"initiated","stage":"new","tx_ref":"%s","comment":"Not as described",
                 "due_date":"%sT00:00:00.000Z"}]}
                """.formatted(ref, today.plusDays(7)))));
        flutterwave.stubFor(get(urlPathEqualTo("/v3/chargebacks")).withQueryParam("page", equalTo("2"))
                .willReturn(okJson("{\"status\":\"success\",\"data\":[]}")));

        FlutterwaveSync.Result first = sync.run();
        assertThat(first.settlementsRecorded()).isEqualTo(1);
        assertThat(first.disputesOpened()).isEqualTo(1);
        // Run again: nothing twice.
        FlutterwaveSync.Result again = sync.run();
        assertThat(again.settlementsRecorded()).isZero();
        assertThat(again.disputesOpened()).isZero();
        assertThat(jdbc.queryForMap("select gross, processor_fees, refunds, net from card_settlements "
                + "where processor_settlement_id = ?", settlementId))
                .containsEntry("gross", 20_000L).containsEntry("processor_fees", 960L)
                .containsEntry("refunds", 5_000L).containsEntry("net", 14_040L);
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/payments/{id}/card-adjustments", paymentId).with(admin()))
                .andExpect(jsonPath("$.disputes[0].processorReference").value("FLW-CB-501"))
                .andExpect(jsonPath("$.disputes[0].amount").value(3000))
                .andExpect(jsonPath("$.disputes[0].respondBy").value(today.plusDays(7).toString()))
                .andExpect(jsonPath("$.remaining").value(12_000));

        // Flutterwave decides it: the import resolves it.
        flutterwave.stubFor(get(urlPathEqualTo("/v3/chargebacks")).willReturn(okJson("""
                {"status":"success","data":[{"id":501,"amount":3000,"status":"won","tx_ref":"%s"}]}
                """.formatted(ref))));
        flutterwave.stubFor(get(urlPathEqualTo("/v3/chargebacks")).withQueryParam("page", equalTo("2"))
                .willReturn(okJson("{\"status\":\"success\",\"data\":[]}")));
        assertThat(sync.run().disputesResolved()).isEqualTo(1);
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/payments/{id}/card-adjustments", paymentId).with(admin()))
                .andExpect(jsonPath("$.disputes[0].status").value("WON"));

        // The merchant refunds through the API, with its own key. A retry with the same Idempotency-Key returns the
        // refund already made, without asking Flutterwave again.
        flutterwave.stubFor(post(urlEqualTo("/v3/transactions/4242/refund")).willReturn(okJson(
                "{\"status\":\"success\",\"data\":{\"id\":8700,\"tx_id\":4242,\"status\":\"completed\"}}")));
        flutterwave.resetRequests();
        String key = UUID.randomUUID().toString();
        for (int i = 0; i < 2; i++) {
            mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments/{id}/refunds", paymentId)
                            .header("Authorization", shop.bearer()).header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":2000,\"reason\":\"Paid twice\"}"))
                    .andExpect(status().is(i == 0 ? 201 : 200))
                    .andExpect(jsonPath("$.amount").value(2000))
                    .andExpect(jsonPath("$.status").value("completed"))
                    .andExpect(jsonPath("$.processorReference").value("8700"));
        }
        flutterwave.verify(1, postRequestedFor(urlEqualTo("/v3/transactions/4242/refund")));
        // 20,000 less 5,000 and 2,000 refunded (the dispute was won): 13,000 left, never more.
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/payments/{id}/refunds", paymentId)
                        .header("Authorization", shop.bearer()))
                .andExpect(jsonPath("$.refundable").value(13_000))
                .andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments/{id}/refunds", paymentId)
                        .header("Authorization", shop.bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":13001}"))
                .andExpect(status().isConflict());
    }

    @Test
    void aRefundIsFollowedUntilItIsPaidAndPutBackWhenItFails() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "LIVE");
        String payment = paidLiveCardPayment(shop, 20_000, "5151");
        String failing = merchantRefund(shop, payment, 20_000, "9001");
        // Accepted is not paid.
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/payments/{id}/refunds", payment)
                        .header("Authorization", shop.bearer()))
                .andExpect(jsonPath("$.items[0].state").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.items[0].status").value("completed"))
                .andExpect(jsonPath("$.refundable").value(0));

        // Still "completed", or of another amount, or no answer: nothing concluded, and the reason kept.
        refundStatus("9001", 20_000, "completed");
        check(failing);
        assertThat(refund(failing)).containsEntry("state", "IN_PROGRESS").containsEntry("check_note", null);
        refundStatus("9001", 700, "failed");
        check(failing);
        assertThat(refund(failing)).containsEntry("state", "IN_PROGRESS");
        assertThat((String) refund(failing).get("check_note")).contains("is of 700, not 20000");
        flutterwave.stubFor(get(urlEqualTo("/v3/refunds/9001")).willReturn(aResponse().withStatus(500)));
        check(failing);
        assertThat(refund(failing)).containsEntry("state", "IN_PROGRESS");
        // Not asked again before its time.
        flutterwave.resetRequests();
        checks.checkDue();
        flutterwave.verify(0, getRequestedFor(urlEqualTo("/v3/refunds/9001")));

        // Not paid after 15 days: reported.
        jdbc.update("update card_refunds set created_at = now() - interval '16 days' where id = ?::uuid", failing);
        assertThat(reported(failing)).isEqualTo("OVERDUE");

        // Failed: put back once, and reported until it is made again.
        refundStatus("9001", 20_000, "failed");
        check(failing);
        checks.checkDue();
        disputes.concludeRefund(UUID.fromString(failing), UUID.fromString(payment), true, "completed-mpgs");
        assertThat(refund(failing)).containsEntry("state", "FAILED").containsEntry("processor_status", "failed");
        assertThat(jdbc.queryForMap("select kind, amount, product, after_booking_id is not null as after "
                + "from accounting_bookings where booking_key like 'rfr-%' and merchant_id = ?::uuid", shop.id()))
                .containsEntry("kind", "CARD_REFUND_REVERSAL").containsEntry("amount", 20_000L)
                .containsEntry("product", "MERCHANT_CARD").containsEntry("after", true);
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-money", shop.id()).with(admin()))
                .andExpect(jsonPath("$.balance").value(0));
        assertThat(reported(failing)).isEqualTo("FAILED");
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/payments/{id}/card-adjustments", payment).with(admin()))
                .andExpect(jsonPath("$.remaining").value(20_000))
                .andExpect(jsonPath("$.refunds[0].state").value("FAILED"))
                .andExpect(jsonPath("$.refunds[0].finishedAt").exists());

        String again = merchantRefund(shop, payment, 20_000, "9002");
        assertThat(reported(failing)).isNull();
        refundStatus("9002", 20_000, "completed-mpgs");
        check(again);
        assertThat(refund(again)).containsEntry("state", "PAID").containsEntry("reversal_booking_id", null);
    }

    private String paidLiveCardPayment(TestMerchant shop, long amount, String transactionId) {
        Payment p = tx.execute(s -> payments.saveAndFlush(Payment.createCard(new Payment.NewCardPayment(
                UUID.fromString(shop.id()), ApiEnvironment.LIVE, AccountMode.AGGREGATOR, ProviderCode.FLUTTERWAVE,
                false, amount, "UGX", uniqueCode("rf"), UUID.randomUUID().toString(), "hash", null, null, null),
                Instant.now())));
        jdbc.update("update payments set status = 'SUCCESSFUL', completed_at = now(), provider_transaction_id = ? "
                + "where id = ?", transactionId, p.getId());
        return p.getId().toString();
    }

    private String merchantRefund(TestMerchant shop, String payment, long amount, String refundId) throws Exception {
        flutterwave.stubFor(post(urlEqualTo("/v3/transactions/5151/refund")).willReturn(okJson(
                "{\"status\":\"success\",\"data\":{\"id\":" + refundId + ",\"status\":\"completed\"}}")));
        return parse(mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments/{id}/refunds", payment)
                        .header("Authorization", shop.bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":" + amount + "}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
    }

    private static void refundStatus(String refundId, long amount, String status) {
        flutterwave.stubFor(get(urlEqualTo("/v3/refunds/" + refundId)).willReturn(okJson("{\"id\":" + refundId
                + ",\"amount_refunded\":" + amount + ",\"status\":\"" + status + "\"}")));
    }

    /** Checks it now, whenever it was due. */
    private void check(String refund) {
        jdbc.update("update card_refunds set next_check_at = now() - interval '1 minute' where id = ?::uuid", refund);
        checks.checkDue();
        assertThat(jdbc.queryForObject("select next_check_at is null or next_check_at > now() from card_refunds "
                + "where id = ?::uuid", Boolean.class, refund)).as("the check finished").isTrue();
    }

    private Map<String, Object> refund(String id) {
        return jdbc.queryForMap("select * from card_refunds where id = ?::uuid", id);
    }

    /** The refund's problem in the reconciliation report, or null. */
    private String reported(String refund) {
        return reconciliation.now().refunds().stream().filter(r -> r.refundId().toString().equals(refund))
                .map(CardReconciliation.RefundIssue::problem).findFirst().orElse(null);
    }

    @Test
    void mobileMoneyIsNotRefundedAndOnlyAMerchantsOwnPaymentsAre() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        TestMerchant other = newMerchant("AGGREGATOR", "TEST");
        String payment = parse(mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments")
                        .header("Authorization", shop.bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\""
                                + uniqueCode("mm") + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments/{id}/refunds", payment)
                        .header("Authorization", shop.bearer()).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("REFUND_NOT_SUPPORTED"));
        mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments/{id}/refunds", payment)
                        .header("Authorization", other.bearer()).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound());
    }

    @Test
    void theConsoleIsToldLiveCardsAreAvailable() throws Exception {
        String adminUser = users.create("uid-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.ADMIN, null).getId().toString();
        mvc.perform(MockMvcRequestBuilders.get("/api/ui/admin/platform")
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", adminUser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cardsAvailable").value(true))
                .andExpect(jsonPath("$.liveCardsAvailable").value(true));
    }

    @Test
    void testCardPaymentsStillUseTheMockWhenItIsOn() throws Exception {
        // TEST keys: the mock (it is on in tests), not Flutterwave.
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        enableCards(shop);
        JsonNode session = newSession(shop, 5_000);
        String redirect = parse(mvc.perform(MockMvcRequestBuilders.post("/api/public/checkout/{token}/pay",
                                tokenOf(session))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"method\":\"CARD\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).at("/redirectUrl").asString();
        assertThat(redirect).doesNotStartWith("https://checkout.flutterwave.com");
        flutterwave.verify(0, postRequestedFor(urlEqualTo("/v3/payments")));
    }

    // --- helpers ---

    private void enableCards(TestMerchant m) throws Exception {
        mvc.perform(patch("/api/admin/merchants/{id}", m.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":true}"))
                .andExpect(status().isOk());
    }

    private JsonNode newSession(TestMerchant m, long amount) throws Exception {
        return parse(mvc.perform(MockMvcRequestBuilders.post("/api/v1/checkout-sessions")
                        .header("Authorization", m.bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":" + amount + ",\"merchantReference\":\"" + uniqueCode("fw")
                                + "\",\"description\":\"Order\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private String statusOf(String paymentId) {
        return jdbc.queryForObject("select status from payments where id = ?::uuid", String.class, paymentId);
    }

    private static String tokenOf(JsonNode session) {
        String url = session.at("/url").asString();
        return url.substring(url.lastIndexOf('/') + 1);
    }
}
