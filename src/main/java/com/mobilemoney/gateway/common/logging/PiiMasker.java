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
 *   <li>JSON or key=value fields named like secrets (apiKey, clientSecret, password, token, …)</li>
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
                    + "|subscription[_-]?key|callback[_-]?hash[_-]?key|pin)\"?\\s*[:=]\\s*\"?)([^\"\\s,}&]+)");

    public static String mask(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String s = maskMsisdns(value);
        s = GATEWAY_SECRET.matcher(s).replaceAll("$1***");
        s = AUTH_HEADER.matcher(s).replaceAll("$1 ***");
        s = SECRET_FIELD.matcher(s).replaceAll("$1***");
        return s;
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
