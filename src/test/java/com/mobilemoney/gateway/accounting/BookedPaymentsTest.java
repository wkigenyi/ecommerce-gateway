package com.mobilemoney.gateway.accounting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.ApiEnvironment;

/** Test money in the books and real money never go together. */
class BookedPaymentsTest {

    @Test
    void refusesToStartWithAProviderThatMovesRealMoney() {
        refused("MTN_TARGET_ENVIRONMENT", Map.of("gateway.providers.mtn.enabled", "true",
                "gateway.providers.mtn.target-environment", "mtnuganda"));
        refused("MTN_TARGET_ENVIRONMENT", Map.of("gateway.providers.mtn-disbursement.enabled", "true",
                "gateway.providers.mtn.target-environment", "mtnuganda"));
        refused("AIRTEL_BASE_URL", Map.of("gateway.providers.airtel.enabled", "true",
                "gateway.providers.airtel.base-url", "https://openapi.airtel.africa"));
        refused("FLUTTERWAVE_LIVE_SECRET_KEY", Map.of("gateway.providers.flutterwave.enabled", "true",
                "gateway.providers.flutterwave.live-secret-key", "a-live-key"));
    }

    @Test
    void acceptsSandboxesAndProvidersThatAreOff() {
        assertThatCode(() -> on(Map.of("gateway.providers.mtn.enabled", "true",
                "gateway.providers.airtel.enabled", "true",
                "gateway.providers.airtel.base-url", "https://openapiuat.airtel.africa",
                "gateway.providers.flutterwave.enabled", "true",
                "gateway.providers.flutterwave.test-secret-key", "a-test-key",
                "gateway.providers.flutterwave.live-secret-key", ""))).doesNotThrowAnyException();
        assertThatCode(() -> on(Map.of("gateway.providers.mtn.target-environment", "mtnuganda")))
                .doesNotThrowAnyException();
    }

    @Test
    void normallyOnlyRealLivePaymentsCount() {
        BookedPayments off = new BookedPayments(false, props(Map.of("gateway.providers.mtn.enabled", "true",
                "gateway.providers.mtn.target-environment", "mtnuganda")), null);
        assertThat(off.includes(ApiEnvironment.LIVE, false)).isTrue();
        assertThat(off.includes(ApiEnvironment.LIVE, true)).isFalse();
        assertThat(off.includes(ApiEnvironment.TEST, false)).isFalse();
        assertThat(off.billingApplies(ApiEnvironment.TEST)).isFalse();
        assertThat(on(Map.of()).includes(ApiEnvironment.TEST, true)).isTrue();
    }

    private static void refused(String setting, Map<String, String> settings) {
        assertThatThrownBy(() -> on(settings)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOK_TEST_PAYMENTS").hasMessageContaining(setting)
                .hasMessageNotContaining("a-live-key");
    }

    private static BookedPayments on(Map<String, String> settings) {
        return new BookedPayments(true, props(settings), null);
    }

    private static GatewayProperties props(Map<String, String> settings) {
        var all = new java.util.HashMap<>(settings);
        all.put("gateway.public-base-url", "http://localhost");
        return new Binder(new MapConfigurationPropertySource(all)).bind("gateway", GatewayProperties.class).get();
    }
}
