package com.mobilemoney.gateway.ui.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

class UiUsersIntegrationTest extends IntegrationTest {

    private static final String UI_TOKEN = "Bearer test-ui-token";
    private static final String PASSWORD = "correct-password";

    @Autowired
    UserService users;

    @Test
    void listsAdminsFirstThenByUsername() throws Exception {
        String admin = newUser(UserRole.ADMIN, null).getId().toString();
        JsonNode list = parse(mvc.perform(as(admin, get("/api/ui/admin/users")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        List<String> keys = list.valueStream()
                .map(u -> u.get("role").asString() + "/" + u.get("username").asString())
                .toList();
        assertThat(keys).isSortedAccordingTo((a, b) -> {
            int role = rank(a) - rank(b);
            return role != 0 ? role : a.compareTo(b);
        });
    }

    @Test
    void adminCreatesAnotherAdminAndCanDisableThem() throws Exception {
        String admin = newUser(UserRole.ADMIN, null).getId().toString();
        String username = "uiu-new-" + UUID.randomUUID().toString().substring(0, 6);
        String created = mvc.perform(as(admin, post("/api/ui/admin/users").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\",\"role\":\"ADMIN\"}".formatted(username, PASSWORD))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andReturn().getResponse().getContentAsString();
        String id = parse(created).at("/id").asString();

        mvc.perform(as(admin, patch("/api/ui/admin/users/{id}", id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        // Disabled users can no longer act through the UI.
        mvc.perform(as(id, get("/api/ui/admin/users")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UI_USER_INVALID"));
    }

    @Test
    void nobodyCanDisableTheirOwnAccount() throws Exception {
        AppUser me = newUser(UserRole.ADMIN, null);
        mvc.perform(as(me.getId().toString(), patch("/api/ui/admin/users/{id}", me.getId())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        // Same rule on the Basic-auth admin API.
        mvc.perform(patch("/api/admin/users/{id}", me.getId()).with(httpBasic(me.getUsername(), PASSWORD))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isBadRequest());
        // Enabling yourself (a no-op) is fine.
        mvc.perform(as(me.getId().toString(), patch("/api/ui/admin/users/{id}", me.getId())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}")))
                .andExpect(status().isOk());
    }

    private static int rank(String key) {
        return key.startsWith("ADMIN/") ? 0 : 1;
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private AppUser newUser(UserRole role, UUID merchantId) {
        return users.create("uiu-" + UUID.randomUUID().toString().substring(0, 8), PASSWORD, role, merchantId);
    }
}
