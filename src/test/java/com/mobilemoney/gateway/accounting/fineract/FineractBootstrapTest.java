package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.config.GatewayProperties;

/** Contract test of the Fineract bootstrap against a WireMock stand-in for the Fineract API. */
class FineractBootstrapTest {

    static WireMockServer fineract;
    static final AtomicLong ids = new AtomicLong(100);

    /** Answers every create with a fresh resourceId, as Fineract does. */
    static final class NewResourceId implements ResponseTransformerV2 {
        @Override
        public Response transform(Response response, ServeEvent event) {
            return Response.Builder.like(response)
                    .body("{\"resourceId\":" + ids.incrementAndGet() + "}")
                    .build();
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public String getName() {
            return "new-resource-id";
        }
    }

    FineractBootstrap bootstrap;

    @BeforeAll
    static void start() {
        fineract = new WireMockServer(WireMockConfiguration.options().dynamicPort().extensions(new NewResourceId()));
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
                "password", Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(60));
        bootstrap = new FineractBootstrap(new FineractClient(RestClient.builder(), config, JsonMapper.builder().build()));
        for (String path : new String[] {"/glaccounts", "/paymenttypes", "/charges", "/savingsproducts"}) {
            fineract.stubFor(post(urlEqualTo("/api/v1" + path))
                    .willReturn(aResponse().withStatus(200).withTransformers("new-resource-id")));
        }
        fineract.stubFor(put(urlEqualTo("/api/v1/currencies")).willReturn(okJson("{}")));
    }

