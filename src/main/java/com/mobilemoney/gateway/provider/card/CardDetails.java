package com.mobilemoney.gateway.provider.card;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Everything the gateway keeps about a card: its brand and its last four digits, as the processor reports them.
 * The type cannot hold more of a card number than that, so an adapter that maps the wrong field fails here
 * rather than storing it.
 *
 * @param brand upper case, e.g. {@code VISA}, {@code MASTERCARD}
 * @param last4 exactly four digits
 */
public record CardDetails(String brand, String last4) {

    private static final Pattern BRAND = Pattern.compile("^[A-Z][A-Z_]{0,31}$");
    private static final Pattern LAST4 = Pattern.compile("^[0-9]{4}$");

    public CardDetails {
        if (brand == null || !BRAND.matcher(brand).matches()) {
            throw new IllegalArgumentException("Not a card brand");
        }
        if (last4 == null || !LAST4.matcher(last4).matches()) {
            throw new IllegalArgumentException("Card last4 must be exactly four digits");
        }
    }

    /**
     * For adapters: the processor's brand name and last four digits, or null when either is missing or is not
     * what it should be (so a processor that sends something longer is ignored, not stored).
     */
    public static CardDetails ofNullable(String brand, String last4) {
        if (brand == null || last4 == null) {
            return null;
        }
        String b = brand.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
        String l = last4.trim();
        return BRAND.matcher(b).matches() && LAST4.matcher(l).matches() ? new CardDetails(b, l) : null;
    }
}
