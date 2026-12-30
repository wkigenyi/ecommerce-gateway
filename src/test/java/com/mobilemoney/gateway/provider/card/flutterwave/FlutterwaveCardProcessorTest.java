package com.mobilemoney.gateway.provider.card.flutterwave;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.CardSettlements;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderOutcome;
import com.mobilemoney.gateway.provider.card.CardProcessor.RefundResult;
import com.mobilemoney.gateway.provider.card.HostedPaymentRequest;
import com.mobilemoney.gateway.provider.card.InboundNotification;

/** The Flutterwave adapter's reading of Flutterwave's answers, against a WireMock stand-in. */
class FlutterwaveCardProcessorTest {

    static WireMockServer api;
    static final ProviderCredentials.Flutterwave CREDS = new ProviderCredentials.Flutterwave("FLWSECK_TEST-k", "hash");

    FlutterwaveCardProcessor adapter;

    @BeforeAll
    static void start() {
        api = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        api.start();
    }

    @AfterAll
    static void stop() {
        api.stop();
    }

    @BeforeEach
    void setUp() {
        api.resetAll();
        adapter = new FlutterwaveCardProcessor(new GatewayProperties.Flutterwave(true, api.baseUrl(), "FLWSECK_TEST-k",
                "hash", null, null, "payments@example.com", true, false, Duration.ofSeconds(1), Duration.ofSeconds(2)),
                Duration.ofMinutes(30), RestClient.builder(), JsonMapper.builder().build());
    }

    @Test
    void aRefundIsOnlyPaidOrFailedWhenFlutterwaveSaysSoClearly() {
        for (String s : List.of("completed-mpgs", "completedmpgs", "completed-momo", "completed-bank-transfer",
                "completed-offline", "completed-preauth", "successful")) {
            assertThat(FlutterwaveCardProcessor.refundResult(s)).as(s).isEqualTo(RefundResult.PAID);
        }
        for (String s : List.of("failed", "FAILED", "failed-mpgs", "rejected", "declined")) {
            assertThat(FlutterwaveCardProcessor.refundResult(s)).as(s).isEqualTo(RefundResult.FAILED);
        }
        for (String s : List.of("completed", "processing", "pending-mpgs", "completed-something-new", "not found", "")) {
            assertThat(FlutterwaveCardProcessor.refundResult(s)).as(s).isEqualTo(RefundResult.IN_PROGRESS);
        }
        assertThat(FlutterwaveCardProcessor.refundResult(null)).isEqualTo(RefundResult.IN_PROGRESS);
    }

    @Test
    void readsARefundBareOrWrappedAndNeverGuessesFromAnError() {
        String refund = "{\"id\":8612,\"amount_refunded\":5000,\"status\":\"completed-mpgs\"}";
        api.stubFor(get(urlEqualTo("/v3/refunds/8612")).willReturn(okJson(refund)));
        assertThat(adapter.checkRefund("8612", CREDS).result()).isEqualTo(RefundResult.PAID);
        api.stubFor(get(urlEqualTo("/v3/refunds/8612")).willReturn(okJson("{\"status\":\"success\",\"data\":" + refund + "}")));
        assertThat(adapter.checkRefund("8612", CREDS).status()).isEqualTo("completed-mpgs");
        assertThat(adapter.checkRefund("8612", CREDS).amount()).isEqualTo(5_000);
        api.stubFor(get(urlEqualTo("/v3/refunds/8612")).willReturn(aResponse().withStatus(400)
                .withBody("{\"status\":\"error\",\"message\":\"Error: Refund Id Not Found\",\"data\":null}")));
        assertThatThrownBy(() -> adapter.checkRefund("8612", CREDS)).isInstanceOf(ProviderException.class)
                .hasMessageContaining("Refund Id Not Found");
    }

    @Test
    void testPaymentsNeedATestKey() {
        assertThatThrownBy(() -> forTestPayments("FLWSECK-live", "hash")).hasMessageContaining("not a test key")
                .hasMessageNotContaining("FLWSECK-live");
        assertThatThrownBy(() -> forTestPayments("FLWSECK_TEST-k", "")).hasMessageContaining("TEST_WEBHOOK_HASH");
        assertThat(forTestPayments("FLWSECK_TEST-k", "hash").platformCredentials(ApiEnvironment.TEST)).isPresent();
    }

    private static FlutterwaveCardProcessor forTestPayments(String key, String hash) {
        return new FlutterwaveCardProcessor(new GatewayProperties.Flutterwave(true, api.baseUrl(), key, hash, null, null,
                "payments@example.com", true, true, Duration.ofSeconds(1), Duration.ofSeconds(2)),
                Duration.ofMinutes(30), RestClient.builder(), JsonMapper.builder().build());
    }

