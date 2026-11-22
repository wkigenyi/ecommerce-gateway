package com.mobilemoney.gateway.ui.api;

import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class UiPaymentsIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";

    @Autowired
    UserService users;

    private TestMerchant shop;
    private TestMerchant other;
    private String adminId;
    private String shopUserId;
    private String shopRef;
    private String otherRef;

    @BeforeEach
    void setUp() throws Exception {
        shop = newMerchant("AGGREGATOR", "TEST");
        other = newMerchant("AGGREGATOR", "TEST");
        shopRef = uniqueCode("shop-order");
        otherRef = uniqueCode("other-order");
        pay(shop, shopRef, "0772123456");
        pay(other, otherRef, "0772123457");
        adminId = newUser(UserRole.ADMIN, null).getId().toString();
        shopUserId = newUser(UserRole.MERCHANT, UUID.fromString(shop.id())).getId().toString();
    }

    @Test
    void adminListsAllMerchantsAndFilters() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/payments").param("size", "100")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(100))
                .andExpect(jsonPath("$.items[*].merchantReference", hasItem(shopRef)))
                .andExpect(jsonPath("$.items[*].merchantReference", hasItem(otherRef)));

        mvc.perform(as(adminId, get("/api/ui/admin/payments").param("merchantId", other.id())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].merchantReference").value(otherRef))
                .andExpect(jsonPath("$.items[0].merchantCode").value(other.code()))
                .andExpect(jsonPath("$.items[0].environment").value("TEST"))
                .andExpect(jsonPath("$.items[0].simulated").value(true));

        mvc.perform(as(adminId, get("/api/ui/admin/payments").param("q", shopRef)))
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].merchantReference").value(shopRef));
    }

    @Test
    void phoneNumbersAreMaskedButSearchable() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/payments").param("merchantId", shop.id())))
                .andExpect(jsonPath("$.items[0].msisdn").value("256772***456"));
        mvc.perform(as(adminId, get("/api/ui/admin/payments")
                        .param("merchantId", shop.id()).param("q", "0772123456")))
                .andExpect(jsonPath("$.totalItems").value(1));
    }

    @Test
    void portalIsScopedToTheUsersMerchant() throws Exception {
        mvc.perform(as(shopUserId, get("/api/ui/portal/payments").param("size", "100")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].merchantId", everyItem(is(shop.id()))))
                .andExpect(jsonPath("$.items[*].merchantReference", hasItem(shopRef)));
        // A merchantId in the query is ignored; another merchant's reference finds nothing.
        mvc.perform(as(shopUserId, get("/api/ui/portal/payments")
                        .param("merchantId", other.id()).param("q", otherRef)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(0));
        mvc.perform(as(shopUserId, get("/api/ui/portal/payments").param("size", "100")))
                .andExpect(jsonPath("$.items[*].merchantReference", not(hasItem(otherRef))));
    }

    @Test
    void eachAreaNeedsItsRole() throws Exception {
        mvc.perform(as(shopUserId, get("/api/ui/admin/payments"))).andExpect(status().isForbidden());
        mvc.perform(as(shopUserId, get("/api/ui/admin/merchants/options"))).andExpect(status().isForbidden());
        mvc.perform(as(adminId, get("/api/ui/portal/payments"))).andExpect(status().isForbidden());
        // The client token alone (no acting user) opens neither area.
        mvc.perform(get("/api/ui/admin/payments").header("Authorization", UI_TOKEN))
                .andExpect(status().isForbidden());
    }

    @Test
    void theActingUserMustBeKnownAndEnabled() throws Exception {
        mvc.perform(as(UUID.randomUUID().toString(), get("/api/ui/admin/payments")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UI_USER_INVALID"));
        mvc.perform(as("not-a-uuid", get("/api/ui/admin/payments")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UI_USER_INVALID"));

        AppUser disabled = newUser(UserRole.ADMIN, null);
        users.setEnabled(disabled.getId(), false);
        mvc.perform(as(disabled.getId().toString(), get("/api/ui/admin/payments")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UI_USER_INVALID"));

        // Without the client token the user header counts for nothing.
        mvc.perform(get("/api/ui/admin/payments").header("X-UI-User", adminId))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void pageSizeIsCapped() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/payments").param("size", "5000").param("page", "-2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(UiPaymentsController.MAX_SIZE))
                .andExpect(jsonPath("$.page").value(0));
    }

    @Test
    void rejectsUnknownFilterValues() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/payments").param("status", "BOGUS")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void listsMerchantOptionsForAdmins() throws Exception {
        mvc.perform(as(adminId, get("/api/ui/admin/merchants/options")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].code", hasItem(shop.code())))
                .andExpect(jsonPath("$[*].code", hasItem(other.code())));
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private AppUser newUser(UserRole role, UUID merchantId) {
        return users.create("uip-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role,
                merchantId);
    }

    private void pay(TestMerchant m, String reference, String msisdn) throws Exception {
        mvc.perform(post("/api/v1/payments").header("Authorization", m.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 5000, "msisdn": "%s", "merchantReference": "%s", "description": "UI test"}
                                """.formatted(msisdn, reference)))
                .andExpect(status().isAccepted());
    }
}
