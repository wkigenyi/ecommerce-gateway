package com.mobilemoney.gateway.ui.api;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class UiPaymentDetailIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";

    @Autowired
    UserService users;

    private TestMerchant shop;
    private String adminId;
    private String shopUserId;
    private String otherUserId;
    private String paymentId;

    @BeforeEach
    void setUp() throws Exception {
        shop = newMerchant("AGGREGATOR", "TEST");
        TestMerchant other = newMerchant("AGGREGATOR", "TEST");
        adminId = newUser(UserRole.ADMIN, null);
        shopUserId = newUser(UserRole.MERCHANT, UUID.fromString(shop.id()));
        otherUserId = newUser(UserRole.MERCHANT, UUID.fromString(other.id()));
        paymentId = pay(shop, "0772123456");
        // The mock provider approves it shortly after.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                mvc.perform(as(adminId, get("/api/ui/admin/payments/{id}", paymentId)))
                        .andExpect(jsonPath("$.status").value("SUCCESSFUL")));
    }

    @Test
    void adminSeesEverything() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/payments/{id}", paymentId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(paymentId))
                .andExpect(jsonPath("$.merchantId").value(shop.id()))
                .andExpect(jsonPath("$.merchantCode").value(shop.code()))
                .andExpect(jsonPath("$.msisdn").value("256772***456"))
                .andExpect(jsonPath("$.terminal").value(true))
                .andExpect(jsonPath("$.accountMode").value("AGGREGATOR"))
                .andExpect(jsonPath("$.idempotencyKey").isNotEmpty())
                .andExpect(jsonPath("$.checkCount").isNumber())
                .andExpect(jsonPath("$.events[*].toStatus", hasItem("SUCCESSFUL")))
                // Provider calls are listed too, with their (masked) detail.
                .andExpect(jsonPath("$.events[?(@.type != 'STATE_CHANGE')]").isNotEmpty())
                .andExpect(jsonPath("$.deliveries").isArray());
    }

    @Test
    void merchantSeesTheirOwnPaymentWithoutInternals() throws Exception {
        mvc.perform(as(shopUserId, get("/api/ui/portal/payments/{id}", paymentId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(paymentId))
                .andExpect(jsonPath("$.events[*].type", everyItem(is("STATE_CHANGE"))))
                .andExpect(jsonPath("$.events[0].detail").doesNotExist())
                .andExpect(jsonPath("$.accountMode").doesNotExist())
                .andExpect(jsonPath("$.idempotencyKey").doesNotExist())
                .andExpect(jsonPath("$.providerRef").doesNotExist())
                .andExpect(jsonPath("$.callbackUrl").doesNotExist())
                .andExpect(jsonPath("$.checkCount").doesNotExist());
    }

    @Test
    void anotherMerchantsPaymentIsNotFound() throws Exception {
        mvc.perform(as(otherUserId, get("/api/ui/portal/payments/{id}", paymentId)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(as(adminId, get("/api/ui/admin/payments/{id}", UUID.randomUUID())))
                .andExpect(status().isNotFound());
        mvc.perform(as(shopUserId, get("/api/ui/admin/payments/{id}", paymentId)))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminCanRecheckWithTheProvider() throws Exception {
        mvc.perform(as(adminId, post("/api/ui/admin/payments/{id}/recheck", paymentId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(paymentId))
                .andExpect(jsonPath("$.previousStatus").value("SUCCESSFUL"))
                .andExpect(jsonPath("$.status").value("SUCCESSFUL"));
        mvc.perform(as(shopUserId, post("/api/ui/admin/payments/{id}/recheck", paymentId)))
                .andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private String newUser(UserRole role, UUID merchantId) {
        return users.create("uid-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role,
                merchantId).getId().toString();
    }

    private String pay(TestMerchant m, String msisdn) throws Exception {
        String body = mvc.perform(post("/api/v1/payments").header("Authorization", m.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 7500, "msisdn": "%s", "merchantReference": "%s", "description": "UI test"}
                                """.formatted(msisdn, uniqueCode("detail"))))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return parse(body).at("/id").asString();
    }
}
