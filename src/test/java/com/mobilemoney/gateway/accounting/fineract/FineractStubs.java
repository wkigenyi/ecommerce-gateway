package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import com.github.tomakehurst.wiremock.WireMockServer;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;

/** WireMock stubs for a Fineract that already has everything {@link AccountingSetup} declares. */
public final class FineractStubs {

    /** Ids the stubs give the two products. */
    public static final long SETTLEMENT_PRODUCT_ID = 501;
    public static final long BILLING_PRODUCT_ID = 502;

    private FineractStubs() {}

    public static void alreadySetUp(WireMockServer fineract) {
        StringBuilder gl = new StringBuilder("[");
        long id = 1;
        for (GlAccount a : GlAccount.values()) {
            gl.append(gl.length() > 1 ? "," : "").append("{\"id\":").append(id++).append(",\"glCode\":\"")
                    .append(a.code).append("\",\"type\":{\"id\":").append(a.type.id).append("}}");
        }
        StringBuilder types = new StringBuilder("[");
        for (PaymentChannel c : PaymentChannel.values()) {
            types.append(types.length() > 1 ? "," : "").append("{\"id\":").append(id++).append(",\"name\":\"")
                    .append(c.title).append("\",\"position\":1}");
        }
        StringBuilder charges = new StringBuilder("[");
        for (FeeCharge c : FeeCharge.values()) {
            charges.append(charges.length() > 1 ? "," : "").append("{\"id\":").append(id++).append(",\"name\":\"")
                    .append(c.title).append("\",\"chargeAppliesTo\":{\"id\":2},\"chargeTimeType\":{\"id\":2},")
                    .append("\"currency\":{\"code\":\"UGX\"}}");
        }
        String products = "[{\"id\":" + SETTLEMENT_PRODUCT_ID + ",\"name\":\""
                + SavingsProduct.MERCHANT_SETTLEMENT.title + "\",\"currency\":{\"code\":\"UGX\"},\"accountingRule\":{\"id\":2}},"
                + "{\"id\":" + BILLING_PRODUCT_ID + ",\"name\":\"" + SavingsProduct.MERCHANT_BILLING.title
                + "\",\"currency\":{\"code\":\"UGX\"},\"accountingRule\":{\"id\":2}}]";
        lists(fineract, "[{\"code\":\"USD\"},{\"code\":\"UGX\"}]", gl + "]", types + "]", charges + "]", products);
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
