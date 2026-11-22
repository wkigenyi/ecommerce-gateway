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

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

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
        String key = issueKey(merchantId, "LIVE").at("/key").asString();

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
                        .content("{\"code\":\"" + code + "\",\"name\":\"Again\"}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"Bad Code!\",\"name\":\"X\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + uniqueCode("noname") + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.name").exists());
        mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + uniqueCode("hook") + "\",\"name\":\"X\",\"webhookUrl\":\"ftp://x\"}"))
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

    private JsonNode createMerchant(String code, String mode) throws Exception {
        String body = """
                {"code":"%s","name":"Test %s","accountMode":"%s","webhookUrl":"https://merchant.example/hooks"}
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
