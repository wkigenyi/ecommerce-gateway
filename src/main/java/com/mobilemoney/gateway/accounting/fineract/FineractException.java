package com.mobilemoney.gateway.accounting.fineract;

/**
 * A Fineract call that failed: an HTTP error from Fineract ({@code status} > 0, with its JSON error body) or a
 * network error ({@code status} 0).
 */
public class FineractException extends RuntimeException {

    private final int status;
    private final String body;

    public FineractException(String message, int status, String body) {
        super(message);
        this.status = status;
        this.body = body;
    }

    public FineractException(String message, Throwable cause) {
        super(message, cause);
        this.status = 0;
        this.body = "";
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }

    /** Network errors and 5xx may succeed on retry; 4xx (Fineract also uses 403 for rule violations) will not. */
    public boolean retryable() {
        return status == 0 || status >= 500;
    }
}
