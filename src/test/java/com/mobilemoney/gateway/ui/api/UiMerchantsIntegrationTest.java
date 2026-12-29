package com.mobilemoney.gateway.ui.api;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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

/** The admin merchant and user API, reached through the web UI chain (/api/ui/admin/**). */
class UiMerchantsIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";

    @Autowired
    UserService users;

    private String adminId;
    private String merchantUserId;

    @BeforeEach
    void setUp() throws Exception {
        adminId = newUser(UserRole.ADMIN, null);
        TestMerchant existing = newMerchant("AGGREGATOR", "TEST");
        merchantUserId = newUser(UserRole.MERCHANT, UUID.fromString(existing.id()));
    }

    @Test
    void adminManagesAMerchantThroughTheUiApi() throws Exception {
        String code = uniqueCode("ui");
        String created = mvc.perform(as(adminId, post("/api/ui/admin/merchants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"%s\",\"name\":\"UI Shop\",\"accountMode\":\"DIRECT\",\"contactEmail\":\"a@shop.example\",\"contactPhone\":\"0772000001\"}".formatted(code))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.merchant.code").value(code))
                .andExpect(jsonPath("$.webhookSecret").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String id = parse(created).at("/merchant/id").asString();

        mvc.perform(as(adminId, get("/api/ui/admin/merchants").param("size", "200")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].code", hasItem(code)));

        mvc.perform(as(adminId, patch("/api/ui/admin/merchants/{id}", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"SUSPENDED\",\"rateLimitPerMinute\":120}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUSPENDED"))
                .andExpect(jsonPath("$.rateLimitPerMinute").value(120));

        mvc.perform(as(adminId, post("/api/ui/admin/merchants/{id}/go-live", id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.live").value(true));
        mvc.perform(as(merchantUserId, post("/api/ui/admin/merchants/{id}/go-live", id)))
                .andExpect(status().isForbidden());

        String issued = mvc.perform(as(adminId, post("/api/ui/admin/merchants/{id}/api-keys", id)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"environment\":\"TEST\"}")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.key", startsWith("mk_test_")))
                .andReturn().getResponse().getContentAsString();
        String keyId = parse(issued).at("/apiKey/id").asString();
        mvc.perform(as(adminId, delete("/api/ui/admin/merchants/{id}/api-keys/{keyId}", id, keyId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revokedAt").isNotEmpty());

        mvc.perform(as(adminId, put("/api/ui/admin/merchants/{id}/credentials/AIRTEL", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"values\":{\"clientId\":\"c\",\"clientSecret\":\"s\"}}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("AIRTEL"));
        mvc.perform(as(adminId, get("/api/ui/admin/merchants/{id}/credentials", id)))
                .andExpect(jsonPath("$[0].provider").value("AIRTEL"))
                .andExpect(jsonPath("$[0].values").doesNotExist());
        mvc.perform(as(adminId, delete("/api/ui/admin/merchants/{id}/credentials/AIRTEL", id)))
                .andExpect(status().isNoContent());

        mvc.perform(as(adminId, post("/api/ui/admin/users").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"long-enough-pass\",\"role\":\"MERCHANT\",\"merchantId\":\"%s\"}"
                                .formatted(uniqueCode("portal"), id))))
                .andExpect(status().isCreated());
        mvc.perform(as(adminId, get("/api/ui/admin/users").param("merchantId", id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].role").value("MERCHANT"));

        mvc.perform(as(adminId, get("/api/ui/admin/merchants/{id}/balances", id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts").isArray());
        mvc.perform(as(adminId, post("/api/ui/admin/merchants/{id}/webhook-secret", id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookSecret").isNotEmpty());
    }

    @Test
    void platformDefaults() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/platform")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantApiPerMinute").isNumber())
                .andExpect(jsonPath("$.currency").value("UGX"))
                .andExpect(jsonPath("$.maxAmount").isNumber());
    }

    @Test
    void reconciliationReportAndRun() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/reconciliation/report").param("date", "2026-01-15")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.date").value("2026-01-15"))
                .andExpect(jsonPath("$.totals").isArray())
                .andExpect(jsonPath("$.overduePending").isArray())
                .andExpect(jsonPath("$.lateResults").isArray());
        mvc.perform(as(adminId, post("/api/ui/admin/reconciliation/run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checked").isNumber());
        mvc.perform(as(merchantUserId, post("/api/ui/admin/reconciliation/run")))
                .andExpect(status().isForbidden());
    }

    @Test
    void merchantUsersAndTheBareTokenAreRefused() throws Exception {
        mvc.perform(as(merchantUserId, get("/api/ui/admin/merchants"))).andExpect(status().isForbidden());
        mvc.perform(as(merchantUserId, get("/api/ui/admin/users"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/ui/admin/merchants").header("Authorization", UI_TOKEN))
                .andExpect(status().isForbidden());
        // The UI token does not open the Basic-auth admin API.
        mvc.perform(get("/api/admin/merchants").header("Authorization", UI_TOKEN).header("X-UI-User", adminId))
                .andExpect(status().isUnauthorized());
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private String newUser(UserRole role, UUID merchantId) {
        return users.create("uim-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role,
                merchantId).getId().toString();
    }
}
