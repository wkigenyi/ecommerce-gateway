package com.mobilemoney.gateway.common.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.common.config.GatewayProperties;

class SecretCipherTest {

    static final String KEY = "dGVzdC1vbmx5LWVuY3J5cHRpb24ta2V5LTMyLWJ5dGU=";

    static SecretCipher cipher(String key) {
        return new SecretCipher(new GatewayProperties(null, key, null, null, null, null, null, null, null, null, null, null, null, null, null));
    }

    @Test
    void roundTripsAndUsesRandomIv() {
        SecretCipher c = cipher(KEY);
        String a = c.encrypt("super-secret");
        String b = c.encrypt("super-secret");
        assertThat(a).isNotEqualTo(b);
        assertThat(c.decrypt(a)).isEqualTo("super-secret");
        assertThat(c.decrypt(b)).isEqualTo("super-secret");
    }

    @Test
    void detectsTampering() {
        SecretCipher c = cipher(KEY);
        char[] chars = c.encrypt("super-secret").toCharArray();
        chars[20] = chars[20] == 'A' ? 'B' : 'A';
        assertThatThrownBy(() -> c.decrypt(new String(chars))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void requiresKey() {
        assertThatThrownBy(() -> cipher("")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher("c2hvcnQ=")).isInstanceOf(IllegalStateException.class);
    }
}
