package com.mobilemoney.gateway.common.msisdn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.mobilemoney.gateway.common.error.ApiException;

class MsisdnTest {

    @ParameterizedTest
    @ValueSource(strings = {"0772123456", "772123456", "256772123456", "+256772123456", "+256 772 123-456"})
    void normalisesToInternationalFormat(String raw) {
        Msisdn m = Msisdn.parse(raw);
        assertThat(m.value()).isEqualTo("256772123456");
        assertThat(m.nationalNumber()).isEqualTo("772123456");
        assertThat(m.masked()).isEqualTo("256772***456");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "12345", "0412123456", "254712345678", "25677212345a", "07721234567"})
    void rejectsInvalidNumbers(String raw) {
        assertThatThrownBy(() -> Msisdn.parse(raw)).isInstanceOf(ApiException.class);
    }
}
