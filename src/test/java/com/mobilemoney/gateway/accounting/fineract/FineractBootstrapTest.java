package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notContaining;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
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
                "password", java.time.ZoneId.of("Africa/Kampala"), Duration.ofSeconds(2), Duration.ofSeconds(5),
                Duration.ofSeconds(60), Duration.ofSeconds(15), Duration.ofSeconds(5));
        bootstrap = new FineractBootstrap(new FineractClient(RestClient.builder(), config, JsonMapper.builder().build()));
        for (String path : new String[] {"/glaccounts", "/paymenttypes", "/charges", "/savingsproducts"}) {
            fineract.stubFor(post(urlEqualTo("/api/v1" + path))
                    .willReturn(aResponse().withStatus(200).withTransformers("new-resource-id")));
        }
        fineract.stubFor(put(urlEqualTo("/api/v1/currencies")).willReturn(okJson("{}")));
    }

    @Test
    void setsUpAnEmptyFineract() {
        FineractStubs.lists(fineract, "[{\"code\":\"USD\"}]", "[]", "[]", "[]", "[]");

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
        // Card money: may be overdrawn by chargebacks, the overdrawn part a receivable of its own (1310).
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/savingsproducts"))
                .withRequestBody(matchingJsonPath("$.name", equalTo("Merchant card")))
                .withRequestBody(matchingJsonPath("$.allowOverdraft", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.savingsControlAccountId",
                        equalTo(String.valueOf(catalog.glAccount(GlAccount.MERCHANT_CARD_BALANCES)))))
                .withRequestBody(matchingJsonPath("$.incomeFromFeeAccountId",
                        equalTo(String.valueOf(catalog.glAccount(GlAccount.CARD_FEE_INCOME)))))
                .withRequestBody(matchingJsonPath("$.overdraftPortfolioControlId",
                        equalTo(String.valueOf(catalog.glAccount(GlAccount.MERCHANT_CARD_RECEIVABLE)))))
                .withRequestBody(matchingJsonPath("$.paymentChannelToFundSourceMappings[?(@.paymentTypeId == "
                        + catalog.paymentType(PaymentChannel.FLUTTERWAVE_CARD) + ")].fundSourceAccountId",
                        equalTo(String.valueOf(catalog.glAccount(GlAccount.CARD_PROCESSOR_RECEIVABLE))))));

        assertThat(catalog.glAccounts()).hasSize(GlAccount.values().length);
        assertThat(catalog.products()).containsOnlyKeys(SavingsProduct.values());
    }

    @Test
    void findsWhatAlreadyExistsAndCreatesNothing() {
        FineractStubs.alreadySetUp(fineract);

        FineractCatalog catalog = bootstrap.run();

        fineract.verify(0, putRequestedFor(urlEqualTo("/api/v1/currencies")));
        fineract.verify(0, putRequestedFor(urlPathMatching("/api/v1/savingsproducts/.*")));
        for (String path : new String[] {"/glaccounts", "/paymenttypes", "/charges", "/savingsproducts"}) {
            fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1" + path)));
        }
        assertThat(catalog.glAccount(GlAccount.MTN_COLLECTION_WALLET)).isEqualTo(1);
        assertThat(catalog.product(SavingsProduct.MERCHANT_BILLING)).isEqualTo(FineractStubs.BILLING_PRODUCT_ID);
        assertThat(catalog.headOfficeId()).isEqualTo(1);
    }

    @Test
    void addsAPaymentTypeAnExistingProductIsMissingKeepingItsOtherMappings() {
        FineractStubs.alreadySetUp(fineract);
        // A settlement product set up before card money: it has no "Card release" channel, and an extra mapping of
        // its own that must survive (Fineract replaces the list with the one sent).
        FineractStubs.Ids ids = FineractStubs.ids();
        long release = ids.paymentTypes().get(PaymentChannel.CARD_RELEASE);
        StringBuilder channels = new StringBuilder("[{\"paymentType\":{\"id\":999},\"fundSourceAccount\":{\"id\":1}}");
        for (PaymentChannel c : PaymentChannel.values()) {
            if (c != PaymentChannel.CARD_RELEASE) {
                channels.append(",{\"paymentType\":{\"id\":").append(ids.paymentTypes().get(c))
                        .append("},\"fundSourceAccount\":{\"id\":").append(ids.gl().get(c.fundSource)).append("}}");
            }
        }
        StringBuilder fees = new StringBuilder("[");
        SavingsProduct.MERCHANT_SETTLEMENT.chargeAccounts.forEach((c, a) -> fees.append(fees.length() > 1 ? "," : "")
                .append("{\"charge\":{\"id\":").append(ids.charges().get(c)).append("},\"incomeAccount\":{\"id\":")
                .append(ids.gl().get(a)).append("}}"));
        FineractStubs.productDetails(fineract, FineractStubs.SETTLEMENT_PRODUCT_ID, channels + "]", fees + "]");
        fineract.stubFor(put(urlEqualTo("/api/v1/savingsproducts/" + FineractStubs.SETTLEMENT_PRODUCT_ID))
                .willReturn(okJson("{\"resourceId\":" + FineractStubs.SETTLEMENT_PRODUCT_ID + "}")));

        bootstrap.run();

        fineract.verify(1, putRequestedFor(urlPathMatching("/api/v1/savingsproducts/.*")));
        fineract.verify(putRequestedFor(urlEqualTo("/api/v1/savingsproducts/" + FineractStubs.SETTLEMENT_PRODUCT_ID))
                .withRequestBody(matchingJsonPath("$.paymentChannelToFundSourceMappings[?(@.paymentTypeId == "
                        + release + ")].fundSourceAccountId",
                        equalTo(String.valueOf(ids.gl().get(GlAccount.CARD_RELEASE_CLEARING)))))
                .withRequestBody(matchingJsonPath("$.paymentChannelToFundSourceMappings[?(@.paymentTypeId == 999)]"))
                .withRequestBody(matchingJsonPath("$.paymentChannelToFundSourceMappings.length()",
                        equalTo(String.valueOf(PaymentChannel.values().length + 1))))
                // The charge mappings were complete, so they are not sent at all.
                .withRequestBody(notContaining("feeToIncomeAccountMappings")));
    }

    @Test
    void refusesAProductMappingAPaymentTypeElsewhere() {
        FineractStubs.alreadySetUp(fineract);
        FineractStubs.Ids ids = FineractStubs.ids();
        // Someone pointed "MTN collection" on the settlement product at the suspense account.
        FineractStubs.productDetails(fineract, FineractStubs.SETTLEMENT_PRODUCT_ID,
                "[{\"paymentType\":{\"id\":" + ids.paymentTypes().get(PaymentChannel.MTN_COLLECTION)
                        + "},\"fundSourceAccount\":{\"id\":" + ids.gl().get(GlAccount.ACCOUNTING_SUSPENSE) + "}}]",
                "[]");

        assertThatThrownBy(() -> bootstrap.run())
                .isInstanceOf(FineractBootstrap.SetupConflict.class)
                .hasMessageContaining("MTN collection");
        fineract.verify(0, putRequestedFor(urlPathMatching("/api/v1/savingsproducts/.*")));
    }

    @Test
    void refusesAGlCodeWithTheWrongAccountType() {
        // 2900 must be a liability; here someone made it an asset.
        FineractStubs.lists(fineract, "[{\"code\":\"UGX\"}]", "[{\"id\":7,\"glCode\":\"2900\",\"type\":{\"id\":1}}]",
                "[]", "[]", "[]");

        assertThatThrownBy(() -> bootstrap.run())
                .isInstanceOf(FineractBootstrap.SetupConflict.class)
                .hasMessageContaining("2900");
        fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1/savingsproducts")));
    }

    @Test
    void refusesAProductWithoutCashAccounting() {
        FineractStubs.lists(fineract, "[{\"code\":\"UGX\"}]", "[]", "[]", "[]",
                "[{\"id\":3,\"name\":\"Merchant settlement\",\"currency\":{\"code\":\"UGX\"},\"accountingRule\":{\"id\":1}}]");

        assertThatThrownBy(() -> bootstrap.run())
                .isInstanceOf(FineractBootstrap.SetupConflict.class)
                .hasMessageContaining("Merchant settlement");
    }

    @Test
    void reportsFineractErrorsWithTheirMessage() {
        fineract.stubFor(get(urlPathEqualTo("/api/v1/offices")).willReturn(aResponse().withStatus(401)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"developerMessage\":\"Invalid authentication details were passed in api request.\"}")));

        assertThatThrownBy(() -> bootstrap.run())
                .isInstanceOfSatisfying(FineractException.class, e -> {
                    assertThat(e.status()).isEqualTo(401);
                    assertThat(e.retryable()).isFalse();
                })
                .hasMessageContaining("Invalid authentication details");
    }
}