    @Test
    void keysArePerEnvironmentAndBothHalvesAreNeeded() {
        assertThat(adapter.platformCredentials(ApiEnvironment.TEST)).contains(CREDS);
        assertThat(adapter.platformCredentials(ApiEnvironment.LIVE)).isEmpty();
    }

    @Test
    void withoutAPageThePaymentCannotStart() {
        api.stubFor(post(urlEqualTo("/v3/payments")).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"status\":\"error\",\"message\":\"Invalid currency\",\"data\":null}")));
        assertThatThrownBy(() -> adapter.createHostedPayment(request(), CREDS))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.kind()).isEqualTo(ProviderException.Kind.REJECTED))
                .hasMessageContaining("Invalid currency");
    }

    @Test
    void statusIsReadByReference() {
        verify("successful", 200);
        var ok = adapter.checkStatus("ref-1", CREDS);
        assertThat(ok.outcome()).isEqualTo(ProviderOutcome.SUCCESSFUL);
        assertThat(ok.processorTransactionId()).isEqualTo("4242");
        assertThat(ok.amount()).isEqualTo(5000);
        assertThat(ok.card().brand()).isEqualTo("VISA");
        assertThat(ok.card().last4()).isEqualTo("1111");

        // Declined: the payer may still try another card on the page.
        verify("failed", 200);
        assertThat(adapter.checkStatus("ref-1", CREDS).outcome()).isEqualTo(ProviderOutcome.PENDING);

        // Nothing paid under the reference yet.
        api.stubFor(get(urlPathEqualTo("/v3/transactions/verify_by_reference")).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"status\":\"error\",\"message\":\"No transaction was found\",\"data\":null}")));
        assertThat(adapter.checkStatus("ref-1", CREDS).outcome()).isEqualTo(ProviderOutcome.NOT_FOUND);

        // Flutterwave down: ask again later.
        api.stubFor(get(urlPathEqualTo("/v3/transactions/verify_by_reference")).willReturn(aResponse().withStatus(502)));
        assertThatThrownBy(() -> adapter.checkStatus("ref-1", CREDS))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.kind()).isEqualTo(ProviderException.Kind.UNAVAILABLE));
    }

    @Test
    void onlyChargeCompletedWebhooksWithTheRightHashCount() {
        String charge = "{\"event\":\"charge.completed\",\"data\":{\"id\":1,\"tx_ref\":\"ref-1\",\"status\":\"successful\"}}";
        assertThat(adapter.readNotification(new InboundNotification(Map.of(), charge)))
                .hasValueSatisfying(n -> assertThat(n.reference()).isEqualTo("ref-1"));
        assertThat(adapter.readNotification(new InboundNotification(Map.of(),
                "{\"event\":\"transfer.completed\",\"data\":{}}"))).isEmpty();
        assertThat(adapter.isAuthentic(new InboundNotification(Map.of("verif-hash", "hash"), charge), CREDS)).isTrue();
        assertThat(adapter.isAuthentic(new InboundNotification(Map.of("verif-hash", "hasH"), charge), CREDS)).isFalse();
        assertThat(adapter.isAuthentic(new InboundNotification(Map.of(), charge), CREDS)).isFalse();
    }

    @Test
    void aSettlementWithStampDutyStillAddsUp() {
        var s = new FlutterwaveCardProcessor.Settlement("9", "completed", "UGX", LocalDate.of(2026, 11, 28), 30_000,
                1_440, 0, 0, 0, 50, 28_510, "STB-1", List.of(
                new FlutterwaveCardProcessor.SettlementTransaction("a", "1", 20_000, 19_040),
                new FlutterwaveCardProcessor.SettlementTransaction("b", "2", 10_000, 9_520)));
        CardSettlements.NewSettlement n = FlutterwaveSync.toNew(s);
        long gross = n.lines().stream().mapToLong(CardSettlements.NewLine::amount).sum();
        long fees = n.lines().stream().mapToLong(CardSettlements.NewLine::fee).sum();
        assertThat(gross).isEqualTo(30_000);
        assertThat(fees).isEqualTo(1_440);
        assertThat(n.chargebackFees()).isEqualTo(50); // the stamp duty, so it comes to the net
        assertThat(gross - fees - n.chargebackFees() - n.refunds() - n.chargebacks()).isEqualTo(n.net());
    }

    private void verify(String status, int http) {
        api.stubFor(get(urlPathEqualTo("/v3/transactions/verify_by_reference")).willReturn(aResponse().withStatus(http)
                .withHeader("Content-Type", "application/json").withBody("""
                        {"status":"success","data":{"id":4242,"tx_ref":"ref-1","amount":5000,"currency":"UGX",
                         "status":"%s","card":{"first_6digits":"411111","last_4digits":"1111","type":"VISA"}}}
                        """.formatted(status))));
    }

    private static HostedPaymentRequest request() {
        return new HostedPaymentRequest(UUID.randomUUID(), "ref-1", 5000, "UGX", "Order", "Shop",
                "https://pay.example/return", null);
    }
}
