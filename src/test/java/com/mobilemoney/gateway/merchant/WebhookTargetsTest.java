package com.mobilemoney.gateway.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;

class WebhookTargetsTest {

    private final WebhookTargets targets = new WebhookTargets(props(false));

    public static GatewayProperties props(boolean allowLocal) {
        return new GatewayProperties(null, null, null, null,
                new GatewayProperties.Webhooks(Duration.ofSeconds(2), Duration.ofSeconds(1), List.of(),
                        Duration.ofMinutes(1), Duration.ofSeconds(5), 10, allowLocal),
                null, null, null, null, null, null, null, null, null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.0.0.5", "172.17.0.1", "192.168.1.10", "169.254.169.254", "0.0.0.0",
            "100.64.0.1", "192.0.0.8", "198.18.0.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
            "::1", "::", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1",
            "::127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::", "2001:0:7f00:1::"})
    void internalAddressesAreNotPublic(String address) throws Exception {
        assertThat(WebhookTargets.isPublic(InetAddress.getByName(address))).isFalse();
        assertThatThrownBy(() -> targets.resolve(address)).isInstanceOf(WebhookTargets.RefusedAddressException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "102.134.1.1", "100.63.255.255", "100.128.0.1", "172.32.0.1", "192.169.0.1",
            "198.20.0.1", "223.255.255.255", "2a00:1450:4009::200e", "2606:4700::1111"})
    void publicAddressesAre(String address) throws Exception {
        assertThat(WebhookTargets.isPublic(InetAddress.getByName(address))).isTrue();
        assertThatCode(() -> targets.resolve(address)).doesNotThrowAnyException();
    }

    /** Including the other spellings of an IPv4 address. */
    @ParameterizedTest
    @ValueSource(strings = {"https://127.0.0.1/x", "https://2130706433/x", "https://127.1/x", "https://0x7f000001/x",
            "https://0x7f.0.0.1/x", "https://[::1]/x", "https://[::ffff:10.0.0.1]/x", "https://localhost/x",
            "https://LOCALHOST./x", "https://postgres:5432/x", "https://host.docker.internal:8090/x",
            "https://printer.local/x", "https://a.localhost/x"})
    void internalUrlsAreRefusedWhenSaved(String url) {
        assertThatThrownBy(() -> targets.normalize("webhookUrl", url, false)).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).fields()).containsKey("webhookUrl"));
    }

    @Test
    void liveNeedsHttpsAndTestDoesNot() {
        assertThat(targets.normalize("u", " https://shop.example.com/hooks ", true))
                .isEqualTo("https://shop.example.com/hooks");
        assertThat(targets.problem("http://shop.example.com/hooks", false)).isNull();
        assertThat(targets.problem("http://shop.example.com/hooks", true)).contains("https");
        assertThat(targets.normalize("u", " ", true)).isNull();
    }

    @Test
    void developmentMayUseLocalUrls() throws Exception {
        WebhookTargets dev = new WebhookTargets(props(true));
        assertThat(dev.problem("http://localhost:3000/hooks", true)).isNull();
        assertThat(dev.resolve("127.0.0.1")).hasSize(1);
    }
}
