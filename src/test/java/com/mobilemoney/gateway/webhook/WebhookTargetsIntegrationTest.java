package com.mobilemoney.gateway.webhook;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import com.mobilemoney.gateway.IntegrationTest;

/** As in production: no webhook address inside the network, and https for LIVE, wherever a URL is given. */
@TestPropertySource(properties = "gateway.webhooks.allow-local-urls=false")
class WebhookTargetsIntegrationTest extends IntegrationTest {

    @Test
    void urlsAreCheckedOnTheMerchantAndOnEachPayment() throws Exception {
        TestMerchant m = newMerchant("AGGREGATOR", "TEST", "http://shop.example.com/hooks");
        update(m, "{\"webhookUrl\":\"http://169.254.169.254/latest\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.webhookUrl").exists());
        pay(m.bearer(), "https://10.0.0.5/hooks").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.callbackUrl").exists());
        pay(m.bearer(), "http://shop.example.com/one").andExpect(status().isAccepted());
        session(m.bearer(), "http://localhost/hooks").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.callbackUrl").exists());

        String live = "Bearer " + issueApiKey(m.id(), "LIVE"); // approves it for live
        pay(live, "http://shop.example.com/two").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.callbackUrl").exists());
        // The old http URL does not get in the way of other changes, but a new one must be https.
        update(m, "{\"name\":\"New name\",\"webhookUrl\":\"http://shop.example.com/hooks\"}").andExpect(status().isOk());
        update(m, "{\"webhookUrl\":\"http://shop.example.com/other\"}").andExpect(status().isBadRequest());
        update(m, "{\"webhookUrl\":\"https://shop.example.com/other\"}").andExpect(status().isOk());
    }

    private ResultActions update(TestMerchant m, String body) throws Exception {
        return mvc.perform(patch("/api/admin/merchants/{id}", m.id()).with(admin())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions pay(String bearer, String callbackUrl) throws Exception {
        return mvc.perform(post("/api/v1/payments").header("Authorization", bearer)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":5000,\"msisdn\":\"0772000002\",\"merchantReference\":\"" + UUID.randomUUID()
                        + "\",\"callbackUrl\":\"" + callbackUrl + "\"}"));
    }

    private ResultActions session(String bearer, String callbackUrl) throws Exception {
        return mvc.perform(post("/api/v1/checkout-sessions").header("Authorization", bearer)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":5000,\"merchantReference\":\"" + UUID.randomUUID()
                        + "\",\"callbackUrl\":\"" + callbackUrl + "\"}"));
    }
}
