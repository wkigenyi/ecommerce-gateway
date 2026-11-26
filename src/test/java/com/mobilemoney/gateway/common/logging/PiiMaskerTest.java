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
    void masksCardNumbersAndCardSecurityCodes() {
        assertThat(PiiMasker.mask("card 4111111111111111 declined")).isEqualTo("card ************1111 declined");
        assertThat(PiiMasker.mask("card 5555 5555 5555 4444.")).isEqualTo("card ************4444.");
        assertThat(PiiMasker.mask("pan=4242-4242-4242-4242&x=1")).isEqualTo("pan=************4242&x=1");
        assertThat(PiiMasker.mask("{\"number\":\"378282246310005\"}")).isEqualTo("{\"number\":\"************0005\"}");
        assertThat(PiiMasker.mask("{\"cvv\":\"123\",\"card_number\":\"x\"}"))
                .isEqualTo("{\"cvv\":\"***\",\"card_number\":\"***\"}");
        assertThat(PiiMasker.mask("cvc=987&verif-hash=abcdef")).isEqualTo("cvc=***&verif-hash=***");
    }

    @Test
    void leavesLongNumbersThatAreNotCardNumbersAlone() {
        // Fails the Luhn check.
        assertThat(PiiMasker.mask("ref 4111111111111112")).isEqualTo("ref 4111111111111112");
        // Epoch milliseconds, ids and references are not card numbers.
        assertThat(PiiMasker.mask("at 1795260854000 took 12")).isEqualTo("at 1795260854000 took 12");
        assertThat(PiiMasker.mask("id 01a207e5-27b6-7a30-942a-bc0ef63af8fe"))
                .isEqualTo("id 01a207e5-27b6-7a30-942a-bc0ef63af8fe");
        assertThat(PiiMasker.mask("SO-4111111111111111")).isEqualTo("SO-4111111111111111");
        // Passes Luhn, but no card scheme issues numbers like these: a provider's transaction ids.
        assertThat(PiiMasker.mask("txn 5000000000005")).isEqualTo("txn 5000000000005");
        assertThat(PiiMasker.mask("txn 2000000000000006")).isEqualTo("txn 2000000000000006");
        // A Visa prefix at a length Visa doesn't issue.
        assertThat(PiiMasker.mask("txn 41111111111114")).isEqualTo("txn 41111111111114");
        // The brand and last four digits the gateway does keep.
        assertThat(PiiMasker.mask("VISA 4242")).isEqualTo("VISA 4242");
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