    @Test
    void setsUpAnEmptyFineract() {
        stubLists("[{\"code\":\"USD\"}]", "[]", "[]", "[]", "[]");

        FineractCatalog catalog = bootstrap.run();

        fineract.verify(putRequestedFor(urlEqualTo("/api/v1/currencies"))
                .withHeader("Fineract-Platform-TenantId", equalTo("default"))
                .withHeader("Authorization", equalTo("Basic bWlmb3M6cGFzc3dvcmQ="))
                .withRequestBody(equalToJson("{\"currencies\":[\"USD\",\"UGX\"]}")));
        fineract.verify(GlAccount.values().length, postRequestedFor(urlEqualTo("/api/v1/glaccounts")));
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/glaccounts"))
                .withRequestBody(equalToJson("{\"glCode\":\"2900\",\"type\":2,\"usage\":1}", true, true)));
        fineract.verify(PaymentChannel.values().length, postRequestedFor(urlEqualTo("/api/v1/paymenttypes")));
        fineract.verify(FeeCharge.values().length, postRequestedFor(urlEqualTo("/api/v1/charges")));
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/charges"))
                .withRequestBody(equalToJson("{\"name\":\"VAT on fees\",\"currencyCode\":\"UGX\",\"chargeAppliesTo\":2,"
                        + "\"chargeTimeType\":2,\"chargeCalculationType\":1}", true, true)));

        long settlementPayable = catalog.glAccount(GlAccount.MERCHANT_SETTLEMENT_PAYABLE);
        long vatPayable = catalog.glAccount(GlAccount.VAT_PAYABLE);
        long receivable = catalog.glAccount(GlAccount.DIRECT_FEES_RECEIVABLE);
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/savingsproducts"))
                .withRequestBody(matchingJsonPath("$.name", equalTo("Merchant settlement")))
                .withRequestBody(matchingJsonPath("$.accountingRule", equalTo("2")))
                .withRequestBody(matchingJsonPath("$.digitsAfterDecimal", equalTo("0")))
                .withRequestBody(matchingJsonPath("$.allowOverdraft", equalTo("false")))
                .withRequestBody(matchingJsonPath("$.savingsControlAccountId", equalTo(String.valueOf(settlementPayable))))
                .withRequestBody(matchingJsonPath("$.feeToIncomeAccountMappings[?(@.chargeId == "
                        + catalog.charge(FeeCharge.VAT_ON_FEES) + ")].incomeAccountId",
                        equalTo(String.valueOf(vatPayable)))));
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/savingsproducts"))
                .withRequestBody(matchingJsonPath("$.name", equalTo("Merchant billing")))
                .withRequestBody(matchingJsonPath("$.allowOverdraft", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.overdraftPortfolioControlId", equalTo(String.valueOf(receivable)))));

        assertThat(catalog.glAccounts()).hasSize(GlAccount.values().length);
        assertThat(catalog.products()).containsOnlyKeys(SavingsProduct.values());
    }

    @Test
    void findsWhatAlreadyExistsAndCreatesNothing() {
        StringBuilder gl = new StringBuilder("[");
        long id = 1;
        for (GlAccount a : GlAccount.values()) {
            gl.append(gl.length() > 1 ? "," : "").append("{\"id\":").append(id++).append(",\"glCode\":\"")
                    .append(a.code).append("\",\"type\":{\"id\":").append(a.type.id).append("}}");
        }
        gl.append("]");
        StringBuilder types = new StringBuilder("[");
        for (PaymentChannel c : PaymentChannel.values()) {
            types.append(types.length() > 1 ? "," : "").append("{\"id\":").append(id++).append(",\"name\":\"")
                    .append(c.title).append("\",\"position\":1}");
        }
        types.append("]");
        StringBuilder charges = new StringBuilder("[");
        for (FeeCharge c : FeeCharge.values()) {
            charges.append(charges.length() > 1 ? "," : "").append("{\"id\":").append(id++).append(",\"name\":\"")
                    .append(c.title).append("\",\"chargeAppliesTo\":{\"id\":2},\"chargeTimeType\":{\"id\":2},")
                    .append("\"currency\":{\"code\":\"UGX\"}}");
        }
        charges.append("]");
        StringBuilder products = new StringBuilder("[");
        for (SavingsProduct p : SavingsProduct.values()) {
            products.append(products.length() > 1 ? "," : "").append("{\"id\":").append(id++).append(",\"name\":\"")
                    .append(p.title).append("\",\"currency\":{\"code\":\"UGX\"},\"accountingRule\":{\"id\":2}}");
        }
        products.append("]");
        stubLists("[{\"code\":\"USD\"},{\"code\":\"UGX\"}]", gl.toString(), types.toString(), charges.toString(),
                products.toString());

        FineractCatalog catalog = bootstrap.run();

        fineract.verify(0, putRequestedFor(urlEqualTo("/api/v1/currencies")));
        for (String path : new String[] {"/glaccounts", "/paymenttypes", "/charges", "/savingsproducts"}) {
            fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1" + path)));
        }
        assertThat(catalog.glAccount(GlAccount.MTN_COLLECTION_WALLET)).isEqualTo(1);
        assertThat(catalog.product(SavingsProduct.MERCHANT_BILLING)).isEqualTo(id - 1);
    }

    @Test
    void refusesAGlCodeWithTheWrongAccountType() {
        // 2900 must be a liability; here someone made it an asset.
        stubLists("[{\"code\":\"UGX\"}]", "[{\"id\":7,\"glCode\":\"2900\",\"type\":{\"id\":1}}]", "[]", "[]", "[]");

        assertThatThrownBy(() -> bootstrap.run())
                .isInstanceOf(FineractBootstrap.SetupConflict.class)
                .hasMessageContaining("2900");
        fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1/savingsproducts")));
    }

    @Test
    void refusesAProductWithoutCashAccounting() {
        stubLists("[{\"code\":\"UGX\"}]", "[]", "[]", "[]",
                "[{\"id\":3,\"name\":\"Merchant settlement\",\"currency\":{\"code\":\"UGX\"},\"accountingRule\":{\"id\":1}}]");

        assertThatThrownBy(() -> bootstrap.run())
                .isInstanceOf(FineractBootstrap.SetupConflict.class)
                .hasMessageContaining("Merchant settlement");
    }

    @Test
    void reportsFineractErrorsWithTheirMessage() {
        fineract.stubFor(get(urlPathEqualTo("/api/v1/currencies")).willReturn(aResponse().withStatus(401)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"developerMessage\":\"Invalid authentication details were passed in api request.\"}")));

        assertThatThrownBy(() -> bootstrap.run())
                .isInstanceOfSatisfying(FineractException.class, e -> {
                    assertThat(e.status()).isEqualTo(401);
                    assertThat(e.retryable()).isFalse();
                })
                .hasMessageContaining("Invalid authentication details");
    }

    private void stubLists(String selectedCurrencies, String gl, String paymentTypes, String charges, String products) {
        fineract.stubFor(get(urlEqualTo("/api/v1/currencies"))
                .willReturn(okJson("{\"selectedCurrencyOptions\":" + selectedCurrencies + "}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/glaccounts")).willReturn(okJson(gl)));
        fineract.stubFor(get(urlEqualTo("/api/v1/paymenttypes")).willReturn(okJson(paymentTypes)));
        fineract.stubFor(get(urlEqualTo("/api/v1/charges")).willReturn(okJson(charges)));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsproducts")).willReturn(okJson(products)));
    }
}
