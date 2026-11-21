package com.mobilemoney.gateway.provider;

public class ProviderException extends RuntimeException {

    public enum Kind {
        /** Provider definitively refused the request; nothing will happen on the customer's side. */
        REJECTED,
        /** Outcome unknown (timeout, connection error, 5xx). The request may or may not have been received. */
        UNAVAILABLE
    }

    private final Kind kind;
    private final String rawStatus;

    public ProviderException(Kind kind, String rawStatus, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.rawStatus = rawStatus;
    }

    public static ProviderException rejected(String rawStatus, String message) {
        return new ProviderException(Kind.REJECTED, rawStatus, message, null);
    }

    public static ProviderException unavailable(String message, Throwable cause) {
        return new ProviderException(Kind.UNAVAILABLE, "UNAVAILABLE", message, cause);
    }

    public Kind kind() {
        return kind;
    }

    public String rawStatus() {
        return rawStatus;
    }
}
