package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import java.util.EnumMap;
import java.util.Map;

import com.github.tomakehurst.wiremock.WireMockServer;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;

/** WireMock stubs for a Fineract that already has everything {@link AccountingSetup} declares. */
public final class FineractStubs {

    /** Ids the stubs give the products. */
    public static final long SETTLEMENT_PRODUCT_ID = 501;
    public static final long BILLING_PRODUCT_ID = 502;
    public static final long CARD_PRODUCT_ID = 503;

    private FineractStubs() {}

    /** The ids {@link #alreadySetUp} gives everything: GL accounts first, then payment types, then charges. */
    public record Ids(Map<GlAccount, Long> gl, Map<PaymentChannel, Long> paymentTypes, Map<FeeCharge, Long> charges) {}

    public static Ids ids() {
        long id = 1;
        Map<GlAccount, Long> gl = new EnumMap<>(GlAccount.class);
        for (GlAccount a : GlAccount.values()) {
            gl.put(a, id++);
        }
        Map<PaymentChannel, Long> types = new EnumMap<>(PaymentChannel.class);
        for (PaymentChannel c : PaymentChannel.values()) {
            types.put(c, id++);
        }
        Map<FeeCharge, Long> charges = new EnumMap<>(FeeCharge.class);
        for (FeeCharge c : FeeCharge.values()) {
            charges.put(c, id++);
        }
        return new Ids(gl, types, charges);
    }

    public static long productId(SavingsProduct p) {
        return switch (p) {
            case MERCHANT_SETTLEMENT -> SETTLEMENT_PRODUCT_ID;
            case MERCHANT_BILLING -> BILLING_PRODUCT_ID;
            case MERCHANT_CARD -> CARD_PRODUCT_ID;
        };
    }

    public static void alreadySetUp(WireMockServer fineract) {
        Ids ids = ids();
        StringBuilder gl = new StringBuilder("[");
        ids.gl().forEach((a, id) -> gl.append(gl.length() > 1 ? "," : "").append("{\"id\":").append(id)
                .append(",\"glCode\":\"").append(a.code).append("\",\"type\":{\"id\":").append(a.type.id).append("}}"));
        StringBuilder types = new StringBuilder("[");
        ids.paymentTypes().forEach((c, id) -> types.append(types.length() > 1 ? "," : "").append("{\"id\":").append(id)
                .append(",\"name\":\"").append(c.title).append("\",\"position\":1}"));
        StringBuilder charges = new StringBuilder("[");
        ids.charges().forEach((c, id) -> charges.append(charges.length() > 1 ? "," : "").append("{\"id\":").append(id)
                .append(",\"name\":\"").append(c.title).append("\",\"chargeAppliesTo\":{\"id\":2},")
                .append("\"chargeTimeType\":{\"id\":2},\"currency\":{\"code\":\"UGX\"}}"));
        StringBuilder products = new StringBuilder("[");
        for (SavingsProduct p : SavingsProduct.values()) {
            products.append(products.length() > 1 ? "," : "").append(productSummary(p));
            productDetails(fineract, p, ids);
        }
        lists(fineract, "[{\"code\":\"USD\"},{\"code\":\"UGX\"}]", gl + "]", types + "]", charges + "]",
                products + "]");
    }

    static String productSummary(SavingsProduct p) {
        return "{\"id\":" + productId(p) + ",\"name\":\"" + p.title
                + "\",\"currency\":{\"code\":\"UGX\"},\"accountingRule\":{\"id\":2}}";
    }

    /** {@code GET /savingsproducts/{id}} for {@code p}, with every mapping it is declared with. */
    public static void productDetails(WireMockServer fineract, SavingsProduct p, Ids ids) {
        StringBuilder channels = new StringBuilder("[");
        for (PaymentChannel c : p.channels()) {
            channels.append(channels.length() > 1 ? "," : "").append("{\"paymentType\":{\"id\":")
                    .append(ids.paymentTypes().get(c)).append("},\"fundSourceAccount\":{\"id\":")
                    .append(ids.gl().get(c.fundSource)).append("}}");
        }
        StringBuilder fees = new StringBuilder("[");
        p.chargeAccounts.forEach((c, a) -> fees.append(fees.length() > 1 ? "," : "").append("{\"charge\":{\"id\":")
                .append(ids.charges().get(c)).append("},\"incomeAccount\":{\"id\":").append(ids.gl().get(a))
                .append("}}"));
        productDetails(fineract, productId(p), channels + "]", fees + "]");
    }

    public static void productDetails(WireMockServer fineract, long productId, String channelMappings,
                                      String feeMappings) {
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsproducts/" + productId))
                .willReturn(okJson("{\"id\":" + productId + ",\"paymentChannelToFundSourceMappings\":"
                        + channelMappings + ",\"feeToIncomeAccountMappings\":" + feeMappings + "}")));
    }

    public static void lists(WireMockServer fineract, String selectedCurrencies, String gl, String paymentTypes,
                             String charges, String products) {
        fineract.stubFor(get(urlEqualTo("/api/v1/offices"))
                .willReturn(okJson("[{\"id\":1,\"name\":\"Head Office\",\"hierarchy\":\".\"}]")));
        fineract.stubFor(get(urlEqualTo("/api/v1/currencies"))
                .willReturn(okJson("{\"selectedCurrencyOptions\":" + selectedCurrencies + "}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/glaccounts")).willReturn(okJson(gl)));
        fineract.stubFor(get(urlEqualTo("/api/v1/paymenttypes")).willReturn(okJson(paymentTypes)));
        fineract.stubFor(get(urlEqualTo("/api/v1/charges")).willReturn(okJson(charges)));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsproducts")).willReturn(okJson(products)));
    }
}
