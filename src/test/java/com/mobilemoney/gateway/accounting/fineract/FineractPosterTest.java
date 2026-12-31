package com.mobilemoney.gateway.accounting.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.common.config.GatewayProperties;

/** Bookings as batches, against a WireMock Fineract answering as 1.16.1 does. */
class FineractPosterTest {

    static WireMockServer fineract;
    static final String BATCH = "/api/v1/batches?enclosingTransaction=true";
    static final LocalDate DAY = LocalDate.of(2026, 11, 22);

    FineractPoster poster;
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
        poster = new FineractPoster(client);
    }

    @Test
    void booksAnAggregatorPaymentAsDepositFeeAndVat() {
        fineract.stubFor(post(urlEqualTo(BATCH)).willReturn(okJson(ok(5))));

        var tx = poster.post(new FineractPoster.Booking("pay-1", 4, 50_000, PaymentChannel.MTN_COLLECTION, "ref-1",
                FeeCharge.COLLECTION_FEE, 1_500, 270, DAY), catalog);

        assertThat(tx).isEqualTo(new FineractPoster.Posted(101L, 103L, 105L));
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$.length()", equalTo("5")))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl", equalTo("savingsaccounts/4/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].headers[?(@.name == 'Idempotency-Key')].value", equalTo("pay-1:deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", equalTo("{\"transactionDate\":\"22 November 2026\","
                        + "\"dateFormat\":\"dd MMMM yyyy\",\"locale\":\"en\",\"transactionAmount\":50000,\"paymentTypeId\":"
                        + catalog.paymentType(PaymentChannel.MTN_COLLECTION)
                        + ",\"externalId\":\"pay-1\",\"receiptNumber\":\"ref-1\"}")))
                .withRequestBody(matchingJsonPath("$[1].body", equalTo("{\"dueDate\":\"22 November 2026\","
                        + "\"dateFormat\":\"dd MMMM yyyy\",\"locale\":\"en\",\"chargeId\":"
                        + catalog.charge(FeeCharge.COLLECTION_FEE) + ",\"amount\":1500}")))
                .withRequestBody(matchingJsonPath("$[2].reference", equalTo("2")))
                .withRequestBody(matchingJsonPath("$[2].relativeUrl",
                        equalTo("savingsaccounts/4/charges/$.resourceId?command=paycharge")))
                .withRequestBody(matchingJsonPath("$[3].headers[?(@.name == 'Idempotency-Key')].value", equalTo("pay-1:vat-add")))
                .withRequestBody(matchingJsonPath("$[4].reference", equalTo("4"))));
    }

    @Test
    void booksADirectFeeWithoutDeposit() {
        fineract.stubFor(post(urlEqualTo(BATCH)).willReturn(okJson(ok(2))));

        var tx = poster.post(new FineractPoster.Booking("fee-1", 3, 0, null, null, FeeCharge.PLATFORM_FEE, 250, 0,
                DAY), catalog);

        assertThat(tx).isEqualTo(new FineractPoster.Posted(102L, 102L, null));
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$.length()", equalTo("2")))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl", equalTo("savingsaccounts/3/charges"))));
    }

    @Test
    void nothingToBookSendsNothing() {
        assertThat(poster.post(new FineractPoster.Booking("fee-2", 3, 0, null, null, FeeCharge.PLATFORM_FEE, 0, 0,
                DAY), catalog)).isEqualTo(new FineractPoster.Posted(null, null, null));
        fineract.verify(0, postRequestedFor(urlEqualTo(BATCH)));
    }

    @Test
    void aDepositAlreadyBookedIsFoundInsteadOfDoubled() {
        // What Fineract 1.16.1 answers when the externalId is taken; the whole batch is rolled back.
        fineract.stubFor(post(urlEqualTo(BATCH)).willReturn(okJson("""
                [{"requestId":1,"statusCode":403,"headers":[],"body":"{\\"developerMessage\\":\\"The request caused a data integrity issue to be fired by the database.\\",\\"defaultUserMessage\\":\\"ERROR: duplicate key value violates unique constraint \\\\\\"uk_m_sat_external_id\\\\\\"\\"}"}]
                """)));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/4/transactions/external-id/pay-1"))
                .willReturn(okJson("{\"id\":77,\"amount\":50000}")));

        assertThat(poster.post(new FineractPoster.Booking("pay-1", 4, 50_000, PaymentChannel.MTN_COLLECTION, null,
                FeeCharge.COLLECTION_FEE, 1_500, 0, DAY), catalog))
                .isEqualTo(new FineractPoster.Posted(77L, null, null));
    }

    @Test
    void aRefusalIsReportedWithFineractsMessage() {
        fineract.stubFor(post(urlEqualTo(BATCH)).willReturn(okJson("""
                [{"requestId":2,"statusCode":403,"headers":[],"body":"{\\"developerMessage\\":\\"Request was understood but caused a domain rule violation.\\",\\"errors\\":[{\\"developerMessage\\":\\"Transaction date cannot be before accounts activation date.\\"}]}"}]
                """)));

        assertThatThrownBy(() -> poster.post(new FineractPoster.Booking("pay-2", 4, 1_000,
                PaymentChannel.AIRTEL_COLLECTION, null, FeeCharge.COLLECTION_FEE, 30, 0, DAY), catalog))
                .isInstanceOfSatisfying(FineractException.class, e -> {
                    assertThat(e.status()).isEqualTo(403);
                    assertThat(e.retryable()).isFalse();
                })
                .hasMessageContaining("before accounts activation date");
    }

    /** As Micropay's Fineract answers when maker-checker holds the deposit, and when it holds adding the fee. */
    @Test
    void aBookingFineractMayBeHoldingSaysSo() {
        for (String answer : new String[] {
                "409|The server is currently unable to handle the request due to concurrent modification  on lock, "
                        + "please try again|error.msg.platform.service.lock.conflict",
                "400|The referenced JSON path is invalid.|error.msg.invalid.json.path"}) {
            String[] a = answer.split("\\|");
            fineract.stubFor(post(urlEqualTo(BATCH)).willReturn(okJson("[{\"requestId\":3,\"statusCode\":" + a[0]
                    + ",\"headers\":[],\"body\":\"{\\\"developerMessage\\\":\\\"" + a[1]
                    + "\\\",\\\"userMessageGlobalisationCode\\\":\\\"" + a[2] + "\\\"}\"}]")));

            assertThatThrownBy(() -> poster.post(new FineractPoster.Booking("pay-4", 4, 1_000,
                    PaymentChannel.MTN_COLLECTION, null, FeeCharge.COLLECTION_FEE, 30, 0, DAY), catalog))
                    .isInstanceOfSatisfying(FineractException.class, e -> assertThat(e.retryable()).isFalse())
                    .hasMessageContaining(a[1]).hasMessageContaining("Turn maker-checker off");
        }
    }

    @Test
    void anUnreachableFineractIsRetryable() {
        fineract.stubFor(post(urlEqualTo(BATCH)).willReturn(aResponse().withStatus(503)));

        assertThatThrownBy(() -> poster.post(new FineractPoster.Booking("pay-3", 4, 1_000,
                PaymentChannel.MTN_COLLECTION, null, FeeCharge.COLLECTION_FEE, 30, 0, DAY), catalog))
                .isInstanceOfSatisfying(FineractException.class, e -> assertThat(e.retryable()).isTrue());
    }

    /** {@code n} successful responses: the deposit has resourceId 101, a fee payment transactionId 100 + its request. */
    private static String ok(int n) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 1; i <= n; i++) {
            String body = i == 1 && n == 5 ? "{\\\"resourceId\\\":101}"
                    : "{\\\"resourceId\\\":9,\\\"transactionId\\\":\\\"" + (100 + i) + "\\\"}";
            sb.append(i > 1 ? "," : "").append("{\"requestId\":").append(i)
                    .append(",\"statusCode\":200,\"headers\":[],\"body\":\"").append(body).append("\"}");
        }
        return sb.append("]").toString();
    }
}
