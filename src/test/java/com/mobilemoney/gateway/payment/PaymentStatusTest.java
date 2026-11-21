package com.mobilemoney.gateway.payment;

import static com.mobilemoney.gateway.payment.PaymentStatus.CREATED;
import static com.mobilemoney.gateway.payment.PaymentStatus.EXPIRED;
import static com.mobilemoney.gateway.payment.PaymentStatus.FAILED;
import static com.mobilemoney.gateway.payment.PaymentStatus.PENDING;
import static com.mobilemoney.gateway.payment.PaymentStatus.SUCCESSFUL;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PaymentStatusTest {

    @Test
    void allowedTransitions() {
        assertThat(CREATED.canTransitionTo(PENDING)).isTrue();
        assertThat(CREATED.canTransitionTo(FAILED)).isTrue();
        assertThat(CREATED.canTransitionTo(SUCCESSFUL)).isTrue();
        assertThat(PENDING.canTransitionTo(SUCCESSFUL)).isTrue();
        assertThat(PENDING.canTransitionTo(FAILED)).isTrue();
        assertThat(PENDING.canTransitionTo(EXPIRED)).isTrue();
        // A late provider result overrides an expiry.
        assertThat(EXPIRED.canTransitionTo(SUCCESSFUL)).isTrue();
        assertThat(EXPIRED.canTransitionTo(FAILED)).isTrue();
    }

    @Test
    void finalStatusesNeverChange() {
        for (PaymentStatus target : PaymentStatus.values()) {
            assertThat(SUCCESSFUL.canTransitionTo(target)).isFalse();
            assertThat(FAILED.canTransitionTo(target)).isFalse();
        }
        assertThat(PENDING.canTransitionTo(CREATED)).isFalse();
        assertThat(CREATED.canTransitionTo(EXPIRED)).isFalse();
        assertThat(EXPIRED.canTransitionTo(PENDING)).isFalse();
    }
}
