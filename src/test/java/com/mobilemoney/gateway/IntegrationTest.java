package com.mobilemoney.gateway;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Base class: full application against a Testcontainers Postgres (shared across test classes). */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureMetrics // real Prometheus registry, as in production (tests disable exporters by default)
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
public abstract class IntegrationTest {

    protected static final String ADMIN_USER = "admin";
    protected static final String ADMIN_PASSWORD = "test-admin-pass";

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected JsonMapper json;

    protected static RequestPostProcessor admin() {
        return httpBasic(ADMIN_USER, ADMIN_PASSWORD);
    }

    protected static String uniqueCode(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    protected JsonNode parse(String body) {
        return json.readTree(body);
    }

    /** A merchant created through the admin API, with an API key of the environment asked for (LIVE: approved first). */
    protected record TestMerchant(String id, String code, String apiKey, String webhookSecret) {
        public String bearer() {
            return "Bearer " + apiKey;
        }
    }

    protected TestMerchant newMerchant(String accountMode, String environment) throws Exception {
        return newMerchant(accountMode, environment, null);
    }

    /** {@code webhookUrl} may be null for a merchant without webhooks. */
    protected TestMerchant newMerchant(String accountMode, String environment, String webhookUrl) throws Exception {
        String code = uniqueCode("m");
        String created = mvc.perform(post("/api/admin/merchants").with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"%s","name":"Merchant %s","accountMode":"%s","contactEmail":"owner@shop.example",
                                 "contactPhone":"0772000001"%s}
                                """.formatted(code, code, accountMode,
                                webhookUrl == null ? "" : ",\"webhookUrl\":\"" + webhookUrl + "\"")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = parse(created).at("/merchant/id").asString();
        String key = "TEST".equals(environment) ? parse(created).at("/testKey/key").asString()
                : issueApiKey(id, environment);
        return new TestMerchant(id, code, key,
                parse(created).at("/webhookSecret").asString());
    }

    /** Another key; a LIVE one needs the merchant approved for live, so that is done first. */
    protected String issueApiKey(String merchantId, String environment) throws Exception {
        if ("LIVE".equals(environment)) {
            mvc.perform(post("/api/admin/merchants/{id}/go-live", merchantId).with(admin())).andExpect(status().isOk());
        }
        String issued = mvc.perform(post("/api/admin/merchants/{id}/api-keys", merchantId).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environment\":\"" + environment + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return parse(issued).at("/key").asString();
    }
}
