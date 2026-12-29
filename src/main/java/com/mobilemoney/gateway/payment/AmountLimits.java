package com.mobilemoney.gateway.payment;

/** The smallest and largest payment accepted, both included, in whole units of the currency. */
public record AmountLimits(long min, long max) {

    /** {@code merchantMax}: the merchant's own maximum, or null. It can only lower the platform's. */
    static AmountLimits of(long min, long max, Long merchantMax) {
        return new AmountLimits(min, merchantMax == null ? max : Math.min(max, merchantMax));
    }

    boolean allows(long amount) {
        return amount >= min && amount <= max;
    }
}
