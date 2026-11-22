package com.mobilemoney.gateway.accounting;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.accounting.fineract.FineractStubs;

/** The opening job with Fineract enabled, against a WireMock stand-in for Fineract. */
class MerchantAccountsJobIntegrationTest extends IntegrationTest {

    static final WireMockServer fineract = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        fineract.start();
    }

    @DynamicPropertySource
    static void fineractProperties(DynamicPropertyRegistry registry) {
        registry.add("gateway.fineract.enabled", () -> "true");
        registry.add("gateway.fineract.base-url", () -> fineract.baseUrl() + "/api/v1");
        registry.add("gateway.fineract.username", () -> "mifos");
        registry.add("gateway.fineract.password", () -> "password");
    }

    @AfterAll
    static void stop() {
        fineract.stop();
    }

    @Autowired
    MerchantAccountsJob job;

    @Autowired
    MerchantAccounts accounts;

    @Autowired
    FineractSetup setup;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void setUp() {
        fineract.resetAll();
        FineractStubs.alreadySetUp(fineract);
        setup.ensureSetUp();
        assertThat(setup.catalog()).isPresent();
    }

    @Test
    void opensAQueuedAccount() throws Exception {
        UUID merchant = onlyDue(newMerchant("AGGREGATOR", "TEST"));
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/settle-" + merchant)).willReturn(okJson(
                "{\"id\":9,\"accountNo\":\"000000009\",\"clientId\":7,\"status\":{\"id\":300,\"value\":\"Active\"}}")));

        assertThat(job.runOnce()).isEqualTo(1);

        var row = accounts.forMerchant(merchant).getFirst();
        assertThat(row.status()).isEqualTo(MerchantAccounts.Status.OPEN);
        assertThat(row.fineractClientId()).isEqualTo(7);
        assertThat(row.fineractAccountId()).isEqualTo(9);
        assertThat(row.fineractAccountNo()).isEqualTo("000000009");
        assertThat(row.openedAt()).isNotNull();
        assertThat(row.lastError()).isNull();
    }

    @Test
    void fineractDownIsRetriedLater() throws Exception {
        UUID merchant = onlyDue(newMerchant("AGGREGATOR", "TEST"));
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant))
                .willReturn(aResponse().withStatus(503)));

        assertThat(job.runOnce()).isZero();

        var row = accounts.forMerchant(merchant).getFirst();
        assertThat(row.status()).isEqualTo(MerchantAccounts.Status.PENDING);
        assertThat(row.attempts()).isEqualTo(1);
        assertThat(row.lastError()).contains("503");
        assertThat(row.nextAttemptAt()).isBetween(Instant.now().plus(Duration.ofSeconds(50)),
                Instant.now().plus(Duration.ofSeconds(70)));
    }

    @Test
    void refusedRequestsFailAfterThreeAttemptsAndCanBeRetried() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        UUID merchant = onlyDue(shop);
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(aResponse()
                .withStatus(403).withHeader("Content-Type", "application/json")
                .withBody("{\"developerMessage\":\"Request was understood but caused a domain rule violation.\"}")));

        for (int i = 0; i < 3; i++) {
            makeDue(merchant);
            job.runOnce();
        }

        var row = accounts.forMerchant(merchant).getFirst();
        assertThat(row.status()).isEqualTo(MerchantAccounts.Status.FAILED);
        assertThat(row.attempts()).isEqualTo(3);
        assertThat(row.lastError()).contains("domain rule violation");

        mvc.perform(post("/api/admin/merchants/{id}/accounting/retry", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fineractEnabled").value(true))
                .andExpect(jsonPath("$.setupReady").value(true))
                .andExpect(jsonPath("$.accounts[0].status").value("PENDING"))
                .andExpect(jsonPath("$.accounts[0].attempts").value(0))
                .andExpect(jsonPath("$.accounts[0].lastError").value(
                        "Fineract GET /clients/external-id/" + merchant
                                + " returned 403: Request was understood but caused a domain rule violation."));
    }

    /** Leaves only this merchant's accounts due, so other tests' merchants do not interfere. */
    private UUID onlyDue(TestMerchant shop) {
        UUID merchant = UUID.fromString(shop.id());
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() + interval '1 day' "
                        + "where merchant_id <> :m and status = 'PENDING'")
                .param("m", merchant).update();
        return merchant;
    }

    private void makeDue(UUID merchant) {
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() where merchant_id = :m")
                .param("m", merchant).update();
    }
}
