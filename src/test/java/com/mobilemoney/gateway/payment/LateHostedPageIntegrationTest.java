package com.mobilemoney.gateway.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.provider.card.HostedPayment;

/**
 * A processor's page that arrives after the payer gave the card payment up must not be offered to them: they
 * may already be paying another way, and paying both would charge them twice.
 */
class LateHostedPageIntegrationTest extends IntegrationTest {

    @Autowired
    PaymentStatusService statusService;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void aPageForAPaymentThatStoppedWaitingIsNotRecorded() throws Exception {
        TestMerchant merchant = newMerchant("AGGREGATOR", "TEST", "http://localhost:9/hook");
        mvc.perform(patch("/api/admin/merchants/{id}", merchant.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":true}"))
                .andExpect(status().isOk());
        JsonNode session = parse(mvc.perform(post("/api/v1/checkout-sessions")
                        .header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": 1000, \"merchantReference\": \"late-page\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        String url = session.at("/url").asString();
        String token = url.substring(url.lastIndexOf('/') + 1);
        RequestPostProcessor payer = payer();

        mvc.perform(post("/api/public/checkout/{token}/pay", token).with(payer)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"method\":\"CARD\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/public/checkout/{token}/abandon", token).with(payer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attempt.status").value("EXPIRED"));
        UUID paymentId = jdbc.queryForObject(
                "select id from payments where merchant_reference = 'late-page-1' and merchant_id = ?::uuid",
                UUID.class, merchant.id());
        String pageBefore = redirectUrlOf(paymentId);

        // As if the processor had only now answered the request to create the page.
        Payment after = statusService.applyHostedPage(paymentId,
                new HostedPayment("https://late.example/page", "CREATED"));

        assertThat(after.getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(redirectUrlOf(paymentId)).isEqualTo(pageBefore).isNotEqualTo("https://late.example/page");
        assertThat(jdbc.queryForObject("select count(*) from payment_events where payment_id = ?::uuid "
                + "and detail ->> 'result' = 'late page ignored'", Integer.class, paymentId)).isEqualTo(1);
    }

    private String redirectUrlOf(UUID paymentId) {
        return jdbc.queryForObject("select redirect_url from payments where id = ?", String.class, paymentId);
    }

    private static RequestPostProcessor payer() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        String ip = "10." + r.nextInt(1, 255) + "." + r.nextInt(1, 255) + "." + r.nextInt(1, 255);
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }
}
