package com.mobilemoney.gateway.accounting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** Fee plans through the admin API, and the fee fixed on a successful payment (mock provider, TEST). */
class FeePlanIntegrationTest extends IntegrationTest {

    @Autowired
    PaymentRepository payments;

    @Autowired
    AccountingEntries entries;

    @Autowired
    UserService users;

    @Test
    void showsThePlatformDefaultsWithTheCurrentModeFirst() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");

        mvc.perform(get("/api/admin/merchants/{id}/fee-plan", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentMode").value("DIRECT"))
                .andExpect(jsonPath("$.vatRateBps").value(0))
                .andExpect(jsonPath("$.plans[0].mode").value("DIRECT"))
                .andExpect(jsonPath("$.plans[0].percentBps").value(50))
                .andExpect(jsonPath("$.plans[0].minFee").value(100))
                .andExpect(jsonPath("$.plans[0].maxFee").value(2500))
                .andExpect(jsonPath("$.plans[0].custom").value(false))
                .andExpect(jsonPath("$.plans[1].mode").value("AGGREGATOR"))
                .andExpect(jsonPath("$.plans[1].percentBps").value(300))
                .andExpect(jsonPath("$.plans[1].maxFee").doesNotExist())
                // Cards, for any mode: card money is always aggregated.
                .andExpect(jsonPath("$.card.mode").value("AGGREGATOR"))
                .andExpect(jsonPath("$.card.percentBps").value(550))
                .andExpect(jsonPath("$.card.minFee").value(0))
                .andExpect(jsonPath("$.card.maxFee").doesNotExist())
                .andExpect(jsonPath("$.card.custom").value(false));
    }

    @Test
    void setsAndResetsAMerchantsOwnCardPlanApartFromItsMobileMoneyPlan() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");

        mvc.perform(put("/api/admin/merchants/{id}/fee-plan/card", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"percentBps\":500,\"minFee\":300,\"maxFee\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.card.percentBps").value(500))
                .andExpect(jsonPath("$.card.minFee").value(300))
                .andExpect(jsonPath("$.card.custom").value(true))
                .andExpect(jsonPath("$.card.platformDefault.percentBps").value(550))
                // The AGGREGATOR mobile money plan is untouched.
                .andExpect(jsonPath("$.plans[1].mode").value("AGGREGATOR"))
                .andExpect(jsonPath("$.plans[1].percentBps").value(300))
                .andExpect(jsonPath("$.plans[1].custom").value(false));

        mvc.perform(put("/api/admin/merchants/{id}/fee-plan/card", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"percentBps\":1001,\"minFee\":0}"))
                .andExpect(status().isBadRequest());

        mvc.perform(delete("/api/admin/merchants/{id}/fee-plan/card", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.card.percentBps").value(550))
                .andExpect(jsonPath("$.card.custom").value(false));
    }

    @Test
    void setsAndResetsAMerchantsOwnPlan() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");

        mvc.perform(put("/api/admin/merchants/{id}/fee-plan/AGGREGATOR", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"percentBps\":150,\"minFee\":200,\"maxFee\":5000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plans[0].mode").value("AGGREGATOR"))
                .andExpect(jsonPath("$.plans[0].percentBps").value(150))
                .andExpect(jsonPath("$.plans[0].minFee").value(200))
                .andExpect(jsonPath("$.plans[0].maxFee").value(5000))
                .andExpect(jsonPath("$.plans[0].custom").value(true))
                .andExpect(jsonPath("$.plans[0].platformDefault.percentBps").value(300));

        mvc.perform(delete("/api/admin/merchants/{id}/fee-plan/AGGREGATOR", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plans[0].percentBps").value(300))
                .andExpect(jsonPath("$.plans[0].custom").value(false));
    }

    @Test
    void rejectsOutOfRangeValuesPerField() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");

        mvc.perform(put("/api/admin/merchants/{id}/fee-plan/DIRECT", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"percentBps\":1500,\"minFee\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.percentBps").exists())
                .andExpect(jsonPath("$.fields.minFee").exists());
        mvc.perform(put("/api/admin/merchants/{id}/fee-plan/DIRECT", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"percentBps\":50,\"minFee\":500,\"maxFee\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("maxFee must be at least minFee"));
        mvc.perform(get("/api/admin/merchants/{id}/fee-plan", UUID.randomUUID()).with(admin()))
                .andExpect(status().isNotFound());
    }

    @Test
    void aSuccessfulPaymentKeepsTheFeeOfThePlanInForce() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(put("/api/admin/merchants/{id}/fee-plan/AGGREGATOR", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"percentBps\":200,\"minFee\":0}"))
                .andExpect(status().isOk());

        String id = parse(mvc.perform(post("/api/v1/payments").header("Authorization", shop.bearer())
                        .header("Idempotency-Key", "fee-1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":12350,\"msisdn\":\"0772123456\",\"merchantReference\":\"fee-1\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(payments.findById(UUID.fromString(id)).orElseThrow().getFeeAmount()).isNotNull());

        // 2% of 12,350 = 247. TEST money is not real, so nothing is booked.
        var payment = payments.findById(UUID.fromString(id)).orElseThrow();
        assertThat(payment.getFeeAmount()).isEqualTo(247);
        assertThat(payment.getVatAmount()).isZero();
        assertThat(entries.forPayment(payment.getId())).isEmpty();

        // A later plan change does not touch it.
        mvc.perform(put("/api/admin/merchants/{id}/fee-plan/AGGREGATOR", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"percentBps\":900,\"minFee\":0}"))
                .andExpect(status().isOk());
        assertThat(payments.findById(payment.getId()).orElseThrow().getFeeAmount()).isEqualTo(247);

        mvc.perform(get("/api/ui/admin/payments/{id}", id)
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", adminUserId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.feeAmount").value(247))
                .andExpect(jsonPath("$.vatAmount").value(0))
                .andExpect(jsonPath("$.netAmount").value(12_350 - 247))
                .andExpect(jsonPath("$.accounting").doesNotExist());
    }


    private String adminUserId() {
        return users.create("fee-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.ADMIN, null).getId().toString();
    }
}
