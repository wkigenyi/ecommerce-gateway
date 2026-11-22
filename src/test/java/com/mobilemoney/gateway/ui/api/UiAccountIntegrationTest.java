package com.mobilemoney.gateway.ui.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class UiAccountIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";
    private static final String PASSWORD = "correct-password";

    @Autowired
    UserService users;

    @Test
    void anyUserChangesTheirOwnPassword() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        for (AppUser user : new AppUser[] {newUser(UserRole.ADMIN, null),
                newUser(UserRole.MERCHANT, UUID.fromString(shop.id()))}) {
            mvc.perform(change(user, PASSWORD, "brand-new-password")).andExpect(status().isNoContent());
            // The new password signs in; the old one no longer does.
            mvc.perform(signIn(user.getUsername(), "brand-new-password")).andExpect(status().isOk());
            mvc.perform(signIn(user.getUsername(), PASSWORD)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void refusesAWrongCurrentPasswordOrAShortNewOne() throws Exception {
        AppUser user = newUser(UserRole.ADMIN, null);
        mvc.perform(change(user, "not-my-password", "brand-new-password"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value("Current password is incorrect"));
        mvc.perform(change(user, PASSWORD, "short"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Password must be at least 10 characters"));
        mvc.perform(signIn(user.getUsername(), PASSWORD)).andExpect(status().isOk());
    }

    @Test
    void needsAnActingUser() throws Exception {
        mvc.perform(post("/api/ui/account/password").header("Authorization", UI_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"x\",\"newPassword\":\"brand-new-password\"}"))
                .andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder change(AppUser user, String current, String next) {
        return post("/api/ui/account/password").header("Authorization", UI_TOKEN)
                .header("X-UI-User", user.getId().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(new UiAccountController.ChangePasswordRequest(current, next)));
    }

    private MockHttpServletRequestBuilder signIn(String username, String password) {
        return post("/api/ui/session").header("Authorization", UI_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(new UiDtos.LoginRequest(username, password)));
    }

    private AppUser newUser(UserRole role, UUID merchantId) {
        return users.create("uia-" + UUID.randomUUID().toString().substring(0, 8), PASSWORD, role, merchantId);
    }
}
