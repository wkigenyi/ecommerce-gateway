package com.mobilemoney.gateway.ui.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class UiWebhooksIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";
    /** Nothing listens here, so deliveries fail and stay PENDING (then DEAD). */
    private static final String UNREACHABLE = "http://127.0.0.1:9/hooks";

    @Autowired
    UserService users;

    private TestMerchant shop;
    private TestMerchant other;
    private String adminId;
    private String shopUserId;
    private String otherUserId;
    private String deliveryId;

    @BeforeEach
    void setUp() throws Exception {
        shop = newMerchant("AGGREGATOR", "TEST", UNREACHABLE);
        other = newMerchant("AGGREGATOR", "TEST", UNREACHABLE);
        adminId = newUser(UserRole.ADMIN, null);
        shopUserId = newUser(UserRole.MERCHANT, UUID.fromString(shop.id()));
        otherUserId = newUser(UserRole.MERCHANT, UUID.fromString(other.id()));
        deliveryId = parse(mvc.perform(as(shopUserId, post("/api/ui/portal/webhook-settings/test")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventType").value("webhook.test"))
                .andExpect(jsonPath("$.targetUrl").value(UNREACHABLE))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
    }

    @Test
    void adminListsAndFiltersDeliveries() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/webhooks").param("merchantId", shop.id())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(deliveryId))
                .andExpect(jsonPath("$.items[0].merchantCode").value(shop.code()));
        mvc.perform(as(adminId, get("/api/ui/admin/webhooks")
                        .param("merchantId", shop.id()).param("status", "DELIVERED")))
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    void portalListIsScopedToTheUsersMerchant() throws Exception {
        mvc.perform(as(shopUserId, get("/api/ui/portal/webhooks").param("size", "100")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].merchantId", everyItem(is(shop.id()))));
        mvc.perform(as(otherUserId, get("/api/ui/portal/webhooks").param("size", "100")))
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    void deliveryDetailHasThePayloadAndIsScoped() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/webhooks/{id}", deliveryId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.id").value(deliveryId))
                .andExpect(jsonPath("$.merchantName").value("Merchant " + shop.code()))
                .andExpect(jsonPath("$.payload", startsWith("{")));
        mvc.perform(as(shopUserId, get("/api/ui/portal/webhooks/{id}", deliveryId)))
                .andExpect(status().isOk());
        mvc.perform(as(otherUserId, get("/api/ui/portal/webhooks/{id}", deliveryId)))
                .andExpect(status().isNotFound());
        mvc.perform(as(adminId, get("/api/ui/admin/webhooks/{id}", UUID.randomUUID())))
                .andExpect(status().isNotFound());
    }

    @Test
    void replayRequeuesTheDelivery() throws Exception {
        mvc.perform(as(shopUserId, post("/api/ui/portal/webhooks/{id}/replay", deliveryId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(deliveryId))
                .andExpect(jsonPath("$.status").value("PENDING"));
        mvc.perform(as(adminId, post("/api/ui/admin/webhooks/{id}/replay", deliveryId)))
                .andExpect(status().isOk());
        mvc.perform(as(otherUserId, post("/api/ui/portal/webhooks/{id}/replay", deliveryId)))
                .andExpect(status().isNotFound());
        mvc.perform(as(shopUserId, post("/api/ui/admin/webhooks/{id}/replay", deliveryId)))
                .andExpect(status().isForbidden());
    }

    @Test
    void merchantManagesTheirEndpoint() throws Exception {
        mvc.perform(as(shopUserId, get("/api/ui/portal/webhook-settings")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookUrl").value(UNREACHABLE));

        mvc.perform(as(shopUserId, put("/api/ui/portal/webhook-settings")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"webhookUrl\":\"not a url\"}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(as(shopUserId, put("/api/ui/portal/webhook-settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"webhookUrl\":\"https://shop.example.com/hooks\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookUrl").value("https://shop.example.com/hooks"));

        // Empty stops webhooks; a test event then has nowhere to go.
        mvc.perform(as(shopUserId, put("/api/ui/portal/webhook-settings")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"webhookUrl\":\"\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookUrl").doesNotExist());
        mvc.perform(as(shopUserId, post("/api/ui/portal/webhook-settings/test")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void rotatingTheSecretReturnsItOnce() throws Exception {
        String first = parse(mvc.perform(as(shopUserId, post("/api/ui/portal/webhook-settings/secret")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).at("/webhookSecret").asString();
        String second = parse(mvc.perform(as(shopUserId, post("/api/ui/portal/webhook-settings/secret")))
                .andReturn().getResponse().getContentAsString()).at("/webhookSecret").asString();
        assertThat(first).isNotBlank().isNotEqualTo(second);
        // Admins have no portal endpoint settings.
        mvc.perform(as(adminId, post("/api/ui/portal/webhook-settings/secret")))
                .andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private String newUser(UserRole role, UUID merchantId) {
        return users.create("uiw-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role,
                merchantId).getId().toString();
    }
}
