package com.mobilemoney.gateway.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MerchantCodesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Kampala Books | kampala-books
            Kampala Books (U) Ltd. | kampala-books
            Kampala Books SMC Limited | kampala-books
            Nile Trading Co. Ltd | nile-trading
            Nile Trading Company | nile-trading-company
            Mama's Kitchen & Café | mamas-kitchen-and-cafe
            Limited Editions | limited-editions
            MK Ltd | mk-ltd
            Limited | limited
            24/7 Pharmacy | 24-7-pharmacy
            The Very Long Name Of A Kampala Wholesale Supermarket | the-very-long-name-of-a-kampala
            """)
    void readsTheCodeFromTheName(String name, String code) {
        assertThat(MerchantCodes.fromName(name)).isEqualTo(code);
        assertThat(MerchantCodes.isValid(code)).isTrue();
    }

    @Test
    void cutsAWordThatIsTooLong() {
        assertThat(MerchantCodes.fromName("a".repeat(100))).hasSize(MerchantCodes.MAX_FROM_NAME);
    }

    @Test
    void someNamesGiveNone() {
        assertThat(MerchantCodes.fromName("MK")).isNull();
        assertThat(MerchantCodes.fromName("北京书店")).isNull();
        assertThat(MerchantCodes.fromName("!!!")).isNull();
    }
}
