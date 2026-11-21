package com.mobilemoney.gateway.common.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonWriter;

class PiiMaskerTest {

    @Test
    void masksUgandanPhoneNumbersInAnyCommonFormat() {
        assertThat(PiiMasker.mask("payer 256772123456 declined")).isEqualTo("payer 256772***456 declined");
        assertThat(PiiMasker.mask("payer +256 772 123 456")).isEqualTo("payer 256772***456");
        assertThat(PiiMasker.mask("{\"msisdn\":\"0752123456\"}")).isEqualTo("{\"msisdn\":\"256752***456\"}");
        assertThat(PiiMasker.mask("partyId=256701234567&x=1")).isEqualTo("partyId=256701***567&x=1");
    }

    @Test
    void leavesOtherNumbersAlone() {
        assertThat(PiiMasker.mask("amount 5000000 ref 12345678901234")).isEqualTo("amount 5000000 ref 12345678901234");
        assertThat(PiiMasker.mask("already 256772***456")).isEqualTo("already 256772***456");
        // Longer digit runs are not phone numbers.
        assertThat(PiiMasker.mask("id 92567721234567")).isEqualTo("id 92567721234567");
    }

    @Test
    void masksSecretsAndCredentials() {
        assertThat(PiiMasker.mask("key mk_live_AbCdEfGhIjKlMnOpQrStUvWxYz0123"))
                .isEqualTo("key mk_live_AbCd***");
        assertThat(PiiMasker.mask("secret whsec_Zx9yZx9yZx9yZx9y")).isEqualTo("secret whsec_Zx9y***");
        assertThat(PiiMasker.mask("Authorization: Bearer eyJhbGciOiJSUzI1NiJ9.payload.sig"))
                .isEqualTo("Authorization: Bearer ***");
        assertThat(PiiMasker.mask("{\"client_secret\":\"s3cr3t-value\",\"grant_type\":\"client_credentials\"}"))
                .isEqualTo("{\"client_secret\":\"***\",\"grant_type\":\"client_credentials\"}");
        assertThat(PiiMasker.mask("apiKey=abc123def&apiUser=u1")).isEqualTo("apiKey=***&apiUser=u1");
        assertThat(PiiMasker.mask("\"pin\": \"1234\"")).isEqualTo("\"pin\": \"***\"");
    }

    @Test
    void nullAndEmptyPassThrough() {
        assertThat(PiiMasker.mask(null)).isNull();
        assertThat(PiiMasker.mask("")).isEmpty();
    }

    @Test
    void jsonCustomizerMasksEveryStringValue() {
        JsonWriter<Object> writer = JsonWriter.of(members -> {
            members.add("message", e -> "Payment from 256772123456 failed");
            members.add("mdc", e -> java.util.Map.of("auth", "Bearer abcdefghijklmnop"));
            members.add("level", e -> "INFO");
            new PiiMaskingJsonCustomizer().customize(members);
        });
        String json = writer.writeToString(new Object());
        assertThat(json).contains("256772***456").doesNotContain("256772123456")
                .contains("Bearer ***").doesNotContain("abcdefghijklmnop")
                .contains("\"level\":\"INFO\"");
    }
}
