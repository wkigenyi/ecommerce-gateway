package com.mobilemoney.gateway.common.contact;

import java.util.regex.Pattern;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.msisdn.Msisdn;

/** Checks an email address or phone number given as a contact; a bad one is refused under its request field. */
public final class ContactDetails {

    private static final int MAX_EMAIL = 254;
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");

    private ContactDetails() {}

    /** Trimmed, or null when blank. */
    public static String email(String field, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String email = raw.trim();
        if (email.length() > MAX_EMAIL || !EMAIL.matcher(email).matches()) {
            throw ApiException.invalidField(field, "must be an email address");
        }
        return email;
    }

    /** A Ugandan mobile number as 256XXXXXXXXX, or null when blank. */
    public static String phone(String field, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Msisdn.parse(raw).value();
        } catch (ApiException e) {
            throw ApiException.invalidField(field, "must be a mobile number");
        }
    }
}
