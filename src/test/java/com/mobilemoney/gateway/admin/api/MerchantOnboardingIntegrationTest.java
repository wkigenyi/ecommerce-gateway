package com.mobilemoney.gateway.admin.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.merchant.ProviderCredentialService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;

class MerchantOnboardingIntegrationTest extends IntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ProviderCredentialService credentialService;

    @Test
    void adminApiRequiresAdminCredentials() throws Exception {
        mvc.perform(get("/api/admin/merchants")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/merchants").with(httpBasic(ADMIN_USER, "wrong-password")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/merchants").with(admin())).andExpect(status().isOk());
    }

    @Test
    void merchantApiRequiresApiKey() throws Exception {
        mvc.perform(get("/api/v1/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer mk_test_doesnotexist"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_API_KEY"));
    }

    @Test
    void onboardMerchantIssueKeyAuthenticateAndRevoke() throws Exception {
        String code = uniqueCode("shop");
        JsonNode created = createMerchant(code, "AGGREGATOR");
        String merchantId = created.at("/merchant/id").asString();
        assertThat(created.at("/webhookSecret").asString()).startsWith("whsec_");
        assertThat(created.at("/merchant/status").asString()).isEqualTo("ACTIVE");

        // Secret is stored encrypted, never in plaintext.
        String stored = jdbc.queryForObject("select webhook_secret_enc from merchants where id = ?::uuid",
                String.class, merchantId);
        assertThat(stored).doesNotContain(created.at("/webhookSecret").asString());

        JsonNode issued = issueKey(merchantId, "TEST");
        String key = issued.at("/key").asString();
        String keyId = issued.at("/apiKey/id").asString();
        assertThat(key).startsWith("mk_test_");
        assertThat(issued.at("/apiKey/keyPrefix").asString()).isEqualTo(key.substring(0, 12));

        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantCode").value(code))
                .andExpect(jsonPath("$.environment").value("TEST"))
                .andExpect(jsonPath("$.accountMode").value("AGGREGATOR"));

        // Listing keys never exposes the key itself.
        String list = mvc.perform(get("/api/admin/merchants/{id}/api-keys", merchantId).with(admin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(list).doesNotContain(key);

        mvc.perform(delete("/api/admin/merchants/{id}/api-keys/{keyId}", merchantId, keyId).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revokedAt").isNotEmpty());
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + key))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void suspendedMerchantIsRejected() throws Exception {
        String merchantId = createMerchant(uniqueCode("susp"), "AGGREGATOR").at("/merchant/id").asString();
        String key = issueApiKey(merchantId, "LIVE");

        mvc.perform(patch("/api/admin/merchants/{id}", merchantId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"SUSPENDED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUSPENDED"));

        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + key))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MERCHANT_SUSPENDED"));
    }

    @Test
    void directModeCredentialsAreEncryptedAndNeverReturned() throws Exception {
        String merchantId = createMerchant(uniqueCode("direct"), "DIRECT").at("/merchant/id").asString();

        String body = """
                {"values": {"subscriptionKey": "sub-123", "apiUser": "user-456", "apiKey": "very-secret-789"}}
                """;
        mvc.perform(put("/api/admin/merchants/{id}/credentials/MTN", merchantId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("MTN"));

        String list = mvc.perform(get("/api/admin/merchants/{id}/credentials", merchantId).with(admin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(list).contains("MTN").doesNotContain("very-secret-789");

        String stored = jdbc.queryForObject(
                "select credentials_enc from merchant_provider_credentials where merchant_id = ?::uuid",
                String.class, merchantId);
        assertThat(stored).doesNotContain("very-secret-789").doesNotContain("user-456");

        ProviderCredentials resolved = credentialService.resolve(UUID.fromString(merchantId), ProviderCode.MTN)
                .orElseThrow();
        assertThat(resolved).isEqualTo(new ProviderCredentials.Mtn("sub-123", "user-456", "very-secret-789"));

        // Incomplete credentials are rejected.
        mvc.perform(put("/api/admin/merchants/{id}/credentials/AIRTEL", merchantId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"values\": {\"clientId\": \"abc\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void validatesMerchantInput() throws Exception {
        String code = uniqueCode("dup");
        createMerchant(code, "AGGREGATOR");
        mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"name\":\"Again\",\"contactEmail\":\"a@shop.example\",\"contactPhone\":\"0772000001\"}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"Bad Code!\",\"name\":\"X\",\"contactEmail\":\"a@shop.example\",\"contactPhone\":\"0772000001\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + uniqueCode("noname") + "\",\"contactEmail\":\"a@shop.example\",\"contactPhone\":\"0772000001\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.name").exists());
        mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + uniqueCode("hook") + "\",\"name\":\"X\",\"webhookUrl\":\"ftp://x\",\"contactEmail\":\"a@shop.example\",\"contactPhone\":\"0772000001\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void merchantPortalUserCannotUseAdminApi() throws Exception {
        String merchantId = createMerchant(uniqueCode("portal"), "AGGREGATOR").at("/merchant/id").asString();
        String username = uniqueCode("user");
        mvc.perform(post("/api/admin/users").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","password":"portal-password-1","role":"MERCHANT","merchantId":"%s"}
                                """.formatted(username, merchantId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("MERCHANT"));

        mvc.perform(get("/api/admin/merchants").with(httpBasic(username, "portal-password-1")))
                .andExpect(status().isForbidden());
    }

    @Test
    void listFiltersBySearchStatusAndAccountMode() throws Exception {
        // A unique token keeps other tests' merchants out of the results.
        String token = UUID.randomUUID().toString().substring(0, 8);
        String aggregator = createMerchant("flt-" + token + "-agg", "AGGREGATOR").at("/merchant/id").asString();
        String direct = createMerchant("flt-" + token + "-dir", "DIRECT").at("/merchant/id").asString();
        mvc.perform(patch("/api/admin/merchants/{id}", direct).with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"SUSPENDED\"}"))
                .andExpect(status().isOk());

        // q matches part of the code, any case.
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", "FLT-" + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(2));
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", token).param("accountMode", "DIRECT"))
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(direct));
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", token).param("status", "ACTIVE"))
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(aggregator));
        // "_" and "%" are literal, not wildcards.
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", "flt_" + token))
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    void contactDetailsAreRequiredAndCanBeChangedButNotCleared() throws Exception {
        String start = "{\"code\":\"" + uniqueCode("contact") + "\",\"name\":\"X\"";
        create(start + "}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.contactEmail").exists())
                .andExpect(jsonPath("$.fields.contactPhone").exists());
        create(start + ",\"contactEmail\":\"nope\",\"contactPhone\":\"0772000001\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.contactEmail").exists());
        create(start + ",\"contactEmail\":\"a@shop.example\",\"contactPhone\":\"12345\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.contactPhone").exists());

        JsonNode merchant = createMerchant(uniqueCode("contact"), "AGGREGATOR").at("/merchant");
        assertThat(merchant.at("/contactEmail").asString()).isEqualTo("owner@shop.example");
        assertThat(merchant.at("/contactPhone").asString()).isEqualTo("256772000001");
        String id = merchant.at("/id").asString();
        update(id, "{\"contactEmail\":\" \"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.contactEmail").exists());
        update(id, "{\"contactPhone\":\"+256 701 000 002\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.contactPhone").value("256701000002"))
                .andExpect(jsonPath("$.contactEmail").value("owner@shop.example"));
    }

    @Test
    void theFirstKeyIsATestKeyAndLiveKeysWaitForApproval() throws Exception {
        JsonNode created = createMerchant(uniqueCode("golive"), "AGGREGATOR");
        String id = created.at("/merchant/id").asString();
        String testKey = created.at("/testKey/key").asString();
        assertThat(testKey).startsWith("mk_test_");
        assertThat(created.at("/testKey/apiKey/environment").asString()).isEqualTo("TEST");
        assertThat(created.at("/merchant/live").asBoolean()).isFalse();
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + testKey)).andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("TEST"));

        mvc.perform(post("/api/admin/merchants/{id}/api-keys", id).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"environment\":\"LIVE\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("LIVE_NOT_APPROVED"));
        assertThat(keys(id)).isEqualTo(1);

        String approved = goLive(id).andExpect(status().isOk())
                .andExpect(jsonPath("$.live").value(true))
                .andExpect(jsonPath("$.liveApprovedBy").value(ADMIN_USER))
                .andReturn().getResponse().getContentAsString();
        // Again: nothing changes.
        goLive(id).andExpect(jsonPath("$.liveApprovedAt").value(
                org.hamcrest.Matchers.startsWith(parse(approved).at("/liveApprovedAt").asString().substring(0, 23))));
        assertThat(issueKey(id, "LIVE").at("/key").asString()).startsWith("mk_live_");
    }

    @Test
    void everyNoticeNamesTheEnvironmentAndNoneHoldsAKey() throws Exception {
        JsonNode created = createMerchant(uniqueCode("notice"), "AGGREGATOR");
        String id = created.at("/merchant/id").asString();
        assertThat(notices(id, "MERCHANT_WELCOME")).hasSize(2).allSatisfy(n -> assertThat(n).contains("TEST mode"));
        assertThat(notices(id, "API_KEY_CREATED")).isEmpty(); // the welcome message covers the first key
        String testKey = issueKey(id, "TEST").at("/key").asString();
        goLive(id);
        goLive(id);
        assertThat(notices(id, "MERCHANT_LIVE")).hasSize(2).allSatisfy(n -> assertThat(n).contains("LIVE"));
        JsonNode live = issueKey(id, "LIVE");
        assertThat(notices(id, "API_KEY_CREATED")).hasSize(4)
                .filteredOn(n -> n.contains("LIVE API key")).hasSize(2)
                .allSatisfy(n -> assertThat(n).contains(live.at("/apiKey/keyPrefix").asString()));
        for (int i = 0; i < 2; i++) { // revoking twice tells them once
            mvc.perform(delete("/api/admin/merchants/{id}/api-keys/{key}", id, live.at("/apiKey/id").asString())
                    .with(admin())).andExpect(status().isOk());
        }
        assertThat(notices(id, "API_KEY_REVOKED")).hasSize(2).allSatisfy(n -> assertThat(n).contains("LIVE API key"));

        assertThat(jdbc.queryForList("select body || coalesce(subject, '') from notifications where merchant_id = ?::uuid",
                String.class, id)).hasSize(10).noneMatch(b -> b.contains(testKey)
                || b.contains(live.at("/key").asString()) || b.contains(created.at("/testKey/key").asString())
                || b.contains(created.at("/webhookSecret").asString()));
        assertThat(jdbc.queryForList("select distinct recipient from notifications where merchant_id = ?::uuid",
                String.class, id)).containsExactlyInAnyOrder("owner@shop.example", "256772000001");
        assertThat(jdbc.queryForObject("select max(length(body)) from notifications where merchant_id = ?::uuid "
                + "and channel = 'SMS'", Integer.class, id)).isLessThanOrEqualTo(160);
    }

    @Test
    void aMerchantFromBeforeContactsWereRequiredKeepsWorkingButNeedsThemToGoLive() throws Exception {
        String token = UUID.randomUUID().toString().substring(0, 8);
        JsonNode created = createMerchant("old-" + token, "AGGREGATOR");
        String id = created.at("/merchant/id").asString();
        jdbc.update("update merchants set contact_email = null, contact_phone = null where id = ?::uuid", id);

        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + created.at("/testKey/key").asString()))
                .andExpect(status().isOk());
        issueKey(id, "TEST");
        update(id, "{\"name\":\"Renamed\"}").andExpect(status().isOk());
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", token).param("contactMissing", "true"))
                .andExpect(jsonPath("$.totalItems").value(1));
        goLive(id).andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.contactEmail").exists());

        update(id, "{\"contactEmail\":\"a@shop.example\",\"contactPhone\":\"0772000001\"}").andExpect(status().isOk());
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", token).param("contactMissing", "true"))
                .andExpect(jsonPath("$.totalItems").value(0));
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", token).param("live", "true"))
                .andExpect(jsonPath("$.totalItems").value(0));
        goLive(id).andExpect(status().isOk());
        mvc.perform(get("/api/admin/merchants").with(admin()).param("q", token).param("live", "true"))
                .andExpect(jsonPath("$.totalItems").value(1));
    }

    private ResultActions create(String body) throws Exception {
        return mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions update(String id, String body) throws Exception {
        return mvc.perform(patch("/api/admin/merchants/{id}", id).with(admin())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions goLive(String id) throws Exception {
        return mvc.perform(post("/api/admin/merchants/{id}/go-live", id).with(admin()));
    }

    private int keys(String merchantId) {
        return jdbc.queryForObject("select count(*) from merchant_api_keys where merchant_id = ?::uuid", Integer.class,
                merchantId);
    }

    /** The email and SMS bodies queued for one purpose. */
    private List<String> notices(String merchantId, String purpose) {
        return jdbc.queryForList("select body from notifications where merchant_id = ?::uuid and purpose = ?",
                String.class, merchantId, purpose);
    }

    private JsonNode createMerchant(String code, String mode) throws Exception {
        String body = """
                {"code":"%s","name":"Test %s","accountMode":"%s","webhookUrl":"https://merchant.example/hooks",
                 "contactEmail":"owner@shop.example","contactPhone":"0772 000 001"}
                """.formatted(code, code, mode);
        String res = mvc.perform(post("/api/admin/merchants").with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return parse(res);
    }

    private JsonNode issueKey(String merchantId, String env) throws Exception {
        String res = mvc.perform(post("/api/admin/merchants/{id}/api-keys", merchantId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"environment\":\"" + env + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return parse(res);
    }
}
