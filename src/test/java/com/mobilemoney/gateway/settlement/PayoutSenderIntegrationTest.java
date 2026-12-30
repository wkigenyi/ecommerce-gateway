package com.mobilemoney.gateway.settlement;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/**
 * Payouts to MTN wallets sent by the gateway (MTN Disbursements), against a WireMock stand-in for MTN: sent once
 * approved, never sent twice, the result recorded on the line and booked with the payout fee.
 */
class PayoutSenderIntegrationTest extends IntegrationTest {

    static final WireMockServer mtn = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        mtn.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.providers.mtn.base-url", mtn::baseUrl);
        registry.add("gateway.providers.mtn.currency", () -> "UGX");
        registry.add("gateway.providers.mtn.target-environment", () -> "mtnuganda");
        registry.add("gateway.providers.mtn-disbursement.enabled", () -> "true");
        registry.add("gateway.providers.mtn-disbursement.subscription-key", () -> "disb-key");
        registry.add("gateway.providers.mtn-disbursement.api-user", () -> "disb-user");
        registry.add("gateway.providers.mtn-disbursement.api-key", () -> "disb-secret");
        registry.add("gateway.settlement.payout-fees.mtn-wallet", () -> "500");
    }

    @AfterAll
    static void stop() {
        mtn.stop();
    }

    @Autowired
    PayoutSender sender;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    UserService users;

    @BeforeEach
    void setUp() {
        mtn.resetAll();
        mtn.stubFor(post(urlEqualTo("/disbursement/token/"))
                .willReturn(okJson("{\"access_token\":\"tok\",\"token_type\":\"access_token\",\"expires_in\":3600}")));
        // Earlier tests' lines are not this one's business.
        jdbc.update("update payout_lines set next_send_at = now() + interval '1 day' where send_status is not null");
    }

    @Test
    void anApprovedMtnWalletPayoutIsSentAndBookedWithItsFee() throws Exception {
        String line = approvedLine(20_000);
        Map<String, Object> l = jdbc.queryForMap("select send_status, disbursement_ref::text as ref, fee from payout_lines "
                + "where id = ?::uuid", line);
        assertThat(l).containsEntry("send_status", "QUEUED").containsEntry("fee", 500L);
        String ref = (String) l.get("ref");
        assertThat(UUID.fromString(ref).version()).isEqualTo(4); // MTN takes no other version

        mtn.stubFor(post(urlEqualTo("/disbursement/v1_0/transfer")).willReturn(aResponse().withStatus(202)));
        sender.runOnce();
        mtn.verify(postRequestedFor(urlEqualTo("/disbursement/v1_0/transfer"))
                .withHeader("X-Reference-Id", equalTo(ref))
                .withHeader("Ocp-Apim-Subscription-Key", equalTo("disb-key"))
                .withHeader("X-Target-Environment", equalTo("mtnuganda"))
                .withHeader("Authorization", equalTo("Bearer tok"))
                .withRequestBody(matchingJsonPath("$.amount", equalTo("19500"))) // 20,000 less the 500 fee
                .withRequestBody(matchingJsonPath("$.currency", equalTo("UGX")))
                .withRequestBody(matchingJsonPath("$.payee.partyId", equalTo("256772123456")))
                .withRequestBody(matchingJsonPath("$.externalId", equalTo(line))));
        assertThat(sendStatus(line)).isEqualTo("SENT");

        // While MTN has it, nobody records it by hand, and the batch cannot be cancelled.
        String batch = batchOf(line);
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/settlement-batches/{id}/lines/{line}/paid", batch, line)
                        .with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reference\":\"x\",\"paidOn\":\"2026-11-28\"}"))
                .andExpect(status().isConflict());
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/settlement-batches/{id}/cancel", batch).with(admin()))
                .andExpect(status().isConflict());

        mtn.stubFor(get(urlEqualTo("/disbursement/v1_0/transfer/" + ref)).willReturn(okJson(
                "{\"amount\":\"19500\",\"currency\":\"UGX\",\"financialTransactionId\":\"MTN-PAY-1\","
                        + "\"externalId\":\"" + line + "\",\"status\":\"SUCCESSFUL\"}")));
        due(line);
        assertThat(sender.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForMap("select status, reference, recorded_by, send_status from payout_lines "
                + "where id = ?::uuid", line))
                .containsEntry("status", "PAID").containsEntry("reference", "MTN-PAY-1")
                .containsEntry("recorded_by", "mtn-disbursement").containsEntry("send_status", "DONE");
        // Booked: the withdrawal of what the merchant got, then the fee, after it.
        assertThat(jdbc.queryForList("select kind || ' ' || amount || ' ' || fee || ' ' || coalesce(channel, '') "
                + "from accounting_bookings where id in (select booking_id from payout_lines where id = ?::uuid "
                + "union select fee_booking_id from payout_lines where id = ?::uuid) order by id", String.class,
                line, line))
                .containsExactly("PAYOUT 19500 0 MTN_DISBURSEMENT", "PAYOUT_FEE 0 500 ");
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/settlement-batches/{id}", batch).with(admin()))
                .andExpect(jsonPath("$.batch.status").value("COMPLETED"))
                .andExpect(jsonPath("$.lines[0].fee").value(500))
                .andExpect(jsonPath("$.lines[0].netAmount").value(19_500))
                .andExpect(jsonPath("$.lines[0].sendStatus").value("DONE"));
    }

    @Test
    void aLostAnswerIsCheckedNeverSentBlindlyAndAFailureFreesTheMoney() throws Exception {
        String line = approvedLine(8_000);
        String ref = jdbc.queryForObject("select disbursement_ref::text from payout_lines where id = ?::uuid",
                String.class, line);

        // MTN's answer is lost: not known whether it has the transfer.
        mtn.stubFor(post(urlEqualTo("/disbursement/v1_0/transfer")).willReturn(aResponse().withStatus(503)));
        sender.runOnce();
        assertThat(sendStatus(line)).isEqualTo("UNKNOWN");
        mtn.verify(1, postRequestedFor(urlEqualTo("/disbursement/v1_0/transfer")));

        // MTN never got it: sent again, under the same reference.
        mtn.stubFor(get(urlEqualTo("/disbursement/v1_0/transfer/" + ref)).willReturn(aResponse().withStatus(404)));
        mtn.stubFor(post(urlEqualTo("/disbursement/v1_0/transfer")).willReturn(aResponse().withStatus(202)));
        due(line);
        sender.runOnce();
        mtn.verify(2, postRequestedFor(urlEqualTo("/disbursement/v1_0/transfer"))
                .withHeader("X-Reference-Id", equalTo(ref)));
        assertThat(sendStatus(line)).isEqualTo("SENT");

        // Still pending at MTN: only checked, not sent again.
        mtn.stubFor(get(urlEqualTo("/disbursement/v1_0/transfer/" + ref)).willReturn(okJson("{\"status\":\"PENDING\"}")));
        due(line);
        sender.runOnce();
        mtn.verify(2, postRequestedFor(urlEqualTo("/disbursement/v1_0/transfer")));

        // MTN gives up: the line fails, and the money is available for the next payout.
        mtn.stubFor(get(urlEqualTo("/disbursement/v1_0/transfer/" + ref)).willReturn(okJson(
                "{\"status\":\"FAILED\",\"reason\":\"PAYEE_NOT_FOUND\"}")));
        due(line);
        assertThat(sender.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForMap("select status, failure_reason from payout_lines where id = ?::uuid", line))
                .containsEntry("status", "FAILED");
        assertThat(jdbc.queryForObject("select count(*) from accounting_bookings where booking_key like 'po-%' and "
                + "id = (select booking_id from payout_lines where id = ?::uuid)", Integer.class, line)).isZero();
    }

    @Test
    void airtelWalletsArePaidByHandAndMustBeAirtelNumbers() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(put("/api/admin/merchants/{id}/payout-settings", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"method\":\"AIRTEL_WALLET\",\"accountName\":\"Shop\",\"msisdn\":\"0772123456\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/merchants/{id}/payout-settings", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"method\":\"AIRTEL_WALLET\",\"accountName\":\"Shop\",\"msisdn\":\"0752123456\","
                                + "\"schedule\":\"DAILY\"}"))
                .andExpect(status().isOk());
        String line = approved(shop, 6_000);
        assertThat(sendStatus(line)).isNull();
    }

    // --- helpers ---

    private String approvedLine(long available) throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(put("/api/admin/merchants/{id}/payout-settings", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"method\":\"MTN_WALLET\",\"accountName\":\"Shop\",\"msisdn\":\"0772123456\","
                                + "\"schedule\":\"DAILY\"}"))
                .andExpect(status().isOk());
        return approved(shop, available);
    }

    /** A batch for the merchant, with {@code available} in its settlement account, approved by a second admin. */
    private String approved(TestMerchant shop, long available) throws Exception {
        jdbc.update("update fineract_merchant_accounts set status = 'OPEN', fineract_account_id = 1, "
                + "fineract_balance = ?, balance_synced_at = now(), opened_at = now() "
                + "where merchant_id = ?::uuid and product = 'MERCHANT_SETTLEMENT'", available, shop.id());
        String batch = parse(mvc.perform(MockMvcRequestBuilders.post("/api/admin/settlement-batches").with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"merchantIds\":[\"" + shop.id() + "\"]}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).at("/batch/id").asString();
        String second = users.create("ps-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.ADMIN, null).getId().toString();
        mvc.perform(MockMvcRequestBuilders.post("/api/ui/admin/settlement-batches/{id}/approve", batch)
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", second))
                .andExpect(status().isOk());
        return jdbc.queryForObject("select id::text from payout_lines where batch_id = ?::uuid", String.class, batch);
    }

    private String sendStatus(String line) {
        return jdbc.queryForObject("select send_status from payout_lines where id = ?::uuid", String.class, line);
    }

    private String batchOf(String line) {
        return jdbc.queryForObject("select batch_id::text from payout_lines where id = ?::uuid", String.class, line);
    }

    private void due(String line) {
        jdbc.update("update payout_lines set next_send_at = now() - interval '1 second' where id = ?::uuid", line);
    }
}
