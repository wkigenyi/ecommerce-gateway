package com.mobilemoney.gateway.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;

@Import(PaymentFlowIntegrationTest.FinalizedEvents.class)
class PaymentFlowIntegrationTest extends IntegrationTest {

    /** Captures PaymentFinalized events (what the webhook outbox will consume in phase 4). */
    @TestConfiguration
    static class FinalizedEvents {
        final List<PaymentFinalized> events = new CopyOnWriteArrayList<>();

        @EventListener
        void on(PaymentFinalized e) {
            events.add(e);
        }
    }

    @Autowired
    PaymentStatusService statusService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    FinalizedEvents finalized;

    TestMerchant merchant;

    @BeforeEach
    void setUp() throws Exception {
        merchant = newMerchant("AGGREGATOR", "TEST");
    }

    @Test
    void customerApprovesPayment() throws Exception {
        JsonNode created = parse(createPayment(merchant, "key-1", body(5000, "0772123456", "order-1"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.provider").value("MTN"))
                .andExpect(jsonPath("$.msisdn").value("256772123456"))
                .andExpect(jsonPath("$.environment").value("TEST"))
                .andReturn().getResponse().getContentAsString());
        String id = created.at("/id").asString();

        JsonNode done = awaitStatus(merchant, id, "SUCCESSFUL");
        assertThat(done.at("/providerTransactionId").asString()).startsWith("MOCK-");
        assertThat(done.at("/completedAt").isNull()).isFalse();

        assertThat(stateChanges(id)).containsExactly("null->CREATED", "CREATED->PENDING", "PENDING->SUCCESSFUL");
        assertThat(finalized.events).anyMatch(e -> e.paymentId().toString().equals(id)
                && e.status() == PaymentStatus.SUCCESSFUL);

        // Lookup by merchant reference.
        mvc.perform(get("/api/v1/payments").param("merchantReference", "order-1")
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void airtelNumberIsRoutedToAirtel() throws Exception {
        createPayment(merchant, "k", body(1000, "0752123456", "airtel-1"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.provider").value("AIRTEL"));
    }

    @Test
    void idempotentRetryReturnsSamePayment() throws Exception {
        String body = body(2500, "0772000000", "order-idem");
        String first = parse(createPayment(merchant, "same-key", body).andReturn().getResponse()
                .getContentAsString()).at("/id").asString();

        createPayment(merchant, "same-key", body)
                .andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(first));

        // Same key, different request.
        createPayment(merchant, "same-key", body(9999, "0772000000", "order-idem"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // New key, reused merchant reference.
        createPayment(merchant, "other-key", body)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_REFERENCE"));

        Integer count = jdbc.queryForObject("select count(*) from payments where merchant_id = ?::uuid",
                Integer.class, merchant.id());
        assertThat(count).isEqualTo(1);
    }

    @Test
    void concurrentRetriesCreateOnePayment() throws Exception {
        String body = body(3000, "0772000000", "order-concurrent");
        int n = 8;
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(n)) {
            List<java.util.concurrent.Future<String>> results = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    var res = createPayment(merchant, "concurrent-key", body).andReturn().getResponse();
                    return res.getStatus() + ":" + parse(res.getContentAsString()).at("/id").asString();
                }));
            }
            start.countDown();
            java.util.Set<String> outcomes = new java.util.HashSet<>();
            for (var f : results) {
                outcomes.add(f.get());
            }
            // Every request gets 202 with the same payment id.
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.iterator().next()).startsWith("202:");
        }
        Integer count = jdbc.queryForObject("select count(*) from payments where merchant_id = ?::uuid",
                Integer.class, merchant.id());
        assertThat(count).isEqualTo(1);
    }

    @Test
    void customerDeclines() throws Exception {
        String id = createAndGetId(merchant, body(1000, "0772000001", "declined"));
        JsonNode done = awaitStatus(merchant, id, "FAILED");
        assertThat(done.at("/failureReason").asString()).contains("declined");
    }

    @Test
    void insufficientFunds() throws Exception {
        String id = createAndGetId(merchant, body(1000, "0772000005", "broke"));
        assertThat(awaitStatus(merchant, id, "FAILED").at("/failureReason").asString()).contains("Insufficient");
    }

    @Test
    void providerRejectsAtInitiation() throws Exception {
        createPayment(merchant, "k", body(1000, "0772000003", "rejected"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("Mobile money account not found for this number"));
    }

    @Test
    void uncertainInitiationIsResolvedByStatusCheck() throws Exception {
        String id = parse(createPayment(merchant, "k", body(1000, "0772000004", "timeout"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();

        // No callback arrives; a status check (what reconciliation does) finds the success.
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(statusService.refresh(UUID.fromString(id)).getStatus())
                        .isEqualTo(PaymentStatus.SUCCESSFUL));
    }

    @Test
    void unansweredPaymentExpiresAndLateResultStillApplies() throws Exception {
        String id = createAndGetId(merchant, body(1000, "0772000002", "no-answer"));
        Thread.sleep(500);
        assertThat(statusService.refresh(UUID.fromString(id)).getStatus()).isEqualTo(PaymentStatus.PENDING);

        assertThat(statusService.expire(UUID.fromString(id)).getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        mvc.perform(get("/api/v1/payments/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("EXPIRED"));
        assertThat(finalized.events).anyMatch(e -> e.paymentId().toString().equals(id)
                && e.status() == PaymentStatus.EXPIRED);
    }

    @Test
    void validatesRequests() throws Exception {
        createPayment(merchant, "v1", body(100, "0772123456", "too-small"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));
        createPayment(merchant, "v2", "{\"amount\":1000,\"currency\":\"KES\",\"msisdn\":\"0772123456\","
                        + "\"merchantReference\":\"kes\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_CURRENCY"));
        createPayment(merchant, "v3", body(1000, "12345", "bad-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_MSISDN"));
        // 071x is not in the prefix table (not MTN/Airtel).
        createPayment(merchant, "v4", body(1000, "0712123456", "unknown-net"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PROVIDER_NOT_DETECTED"));
        createPayment(merchant, "v5", "{\"msisdn\":\"0772123456\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.amount").exists())
                .andExpect(jsonPath("$.fields.merchantReference").exists());
        mvc.perform(post("/api/v1/payments").header("Authorization", merchant.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(body(1000, "0772123456", "no-key")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void merchantLimitApplies() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/api/admin/merchants/{id}", merchant.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"maxAmount\":10000}"))
                .andExpect(status().isOk());
        createPayment(merchant, "limit", body(10001, "0772123456", "over-limit"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));
    }

    @Test
    void liveKeyNeedsRealProvider() throws Exception {
        String liveKey = issueApiKey(merchant.id(), "LIVE");
        mvc.perform(post("/api/v1/payments").header("Authorization", "Bearer " + liveKey)
                        .header("Idempotency-Key", "live-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body(1000, "0772123456", "live-1")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PROVIDER_UNAVAILABLE"));
        Integer count = jdbc.queryForObject("select count(*) from payments where merchant_id = ?::uuid",
                Integer.class, merchant.id());
        assertThat(count).isZero();
    }

    @Test
    void paymentsAreScopedToMerchantAndEnvironment() throws Exception {
        String id = createAndGetId(merchant, body(1000, "0772123456", "scoped"));

        TestMerchant other = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(get("/api/v1/payments/{id}", id).header("Authorization", other.bearer()))
                .andExpect(status().isNotFound());

        String liveKey = issueApiKey(merchant.id(), "LIVE");
        mvc.perform(get("/api/v1/payments/{id}", id).header("Authorization", "Bearer " + liveKey))
                .andExpect(status().isNotFound());
    }

    // --- helpers ---

    private ResultActions createPayment(TestMerchant m, String idempotencyKey, String body) throws Exception {
        return mvc.perform(post("/api/v1/payments")
                .header("Authorization", m.bearer())
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String createAndGetId(TestMerchant m, String body) throws Exception {
        String res = createPayment(m, UUID.randomUUID().toString(), body)
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return parse(res).at("/id").asString();
    }

    private JsonNode awaitStatus(TestMerchant m, String id, String expected) {
        JsonNode[] last = new JsonNode[1];
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            last[0] = parse(mvc.perform(get("/api/v1/payments/{id}", id).header("Authorization", m.bearer()))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            assertThat(last[0].at("/status").asString()).isEqualTo(expected);
        });
        return last[0];
    }

    private List<String> stateChanges(String paymentId) {
        return jdbc.queryForList("""
                select coalesce(from_status, 'null') || '->' || to_status from payment_events
                where payment_id = ?::uuid and type = 'STATE_CHANGE' order by id
                """, String.class, paymentId);
    }

    private static String body(long amount, String msisdn, String reference) {
        return """
                {"amount": %d, "msisdn": "%s", "merchantReference": "%s", "description": "Test order"}
                """.formatted(amount, msisdn, reference);
    }
}
