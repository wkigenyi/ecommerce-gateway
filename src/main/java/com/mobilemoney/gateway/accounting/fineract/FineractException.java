package com.mobilemoney.gateway.accounting.fineract;

/**
 * A Fineract call that failed: an HTTP error from Fineract ({@code status} > 0, with its JSON error body) or a
 * network error ({@code status} 0).
 */
public class FineractException extends RuntimeException {

    private final int status;
    private final String body;
    private final boolean notFineract;

    public FineractException(String message, int status, String body) {
        this(message, status, body, false);
    }

    /** {@code notFineract}: something answered, but not Fineract's API (another website, a wrong path, a proxy). */
    FineractException(String message, int status, String body, boolean notFineract) {
        super(message);
        this.status = status;
        this.body = body;
        this.notFineract = notFineract;
    }

    public FineractException(String message, Throwable cause) {
        super(message, cause);
        this.status = 0;
        this.body = "";
        this.notFineract = false;
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }

    public boolean notFineract() {
        return notFineract;
    }

    /** Network errors and 5xx may succeed on retry; 4xx (Fineract also uses 403 for rule violations) will not, unless
     * the answer wasn't Fineract's: the request then never reached it. */
    public boolean retryable() {
        return status == 0 || status >= 500 || notFineract;
    }
}
