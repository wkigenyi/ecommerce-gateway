package com.mobilemoney.gateway.ui.api;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class UiSessionIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";
    private static final String PASSWORD = "correct-password";

    @Autowired
    UserService users;

    @Test
    void requiresTheUiClientToken() throws Exception {
        String username = newUser(UserRole.ADMIN, null);
        mvc.perform(post("/api/ui/session").contentType(MediaType.APPLICATION_JSON).content(body(username, PASSWORD)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(post("/api/ui/session").header("Authorization", "Bearer wrong-token")
                        .contentType(MediaType.APPLICATION_JSON).content(body(username, PASSWORD)))
                .andExpect(status().isUnauthorized());
        // The UI token opens nothing else.
        mvc.perform(post("/api/admin/users").header("Authorization", UI_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void signsInAnAdmin() throws Exception {
        String username = newUser(UserRole.ADMIN, null);
        signIn(username, PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(username))
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.merchant").doesNotExist())
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(cookie().doesNotExist("JSESSIONID"));
    }

    @Test
    void signsInAMerchantUserWithTheirMerchant() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        String username = newUser(UserRole.MERCHANT, UUID.fromString(shop.id()));
        signIn(username, PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("MERCHANT"))
                .andExpect(jsonPath("$.merchant.id").value(shop.id()))
                .andExpect(jsonPath("$.merchant.code").value(shop.code()))
                .andExpect(jsonPath("$.merchant.status").value("ACTIVE"));

        mvc.perform(patch("/api/admin/merchants/{id}", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"SUSPENDED\"}"))
                .andExpect(status().isOk());
        // Users of a suspended merchant still sign in; the UI shows the suspension.
        signIn(username, PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchant.status").value("SUSPENDED"));
    }

    @Test
    void refusesBadCredentialsAndDisabledUsersAlike() throws Exception {
        String username = newUser(UserRole.ADMIN, null);
        signIn(username, "wrong-password")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
        signIn("no-such-" + username, PASSWORD)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        AppUser disabled = users.create("off-" + username, PASSWORD, UserRole.ADMIN, null);
        users.setEnabled(disabled.getId(), false);
        signIn(disabled.getUsername(), PASSWORD)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void rejectsAnEmptyBody() throws Exception {
        mvc.perform(post("/api/ui/session").header("Authorization", UI_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"\",\"password\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void failuresShareTheLockoutWithTheDashboardLogin() throws Exception {
        String username = newUser(UserRole.ADMIN, null);
        for (int i = 0; i < 5; i++) {
            signIn(username, "wrong-password").andExpect(status().isUnauthorized());
        }
        // Locked: the right password is refused here and on the form login.
        signIn(username, PASSWORD).andExpect(status().isUnauthorized());
        mvc.perform(formLogin("/login").user(username).password(PASSWORD))
                .andExpect(redirectedUrl("/login?error"));
    }

    @Test
    void successResetsTheFailureCount() throws Exception {
        String username = newUser(UserRole.ADMIN, null);
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 4; i++) {
                signIn(username, "wrong-password");
            }
            signIn(username, PASSWORD).andExpect(status().isOk());
        }
    }

    private String newUser(UserRole role, UUID merchantId) {
        String username = "ui-" + UUID.randomUUID().toString().substring(0, 8);
        users.create(username, PASSWORD, role, merchantId);
        return username;
    }

    private ResultActions signIn(String username, String password) throws Exception {
        return mvc.perform(post("/api/ui/session").header("Authorization", UI_TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(body(username, password)));
    }

    private String body(String username, String password) {
        return json.writeValueAsString(new UiDtos.LoginRequest(username, password));
    }
}
