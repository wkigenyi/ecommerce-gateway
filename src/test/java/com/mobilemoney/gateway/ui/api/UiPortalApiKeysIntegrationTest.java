package com.mobilemoney.gateway.ui.api;

import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class UiPortalApiKeysIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";

    @Autowired
    UserService users;

    @Test
    void merchantUserIssuesListsAndRevokesTheirOwnKeys() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST"); // comes with one TEST key
        String user = newUser(UserRole.MERCHANT, UUID.fromString(shop.id()));

        // In test mode the merchant cannot give itself a LIVE key.
        mvc.perform(as(user, get("/api/ui/portal/merchant"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.live").value(false))
                .andExpect(jsonPath("$.contactEmail").value("owner@shop.example"));
        mvc.perform(as(user, post("/api/ui/portal/api-keys")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"environment\":\"LIVE\"}")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("LIVE_NOT_APPROVED"));
        mvc.perform(post("/api/admin/merchants/{id}/go-live", shop.id()).with(admin())).andExpect(status().isOk());
        mvc.perform(as(user, get("/api/ui/portal/merchant"))).andExpect(jsonPath("$.live").value(true));

        String issued = mvc.perform(as(user, post("/api/ui/portal/api-keys")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"environment\":\"LIVE\"}")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.key", startsWith("mk_live_")))
                .andExpect(jsonPath("$.apiKey.environment").value("LIVE"))
                .andReturn().getResponse().getContentAsString();
        String keyId = parse(issued).at("/apiKey/id").asString();

        mvc.perform(as(user, get("/api/ui/portal/api-keys")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(keyId)) // newest first
                .andExpect(jsonPath("$[0].key").doesNotExist());

        mvc.perform(as(user, delete("/api/ui/portal/api-keys/{id}", keyId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revokedAt").isNotEmpty());
    }

    @Test
    void anotherMerchantsKeyIsNotFoundAndAdminsHaveNoPortalKeys() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        TestMerchant other = newMerchant("AGGREGATOR", "TEST");
        String shopUser = newUser(UserRole.MERCHANT, UUID.fromString(shop.id()));
        String otherUser = newUser(UserRole.MERCHANT, UUID.fromString(other.id()));
        String otherKeyId = parse(mvc.perform(as(otherUser, get("/api/ui/portal/api-keys")))
                .andReturn().getResponse().getContentAsString()).at("/0/id").asString();

        mvc.perform(as(shopUser, delete("/api/ui/portal/api-keys/{id}", otherKeyId)))
                .andExpect(status().isNotFound());
        mvc.perform(as(otherUser, get("/api/ui/portal/api-keys")))
                .andExpect(jsonPath("$[0].revokedAt").doesNotExist());
        mvc.perform(as(newUser(UserRole.ADMIN, null), get("/api/ui/portal/api-keys")))
                .andExpect(status().isForbidden());
        mvc.perform(as(shopUser, post("/api/ui/portal/api-keys")
                        .contentType(MediaType.APPLICATION_JSON).content("{}")))
                .andExpect(status().isBadRequest());
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private String newUser(UserRole role, UUID merchantId) {
        return users.create("uik-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role,
                merchantId).getId().toString();
    }
}
