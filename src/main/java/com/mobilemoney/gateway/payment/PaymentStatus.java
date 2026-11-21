package com.mobilemoney.gateway.payment;

import java.util.EnumSet;
import java.util.Set;

/**
 * Payment lifecycle.
 *
 * <pre>
 * CREATED ──> PENDING ──> SUCCESSFUL
 *    │           │──────> FAILED
 *    │           └──────> EXPIRED ──> SUCCESSFUL | FAILED   (late provider result)
 *    └──> FAILED | SUCCESSFUL
 * </pre>
 *
 * EXPIRED means "we stopped waiting", not "no money moved": if the provider later reports a final result,
 * that result wins, so a customer who paid is never left recorded as unpaid.
 */
public enum PaymentStatus {
    CREATED,
    PENDING,
    SUCCESSFUL,
    FAILED,
    EXPIRED;

    private Set<PaymentStatus> next() {
        return switch (this) {
            case CREATED -> EnumSet.of(PENDING, SUCCESSFUL, FAILED);
            case PENDING -> EnumSet.of(SUCCESSFUL, FAILED, EXPIRED);
            case EXPIRED -> EnumSet.of(SUCCESSFUL, FAILED);
            case SUCCESSFUL, FAILED -> EnumSet.noneOf(PaymentStatus.class);
        };
    }

    public boolean canTransitionTo(PaymentStatus target) {
        return next().contains(target);
    }

    /** Final from the merchant's point of view (a webhook is sent). */
    public boolean isFinal() {
        return this == SUCCESSFUL || this == FAILED || this == EXPIRED;
    }

    /** Can never change again. */
    public boolean isTerminal() {
        return this == SUCCESSFUL || this == FAILED;
    }
}
