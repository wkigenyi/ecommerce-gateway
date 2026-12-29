package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.config.GatewayProperties;

/** The opener against a WireMock stand-in for Fineract, with responses shaped like Fineract 1.16.1's. */
class FineractAccountOpenerTest {

    static WireMockServer fineract;
    static final UUID MERCHANT = UUID.fromString("01a202fd-67b3-7df2-a642-acbe59e818e5");
    static final LocalDate TODAY = LocalDate.of(2026, 11, 22);

    FineractAccountOpener opener;
    FineractCatalog catalog;

    @BeforeAll
    static void start() {
        fineract = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        fineract.start();
    }

    @AfterAll
    static void stop() {
        fineract.stop();
    }

    @BeforeEach
    void setUp() {
        fineract.resetAll();
        var config = new GatewayProperties.Fineract(true, fineract.baseUrl() + "/api/v1", "default", "mifos",
                "password", ZoneId.of("Africa/Kampala"), Duration.ofSeconds(2), Duration.ofSeconds(5),
                Duration.ofSeconds(60), Duration.ofSeconds(15), Duration.ofSeconds(5), false);
        FineractClient client = new FineractClient(RestClient.builder(), config, JsonMapper.builder().build());
        FineractStubs.alreadySetUp(fineract);
        catalog = new FineractBootstrap(client, false).run();
        fineract.resetRequests();
        opener = new FineractAccountOpener(client);
    }

    @Test
    void createsTheClientAndAnActiveBillingAccount() {
        notFound("/api/v1/clients/external-id/" + MERCHANT);
        fineract.stubFor(post(urlEqualTo("/api/v1/clients")).willReturn(okJson("{\"clientId\":7,\"resourceId\":7}")));
        String account = "/api/v1/savingsaccounts/external-id/bill-" + MERCHANT;
        fineract.stubFor(get(urlEqualTo(account)).inScenario("account").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(notFoundBody()));
        fineract.stubFor(post(urlEqualTo("/api/v1/savingsaccounts")).inScenario("account")
                .willReturn(okJson("{\"savingsId\":9,\"resourceId\":9}")).willSetStateTo("created"));
        fineract.stubFor(get(urlEqualTo(account)).inScenario("account").whenScenarioStateIs("created")
                .willReturn(okJson(accountJson(9, 7, 100, "Submitted and pending approval"))));
        fineract.stubFor(post(urlEqualTo("/api/v1/savingsaccounts/9?command=approve")).willReturn(okJson("{}")));
        fineract.stubFor(post(urlEqualTo("/api/v1/savingsaccounts/9?command=activate")).willReturn(okJson("{}")));

        var opened = opener.open(MERCHANT, "Kampala Books", SavingsProduct.MERCHANT_BILLING, catalog, TODAY);

        assertThat(opened).isEqualTo(new FineractAccountOpener.Opened(7, 9, "000000009"));
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/clients")).withRequestBody(equalToJson("""
                {"officeId":1,"legalFormId":2,"fullname":"Kampala Books","externalId":"%s","active":true,
                 "activationDate":"22 November 2026","dateFormat":"dd MMMM yyyy","locale":"en"}
                """.formatted(MERCHANT))));
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/savingsaccounts")).withRequestBody(equalToJson("""
                {"clientId":7,"productId":%d,"externalId":"bill-%s","submittedOnDate":"22 November 2026"}
                """.formatted(FineractStubs.BILLING_PRODUCT_ID, MERCHANT), true, true)));
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/savingsaccounts/9?command=activate"))
                .withRequestBody(equalToJson("{\"activatedOnDate\":\"22 November 2026\"}", true, true)));
    }

    @Test
    void resumesWhereAnEarlierAttemptStopped() {
        // The client and account were created and approved before the last attempt failed.
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + MERCHANT)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/settle-" + MERCHANT))
                .willReturn(okJson(accountJson(9, 7, 200, "Approved"))));
        fineract.stubFor(post(urlEqualTo("/api/v1/savingsaccounts/9?command=activate")).willReturn(okJson("{}")));

        var opened = opener.open(MERCHANT, "Kampala Books", SavingsProduct.MERCHANT_SETTLEMENT, catalog, TODAY);

        assertThat(opened.accountId()).isEqualTo(9);
        fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1/clients")));
        fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1/savingsaccounts")));
        fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1/savingsaccounts/9?command=approve")));
    }

    @Test
    void anActiveAccountNeedsNothing() {
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + MERCHANT)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/settle-" + MERCHANT))
                .willReturn(okJson(accountJson(9, 7, 300, "Active"))));

        assertThat(opener.open(MERCHANT, "Kampala Books", SavingsProduct.MERCHANT_SETTLEMENT, catalog, TODAY))
                .isEqualTo(new FineractAccountOpener.Opened(7, 9, "000000009"));
        assertThat(fineract.findAll(postRequestedFor(urlPathEqualTo("/api/v1/savingsaccounts/9")))).isEmpty();
    }

    @Test
    void refusesAClosedAccount() {
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + MERCHANT)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/settle-" + MERCHANT))
                .willReturn(okJson(accountJson(9, 7, 600, "Closed"))));

        assertThatThrownBy(() -> opener.open(MERCHANT, "Kampala Books", SavingsProduct.MERCHANT_SETTLEMENT,
                catalog, TODAY))
                .isInstanceOf(FineractAccountOpener.AccountUnusable.class)
                .hasMessageContaining("Closed");
    }

    @Test
    void refusesAnAccountOfAnotherClient() {
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + MERCHANT)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/settle-" + MERCHANT))
                .willReturn(okJson(accountJson(9, 8, 300, "Active"))));

        assertThatThrownBy(() -> opener.open(MERCHANT, "Kampala Books", SavingsProduct.MERCHANT_SETTLEMENT,
                catalog, TODAY))
                .isInstanceOf(FineractAccountOpener.AccountUnusable.class)
                .hasMessageContaining("client 8");
    }

    private static String accountJson(long id, long clientId, int status, String statusValue) {
        return """
                {"id":%d,"accountNo":"%09d","clientId":%d,"status":{"id":%d,"value":"%s"}}
                """.formatted(id, id, clientId, status, statusValue);
    }

    private static void notFound(String url) {
        fineract.stubFor(get(urlEqualTo(url)).willReturn(notFoundBody()));
    }

    private static ResponseDefinitionBuilder notFoundBody() {
        return aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                .withBody("{\"developerMessage\":\"The requested resource is not available.\",\"httpStatusCode\":\"404\"}");
    }
}
