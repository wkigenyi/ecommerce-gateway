package com.mobilemoney.gateway.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.ProviderCredentialService;
import com.mobilemoney.gateway.provider.PaymentProvider;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderRegistry;

/** What the gateway refuses to start with when a network's TEST payments go to its sandbox. */
class SandboxForTestPaymentsTest {

    private static final String MTN = "https://sandbox.momodeveloper.mtn.com";
    private static final String AIRTEL = "https://openapiuat.airtel.africa";

    @Test
    void startsWithTheSandboxAddressesAndKeys() {
        assertThatCode(() -> start(mtn(MTN, "sandbox", "key"), airtel(AIRTEL, "secret"), ProviderCode.MTN,
                ProviderCode.AIRTEL)).doesNotThrowAnyException();
    }

    @Test
    void refusesMtnWithoutItsSandboxOrKeys() {
        assertMtnRefused(mtn("https://proxy.momoapi.mtn.com", "sandbox", "key"), "real wallets");
        assertMtnRefused(mtn("https://sandbox.momodeveloper.mtn.com.example.com", "sandbox", "key"), "real wallets");
        assertMtnRefused(mtn("", "sandbox", "key"), "MTN_BASE_URL");
        assertMtnRefused(mtn(MTN, "mtnuganda", "key"), "MTN_TARGET_ENVIRONMENT=sandbox");
        assertMtnRefused(mtn(MTN, "sandbox", ""), "MTN_API_KEY");
        assertThatThrownBy(() -> start(mtn(MTN, "sandbox", "key"), null)).hasMessageContaining("MTN_ENABLED=true");
    }

    @Test
    void refusesAirtelWithoutItsSandboxOrKeys() {
        assertThatThrownBy(() -> start(null, airtel("https://openapi.airtel.africa", "secret"), ProviderCode.AIRTEL))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("real wallets");
        assertThatThrownBy(() -> start(null, airtel(AIRTEL, " "), ProviderCode.AIRTEL))
                .hasMessageContaining("AIRTEL_CLIENT_SECRET");
        assertThatThrownBy(() -> start(null, airtel(AIRTEL, "secret"))).hasMessageContaining("AIRTEL_ENABLED=true");
    }

    private static void assertMtnRefused(GatewayProperties.Mtn mtn, String message) {
        assertThatThrownBy(() -> start(mtn, null, ProviderCode.MTN)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(message);
    }

    private static void start(GatewayProperties.Mtn mtn, GatewayProperties.Airtel airtel, ProviderCode... enabled) {
        GatewayProperties props = mock(GatewayProperties.class);
        when(props.providers()).thenReturn(new GatewayProperties.Providers(null, mtn, airtel, null, null));
        List<PaymentProvider> adapters = Stream.of(enabled).map(code -> {
            PaymentProvider p = mock(PaymentProvider.class);
            when(p.code()).thenReturn(code);
            return p;
        }).toList();
        assertThat(new ProviderSelector(new ProviderRegistry(adapters), mock(ProviderCredentialService.class), props))
                .isNotNull();
    }

    private static GatewayProperties.Mtn mtn(String url, String target, String key) {
        return new GatewayProperties.Mtn(true, url, target, "EUR", "sub", "user", key, true, Duration.ofSeconds(1),
                Duration.ofSeconds(1));
    }

    private static GatewayProperties.Airtel airtel(String url, String secret) {
        return new GatewayProperties.Airtel(true, url, "UG", "UGX", "id", secret, null, true, Duration.ofSeconds(1),
                Duration.ofSeconds(1));
    }
}
