package com.mobilemoney.gateway.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WebhookSignerTest {

    static final String SECRET = "whsec_test_secret";
    static final String BODY = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}";
    static final long T = 1_700_000_000L;

    @Test
    void matchesIndependentHmacVector() {
        // printf '%s' '1700000000.{"id":"evt_1","type":"payment.succeeded"}' | openssl dgst -sha256 -hmac whsec_test_secret
        assertThat(WebhookSigner.sign(SECRET, T, BODY))
                .isEqualTo("t=1700000000,v1=0a731970e30844c135c2ba545c0b030783248e5151afff97d4b4cac22ffa7321");
    }

    @Test
    void verifiesValidSignatureWithinTolerance() {
        String header = WebhookSigner.sign(SECRET, T, BODY);
        assertThat(WebhookSigner.verify(header, SECRET, BODY, T + 60, 300)).isTrue();
    }

    @Test
    void rejectsTamperingWrongSecretAndReplays() {
        String header = WebhookSigner.sign(SECRET, T, BODY);
        assertThat(WebhookSigner.verify(header, SECRET, BODY.replace("succeeded", "failed"), T, 300)).isFalse();
        assertThat(WebhookSigner.verify(header, "whsec_other", BODY, T, 300)).isFalse();
        assertThat(WebhookSigner.verify(header, SECRET, BODY, T + 301, 300)).isFalse();
        assertThat(WebhookSigner.verify(null, SECRET, BODY, T, 300)).isFalse();
        assertThat(WebhookSigner.verify("t=abc,v1=00", SECRET, BODY, T, 300)).isFalse();
    }
}
