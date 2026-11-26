package com.mobilemoney.gateway.common.logging;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Last line of defence against personal data and secrets in logs. Code should already log masked values
 * ({@code Msisdn.toString()} is masked, credential records hide their secrets); this catches what slips through,
 * such as provider error bodies or exception messages.
 *
 * <ul>
 *   <li>Uganda mobile numbers: {@code 256772123456}, {@code +256 772 123 456}, {@code 0772123456} → {@code 256772***456}</li>
 *   <li>Gateway API keys and webhook secrets: {@code mk_live_abcd…} → {@code mk_live_abcd***}</li>
 *   <li>Bearer / Basic authorization values</li>
 *   <li>JSON or key=value fields named like secrets (apiKey, clientSecret, password, token, …) or like card
 *       details (cvv, cvc, cardNumber)</li>
 *   <li>Card numbers: 13 to 19 digits with a known scheme's prefix and length, passing the Luhn check →
 *       {@code ************4242}. The gateway never takes
 *       or stores one; this is for a processor's error text or a merchant's mistaken request</li>
 * </ul>
 */
public final class PiiMasker {

    private PiiMasker() {}

    // 256 + 9 digits starting with 7, optionally "+", spaces or dashes between groups; or national 07xxxxxxxx.
    // Not preceded/followed by another digit, so ids and amounts are left alone.
    private static final Pattern UG_MSISDN = Pattern.compile(
            "(?<!\\d)(?:\\+?256[\\s-]?(7\\d{2})[\\s-]?(\\d{3})[\\s-]?(\\d{3})|0(7\\d{2})(\\d{3})(\\d{3}))(?!\\d)");

    private static final Pattern GATEWAY_SECRET = Pattern.compile("\\b((?:mk_(?:test|live)|whsec)_[A-Za-z0-9]{4})[A-Za-z0-9_-]+");

    private static final Pattern AUTH_HEADER = Pattern.compile("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}");

    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)(\"?(?:api[_-]?key|client[_-]?secret|secret|password|access[_-]?token|refresh[_-]?token"
                    + "|subscription[_-]?key|callback[_-]?hash[_-]?key|pin|verif-hash"
                    + "|cvv2?|cvc2?|card[_-]?number)\"?\\s*[:=]\\s*\"?)"
                    + "([^\"\\s,}&]+)");

    // A run of 13 to 19 digits, optionally in groups split by single spaces or dashes, that starts like a card
    // number (2 to 6) and is not part of a longer number, word or id. Masked only when it passes the Luhn check.
    private static final Pattern CARD_NUMBER = Pattern.compile("(?<![\\w-])[2-6]\\d(?:[ -]?\\d){11,17}(?![\\w-])");

    public static String mask(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String s = maskCardNumbers(value);
        s = maskMsisdns(s);
        s = GATEWAY_SECRET.matcher(s).replaceAll("$1***");
        s = AUTH_HEADER.matcher(s).replaceAll("$1 ***");
        s = SECRET_FIELD.matcher(s).replaceAll("$1***");
        return s;
    }

    /** The gateway never handles card numbers; should one reach a log line anyway, only its last four digits stay. */
    private static String maskCardNumbers(String value) {
        Matcher m = CARD_NUMBER.matcher(value);
        if (!m.find()) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        do {
            String digits = m.group().replaceAll("[ -]", "");
            m.appendReplacement(out, looksLikeACard(digits) && passesLuhn(digits)
                    ? "************" + digits.substring(digits.length() - 4)
                    : Matcher.quoteReplacement(m.group()));
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    /**
     * Whether the digits start like a card of a known scheme and have a length that scheme issues. Luhn alone
     * passes one number in ten, so without this, provider transaction ids and other numeric references in the
     * logs would often be masked too.
     */
    static boolean looksLikeACard(String digits) {
        int len = digits.length();
        int p2 = Integer.parseInt(digits.substring(0, 2));
        int p3 = Integer.parseInt(digits.substring(0, 3));
        int p4 = Integer.parseInt(digits.substring(0, 4));
        int p6 = Integer.parseInt(digits.substring(0, 6));
        if (digits.charAt(0) == '4') {                                   // Visa
            return len == 13 || len == 16 || len == 19;
        }
        if ((p2 >= 51 && p2 <= 55) || (p4 >= 2221 && p4 <= 2720)) {      // Mastercard
            return len == 16;
        }
        if (p2 == 34 || p2 == 37) {                                      // American Express
            return len == 15;
        }
        if (p2 == 36 || p2 == 38 || p2 == 39 || (p3 >= 300 && p3 <= 305)) { // Diners Club
            return len >= 14 && len <= 19;
        }
        if (p4 >= 3528 && p4 <= 3589) {                                  // JCB
            return len >= 16 && len <= 19;
        }
        if (p4 == 6011 || p2 == 65 || (p3 >= 644 && p3 <= 649) || p2 == 62) { // Discover, UnionPay, Verve 65
            return len >= 16 && len <= 19;
        }
        if (p4 == 5061 || (p6 >= 507865 && p6 <= 507964)) {              // Verve
            return len == 16 || len == 18 || len == 19;
        }
        return switch (p4) {                                             // Maestro
            case 5018, 5020, 5038, 5893, 6304, 6759, 6761, 6762, 6763 -> len >= 13 && len <= 19;
            default -> false;
        };
    }

    private static boolean passesLuhn(String digits) {
        int sum = 0;
        boolean dbl = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (dbl) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            dbl = !dbl;
        }
        return sum % 10 == 0;
    }

    private static String maskMsisdns(String value) {
        Matcher m = UG_MSISDN.matcher(value);
        if (!m.find()) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        do {
            boolean international = m.group(1) != null;
            String prefix = international ? m.group(1) : m.group(4);
            String last = international ? m.group(3) : m.group(6);
            m.appendReplacement(out, "256" + prefix + "***" + last);
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }
}
