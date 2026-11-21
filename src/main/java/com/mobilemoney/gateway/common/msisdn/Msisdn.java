package com.mobilemoney.gateway.common.msisdn;

import java.util.regex.Pattern;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * A Ugandan mobile number in international format without '+', e.g. {@code 256772123456}.
 * Accepts {@code 0772123456}, {@code 772123456}, {@code +256 772 123 456}, {@code 256772123456}.
 */
public record Msisdn(String value) {

    public static final String UG_COUNTRY_CODE = "256";
    private static final Pattern UG_MOBILE = Pattern.compile("^2567\\d{8}$");

    public Msisdn {
        if (value == null || !UG_MOBILE.matcher(value).matches()) {
            throw new ApiException(ErrorCode.INVALID_MSISDN, "Invalid Uganda mobile number");
        }
    }

    public static Msisdn parse(String raw) {
        if (raw == null) {
            throw new ApiException(ErrorCode.INVALID_MSISDN, "Mobile number is required");
        }
        String digits = raw.replaceAll("[\\s\\-()]", "");
        if (digits.startsWith("+")) {
            digits = digits.substring(1);
        }
        if (!digits.chars().allMatch(Character::isDigit)) {
            throw new ApiException(ErrorCode.INVALID_MSISDN, "Invalid Uganda mobile number");
        }
        if (digits.startsWith("0") && digits.length() == 10) {
            digits = UG_COUNTRY_CODE + digits.substring(1);
        } else if (digits.length() == 9) {
            digits = UG_COUNTRY_CODE + digits;
        }
        return new Msisdn(digits);
    }

    /** National significant number without country code, e.g. {@code 772123456} (Airtel format). */
    public String nationalNumber() {
        return value.substring(UG_COUNTRY_CODE.length());
    }

    /** Masked for logs and dashboards, e.g. {@code 256772***456}. */
    public String masked() {
        return value.substring(0, 6) + "***" + value.substring(value.length() - 3);
    }

    @Override
    public String toString() {
        return masked();
    }
}
