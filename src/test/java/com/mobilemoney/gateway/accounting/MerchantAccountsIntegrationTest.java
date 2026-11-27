package com.mobilemoney.gateway.accounting;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** Queueing of merchant accounts and the admin view, with Fineract disabled (the test profile). */
class MerchantAccountsIntegrationTest extends IntegrationTest {

    @Autowired
    UserService users;

    @Test
    void aNewMerchantQueuesTheAccountForItsMode() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");

        mvc.perform(get("/api/admin/merchants/{id}/accounting", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fineractEnabled").value(false))
                .andExpect(jsonPath("$.setupReady").value(false))
                .andExpect(jsonPath("$.accounts.length()").value(1))
                .andExpect(jsonPath("$.accounts[0].product").value("MERCHANT_BILLING"))
                .andExpect(jsonPath("$.accounts[0].mode").value("DIRECT"))
                .andExpect(jsonPath("$.accounts[0].status").value("PENDING"))
                .andExpect(jsonPath("$.accounts[0].nextAttemptAt").isNotEmpty())
                .andExpect(jsonPath("$.accounts[0].accountNo").doesNotExist());
    }

    @Test
    void switchingModeAddsTheOtherAccountOnce() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        for (String mode : new String[] {"DIRECT", "AGGREGATOR", "DIRECT"}) {
            mvc.perform(patch("/api/admin/merchants/{id}", shop.id()).with(admin())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"accountMode\":\"" + mode + "\"}"))
                    .andExpect(status().isOk());
        }
        // Saving other fields with the same mode queues nothing either.
        mvc.perform(patch("/api/admin/merchants/{id}", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"accountMode\":\"DIRECT\",\"name\":\"Renamed\"}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/admin/merchants/{id}/accounting", shop.id()).with(admin()))
                .andExpect(jsonPath("$.accounts[*].product",
                        containsInAnyOrder("MERCHANT_SETTLEMENT", "MERCHANT_BILLING")));
    }

    @Test
    void turningCardsOnQueuesTheCardAndSettlementAccountsOnce() throws Exception {
        // DIRECT: card money is still aggregated, so it needs a settlement account to be released to.
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        for (String on : new String[] {"true", "false", "true"}) {
            mvc.perform(patch("/api/admin/merchants/{id}", shop.id()).with(admin())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":" + on + "}"))
                    .andExpect(status().isOk());
        }

        mvc.perform(get("/api/admin/merchants/{id}/accounting", shop.id()).with(admin()))
                .andExpect(jsonPath("$.accounts.length()").value(3))
                .andExpect(jsonPath("$.accounts[*].product",
                        containsInAnyOrder("MERCHANT_BILLING", "MERCHANT_CARD", "MERCHANT_SETTLEMENT")))
                .andExpect(jsonPath("$.accounts[?(@.product == 'MERCHANT_CARD')].mode").value("AGGREGATOR"));
    }

    @Test
    void servedToTheWebUiForAdminsOnly() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        String adminId = users.create("acc-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.ADMIN, null).getId().toString();
        String merchantUserId = users.create("acc-" + UUID.randomUUID().toString().substring(0, 8),
                "correct-password", UserRole.MERCHANT, UUID.fromString(shop.id())).getId().toString();

        mvc.perform(get("/api/ui/admin/merchants/{id}/accounting", shop.id())
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", adminId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts[0].product").value("MERCHANT_SETTLEMENT"));
        mvc.perform(get("/api/ui/admin/merchants/{id}/accounting", shop.id())
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", merchantUserId))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownMerchantIsNotFound() throws Exception {
        mvc.perform(get("/api/admin/merchants/{id}/accounting", UUID.randomUUID()).with(admin()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/admin/merchants/{id}/accounting/retry", UUID.randomUUID()).with(admin()))
                .andExpect(status().isNotFound());
    }
}
