package com.mobilemoney.gateway.ui.query;

import java.time.ZoneId;

import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.msisdn.Msisdn;

/** Shared formatting for the web UI API: the reporting time zone, masked phone numbers and pretty JSON. */
@Component
public class Fmt {

    private final ZoneId zone;
    private final JsonMapper json;

    public Fmt(GatewayProperties props, JsonMapper json) {
        this.zone = props.dashboard() == null || props.dashboard().zone() == null
                ? ZoneId.of("Africa/Kampala") : props.dashboard().zone();
        this.json = json;
    }

    /** Zone that date filters and "today" totals are evaluated in. */
    public ZoneId zone() {
        return zone;
    }

    /**
     * Customer phone numbers are personal data, so the web UI only gets them masked. Null (a card payment has no
     * number) stays null.
     */
    public String msisdn(String value) {
        if (value == null) {
            return null;
        }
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
}
