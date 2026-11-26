package com.mobilemoney.gateway.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;

class PlatformSettingsIntegrationTest extends IntegrationTest {

    @Autowired
    PlatformSettings settings;

    @Autowired
    JdbcTemplate jdbc;

    /** Settings are platform-wide: leave none behind for the other tests. */
    @AfterEach
    void backToDefaults() {
        jdbc.update("delete from platform_settings");
        settings.refresh();
    }

    @Test
    void listsWhatAdminsMayChangeAndShowsTheRestReadOnly() throws Exception {
        String body = mvc.perform(get("/api/admin/settings").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settings.length()").value(PlatformSetting.values().length))
                .andReturn().getResponse().getContentAsString();
        JsonNode json = parse(body);

        JsonNode max = setting(json, "payments.max-amount");
        assertThat(max.at("/value").asLong()).isEqualTo(5_000_000);
        assertThat(max.at("/environmentDefault").asLong()).isEqualTo(5_000_000);
        assertThat(max.at("/overridden").asBoolean()).isFalse();
        assertThat(max.at("/unit").asString()).isEqualTo("UGX");
        assertThat(max.at("/envVar").asString()).isEqualTo("PAYMENT_MAX_AMOUNT");
        assertThat(setting(json, "checkout.default-expiry").at("/value").asLong()).isEqualTo(900);

        // Secrets: only whether they are set, never the value.
        JsonNode adminPassword = environment(json, "ADMIN_PASSWORD");
        assertThat(adminPassword.at("/secret").asBoolean()).isTrue();
        assertThat(adminPassword.at("/set").asBoolean()).isTrue();
        assertThat(adminPassword.has("value")).isFalse();
        assertThat(body).doesNotContain(ADMIN_PASSWORD).doesNotContain("test-scrape-token");
        // Not secret: shown.
        assertThat(environment(json, "PUBLIC_BASE_URL").at("/value").asString()).startsWith("http");
    }

    @Test
    void aChangeAppliesAtOnceAndIsRecorded() throws Exception {
        TestMerchant merchant = newMerchant("AGGREGATOR", "TEST");
        createSession(merchant, 4000).andExpect(status().isCreated());

        set("payments.max-amount", 3000)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(3000))
                .andExpect(jsonPath("$.environmentDefault").value(5_000_000))
                .andExpect(jsonPath("$.overridden").value(true))
                .andExpect(jsonPath("$.updatedBy").value(ADMIN_USER));
        createSession(merchant, 4000)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));

        mvc.perform(delete("/api/admin/settings/{key}", "payments.max-amount").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(5_000_000))
                .andExpect(jsonPath("$.overridden").value(false));
        createSession(merchant, 4000).andExpect(status().isCreated());

        JsonNode changes = parse(mvc.perform(get("/api/admin/settings/changes")
                        .param("key", "payments.max-amount").with(admin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(changes.size()).isEqualTo(2);
        // Newest first: the reset, then the change.
        assertThat(changes.get(0).has("newValue")).isFalse();
        assertThat(changes.get(0).at("/oldValue").asLong()).isEqualTo(3000);
        assertThat(changes.get(1).at("/newValue").asLong()).isEqualTo(3000);
        assertThat(changes.get(1).has("oldValue")).isFalse();
        assertThat(changes.get(1).at("/defaultValue").asLong()).isEqualTo(5_000_000);
        assertThat(changes.get(1).at("/changedBy").asString()).isEqualTo(ADMIN_USER);
    }

    @Test
    void checkoutDefaultsComeFromTheSettings() throws Exception {
        set("checkout.max-attempts", 2).andExpect(status().isOk());
        set("checkout.default-expiry", 120).andExpect(status().isOk());

        JsonNode session = parse(createSession(newMerchant("AGGREGATOR", "TEST"), 2000)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.attemptsRemaining").value(2))
                .andReturn().getResponse().getContentAsString());
        long seconds = java.time.Duration.between(java.time.Instant.parse(session.at("/createdAt").asString()),
                java.time.Instant.parse(session.at("/expiresAt").asString())).toSeconds();
        assertThat(seconds).isEqualTo(120);
    }

    @Test
    void refusesValuesOutOfBoundsOrOutOfOrder() throws Exception {
        set("checkout.max-attempts", 0)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.value").exists());
        set("cards.pending-timeout", 60).andExpect(status().isBadRequest());

        // The smallest payment can't be above the largest, whichever side moves.
        set("payments.min-amount", 6_000_000)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        set("cards.max-amount", 1000).andExpect(status().isOk());
        set("cards.min-amount", 2000).andExpect(status().isBadRequest());
        set("cards.min-amount", 1000).andExpect(status().isOk());
        // Putting the max back to its default (5,000,000) is fine; lowering it below the min is not.
        set("cards.max-amount", 999).andExpect(status().isBadRequest());

        set("no.such-setting", 1).andExpect(status().isNotFound());
        mvc.perform(put("/api/admin/settings/{key}", "checkout.max-attempts").with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.value").exists());

        assertThat(jdbc.queryForObject("select count(*) from platform_settings where key in "
                + "('checkout.max-attempts', 'payments.min-amount', 'cards.pending-timeout')", Integer.class))
                .isZero();
    }

    @Test
    void settingTheSameValueAgainChangesNothing() throws Exception {
        set("checkout.max-attempts", 3).andExpect(status().isOk());
        set("checkout.max-attempts", 3).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from platform_setting_changes where key = "
                + "'checkout.max-attempts' and new_value = 3", Integer.class)).isEqualTo(1);
    }

    @Test
    void onlyAdminsSeeOrChangeSettings() throws Exception {
        TestMerchant merchant = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(get("/api/admin/settings").header("Authorization", merchant.bearer()))
                .andExpect(status().is4xxClientError());
        mvc.perform(get("/api/admin/settings")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/admin/settings/{key}", "checkout.max-attempts")
                        .header("Authorization", merchant.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\": 20}"))
                .andExpect(status().is4xxClientError());
        assertThat(settings.checkoutMaxAttempts()).isEqualTo(5);
    }

    private ResultActions set(String key, long value) throws Exception {
        return mvc.perform(put("/api/admin/settings/{key}", key).with(admin())
                .contentType(MediaType.APPLICATION_JSON).content("{\"value\": " + value + "}"));
    }

    private ResultActions createSession(TestMerchant merchant, long amount) throws Exception {
        return mvc.perform(post("/api/v1/checkout-sessions").header("Authorization", merchant.bearer())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + ", \"merchantReference\": \"set-" + UUID.randomUUID() + "\"}"));
    }

    private static JsonNode setting(JsonNode json, String key) {
        for (JsonNode s : json.at("/settings")) {
            if (s.at("/key").asString().equals(key)) {
                return s;
            }
        }
        throw new AssertionError("No setting " + key);
    }

    private static JsonNode environment(JsonNode json, String envVar) {
        for (JsonNode e : json.at("/environment")) {
            if (envVar.equals(e.at("/envVar").asString())) {
                return e;
            }
        }
        throw new AssertionError("No environment entry " + envVar);
    }
}
