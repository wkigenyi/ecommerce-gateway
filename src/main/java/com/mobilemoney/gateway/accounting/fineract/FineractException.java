package com.mobilemoney.gateway.accounting.fineract;

/**
 * A Fineract call that failed: an HTTP error from Fineract ({@code status} > 0, with its JSON error body) or a
 * network error ({@code status} 0).
 */
public class FineractException extends RuntimeException {

    private final int status;
    private final String body;
    private final boolean notFineract;
    private final boolean held;

    public FineractException(String message, int status, String body) {
        this(message, status, body, false);
    }

    /** {@code notFineract}: something answered, but not Fineract's API (another website, a wrong path, a proxy). */
    FineractException(String message, int status, String body, boolean notFineract) {
        this(message, status, body, notFineract, false);
    }

    private FineractException(String message, int status, String body, boolean notFineract, boolean held) {
        super(message);
        this.status = status;
        this.body = body;
        this.notFineract = notFineract;
        this.held = held;
    }

    /** Fineract did not do it: maker-checker applies to the request, and a second person has not approved it. */
    static FineractException held(String message, int status, String body) {
        return new FineractException(message, status, body, false, true);
    }

    public FineractException(String message, Throwable cause) {
        super(message, cause);
        this.status = 0;
        this.body = "";
        this.notFineract = false;
        this.held = false;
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

    /**
     * The request was held for a second approver, so nothing has changed in Fineract. Do not repeat it by itself: a
     * repeat can leave the approver a second request for the same thing. A person approves it, then retries here.
     */
    public boolean held() {
        return held;
    }

    /** Network errors and 5xx may succeed on retry; 4xx (Fineract also uses 403 for rule violations) will not, unless
     * the answer wasn't Fineract's: the request then never reached it. */
    public boolean retryable() {
        return !held && (status == 0 || status >= 500 || notFineract);
    }
}
