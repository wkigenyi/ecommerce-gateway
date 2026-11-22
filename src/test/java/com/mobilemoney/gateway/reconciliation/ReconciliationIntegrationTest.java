package com.mobilemoney.gateway.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.payment.PaymentStatusService;

/** Reconciliation against the mock provider; payment ages are simulated by back-dating rows. */
class ReconciliationIntegrationTest extends IntegrationTest {

    @Autowired
    ReconciliationService reconciliation;

    @Autowired
    PaymentStatusService statusService;

    @Autowired
    JdbcTemplate jdbc;

    TestMerchant merchant;

    @BeforeEach
    void setUp() throws Exception {
        merchant = newMerchant("AGGREGATOR", "TEST");
    }

    @Test
    void uncertainInitiationWithoutCallbackIsResolvedByStatusCheck() throws Exception {
        // Mock '4': initiation times out, but the customer pays and no callback ever arrives.
        UUID id = createPayment("0772000004");
        assertThat(payment(id).at("/status").asString()).isEqualTo("PENDING");
        Thread.sleep(400); // mock completion delay
        backdate(id, "10 seconds");

        reconciliation.runOnce();

        JsonNode p = payment(id);
        assertThat(p.at("/status").asString()).isEqualTo("SUCCESSFUL");
        assertThat(p.at("/providerTransactionId").asString()).startsWith("MOCK-");
        assertThat(checkCount(id)).isEqualTo(1);
    }

    @Test
    void paymentWithNoResultIsExpiredAfterTimeout() throws Exception {
        UUID id = createPayment("0772000002"); // customer never responds
        backdate(id, "20 minutes");

        reconciliation.runOnce();

        assertThat(payment(id).at("/status").asString()).isEqualTo("EXPIRED");
    }

    @Test
    void lateResultReplacesExpiryAndIsReported() throws Exception {
        UUID id = createPayment("0772100004");
        statusService.expire(id);
        assertThat(payment(id).at("/status").asString()).isEqualTo("EXPIRED");
        Thread.sleep(400);
        backdate(id, "10 seconds");

        reconciliation.runOnce();

        assertThat(payment(id).at("/status").asString()).isEqualTo("SUCCESSFUL");
        String report = mvc.perform(get("/api/admin/reconciliation/report").with(admin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(parse(report).at("/lateResults").findValuesAsString("paymentId")).contains(id.toString());
    }

    @Test
    void rechecksBackOff() throws Exception {
        UUID id = createPayment("0772200002");
        backdate(id, "10 seconds");

        reconciliation.runOnce();
        assertThat(checkCount(id)).isEqualTo(1);
        // Next check is due 2 x recheck-after after the last one, not immediately.
        reconciliation.runOnce();
        assertThat(checkCount(id)).isEqualTo(1);
        assertThat(reconciliation.findDue(java.time.Instant.now().plusSeconds(5))).contains(id);
    }

    @Test
    void expiredPaymentsBeyondTheLateResultWindowAreLeftAlone() throws Exception {
        UUID id = createPayment("0772300002");
        statusService.expire(id);
        backdate(id, "3 days");

        reconciliation.runOnce();

        assertThat(checkCount(id)).isZero();
        assertThat(payment(id).at("/status").asString()).isEqualTo("EXPIRED");
    }

    @Test
    void adminEndpointsAndEmptyBalanceForTestPayments() throws Exception {
        UUID id = createPayment("0772123456");
        mvc.perform(post("/api/admin/payments/{id}/recheck", id).with(admin())).andExpect(status().isOk());
        mvc.perform(post("/api/admin/payments/{id}/recheck", UUID.randomUUID()).with(admin()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/admin/reconciliation/run").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checked").isNumber());
        mvc.perform(get("/api/admin/reconciliation/report").param("date", "2026-01-01").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalPayments").value(0))
                .andExpect(jsonPath("$.missingAccountingEntries").isArray())
                // the old name, until the UI switches
                .andExpect(jsonPath("$.missingLedgerCredits").isArray());

        // TEST (simulated) payments are never booked: the settlement balance stays 0.
        mvc.perform(get("/api/v1/balance").header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountMode").value("AGGREGATOR"))
                .andExpect(jsonPath("$.balances[0].balance").value(0))
                .andExpect(jsonPath("$.balances[0].pending").value(0))
                .andExpect(jsonPath("$.balances[0].asOf").doesNotExist());
        mvc.perform(get("/api/admin/merchants/{id}/ledger", merchant.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries").isEmpty());
    }

    // --- helpers ---

    private UUID createPayment(String msisdn) throws Exception {
        String res = mvc.perform(post("/api/v1/payments").header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"" + msisdn + "\",\"merchantReference\":\""
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(parse(res).at("/id").asString());
    }

    private JsonNode payment(UUID id) throws Exception {
        return parse(mvc.perform(get("/api/v1/payments/{id}", id).header("Authorization", merchant.bearer()))
                .andReturn().getResponse().getContentAsString());
    }

    private void backdate(UUID id, String by) {
        jdbc.update("update payments set created_at = created_at - cast(? as interval) where id = ?", by, id);
    }

    private int checkCount(UUID id) {
        return jdbc.queryForObject("select check_count from payments where id = ?", Integer.class, id);
    }
}
