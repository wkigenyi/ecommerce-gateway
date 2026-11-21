package com.mobilemoney.gateway.web;

import java.text.NumberFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.msisdn.Msisdn;

/** Formatting helpers for templates, used as {@code ${@fmt.money(...)}}. */
@Component("fmt")
public class Fmt {

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss", Locale.UK);
    private static final DateTimeFormatter DATE_TIME_SHORT = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.UK);

    private final ZoneId zone;
    private final JsonMapper json;

    public Fmt(GatewayProperties props, JsonMapper json) {
        this.zone = props.dashboard() == null || props.dashboard().zone() == null
                ? ZoneId.of("Africa/Kampala") : props.dashboard().zone();
        this.json = json;
    }

    public ZoneId zone() {
        return zone;
    }

    /** UGX has no minor unit, so amounts are whole numbers: {@code UGX 12,500}. */
    public String money(long amount, String currency) {
        return (currency == null ? "" : currency + " ") + NumberFormat.getIntegerInstance(Locale.UK).format(amount);
    }

    public String number(long n) {
        return NumberFormat.getIntegerInstance(Locale.UK).format(n);
    }

    public String dateTime(Instant instant) {
        return instant == null ? "" : DATE_TIME.format(instant.atZone(zone));
    }

    public String dateTimeShort(Instant instant) {
        return instant == null ? "" : DATE_TIME_SHORT.format(instant.atZone(zone));
    }

    /** ISO-8601 for {@code <time datetime>} attributes. */
    public String iso(Instant instant) {
        return instant == null ? "" : instant.toString();
    }

    /** Customer phone numbers are personal data, so the dashboard only shows them masked. */
    public String msisdn(String value) {
        try {
            return new Msisdn(value).masked();
        } catch (ApiException e) {
            return value == null || value.length() < 6 ? "***" : value.substring(0, 3) + "***";
        }
    }

    public String prettyJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return json.writerWithDefaultPrettyPrinter().writeValueAsString(json.readTree(raw));
        } catch (RuntimeException e) {
            return raw;
        }
    }

    /** CSS modifier for a payment or webhook status badge. */
    public String tone(Object status) {
        return switch (String.valueOf(status)) {
            case "SUCCESSFUL", "DELIVERED", "ACTIVE" -> "ok";
            case "FAILED", "DEAD", "SUSPENDED" -> "bad";
            case "EXPIRED" -> "warn";
            default -> "pending";
        };
    }
}
