package com.mobilemoney.gateway.ui.api;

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

class UiOverviewIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";

    @Autowired
    UserService users;

    @Test
    void adminOverviewHasEveryStatusAndTheCounters() throws Exception {
        String admin = newUser(UserRole.ADMIN, null);
        mvc.perform(as(admin, get("/api/ui/admin/overview")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zone").value("Africa/Kampala"))
                .andExpect(jsonPath("$.totals.length()").value(5))
                .andExpect(jsonPath("$.totals[0].status").value("CREATED"))
                .andExpect(jsonPath("$.merchantCount").isNumber())
                .andExpect(jsonPath("$.pendingWebhooks").isNumber())
                .andExpect(jsonPath("$.deadWebhooks").isNumber())
                .andExpect(jsonPath("$.reconciliationIssues").isNumber());
    }

    @Test
    void portalOverviewCountsOnlyTheUsersMerchant() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        TestMerchant other = newMerchant("AGGREGATOR", "TEST");
        String shopUser = newUser(UserRole.MERCHANT, UUID.fromString(shop.id()));
        pay(other, "0772123456");
        pay(other, "0772123457");
        pay(shop, "0772123458");

        mvc.perform(as(shopUser, get("/api/ui/portal/overview")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantName").value("Merchant " + shop.code()))
                .andExpect(jsonPath("$.accountMode").value("AGGREGATOR"))
                .andExpect(jsonPath("$.totals.length()").value(5))
                // One payment in some status for this merchant, none of the other merchant's two.
                .andExpect(jsonPath("$.totals[?(@.count > 0)].count").value(1))
                .andExpect(jsonPath("$.accounts").isArray())
                .andExpect(jsonPath("$.balances").doesNotExist())
                .andExpect(jsonPath("$.deadWebhooks").value(0));
        // Test payments can be kept apart from live ones.
        mvc.perform(as(shopUser, get("/api/ui/portal/overview").param("environment", "TEST")))
                .andExpect(jsonPath("$.totals[?(@.count > 0)].count").value(1));
        mvc.perform(as(shopUser, get("/api/ui/portal/overview").param("environment", "LIVE")))
                .andExpect(jsonPath("$.totals.length()").value(5))
                .andExpect(jsonPath("$.totals[?(@.count > 0)]").isEmpty());
        mvc.perform(as(shopUser, get("/api/ui/admin/overview"))).andExpect(status().isForbidden());
    }

    private void pay(TestMerchant m, String msisdn) throws Exception {
        mvc.perform(post("/api/v1/payments").header("Authorization", m.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 2000, "msisdn": "%s", "merchantReference": "%s"}
                                """.formatted(msisdn, uniqueCode("ov"))))
                .andExpect(status().isAccepted());
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private String newUser(UserRole role, UUID merchantId) {
        return users.create("uio-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role,
                merchantId).getId().toString();
    }
}
