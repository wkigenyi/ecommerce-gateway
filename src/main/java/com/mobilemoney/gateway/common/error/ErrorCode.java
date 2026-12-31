package com.mobilemoney.gateway.common.error;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED),
    INVALID_MSISDN(HttpStatus.BAD_REQUEST),
    UNSUPPORTED_CURRENCY(HttpStatus.BAD_REQUEST),
    AMOUNT_LIMIT_EXCEEDED(HttpStatus.BAD_REQUEST),
    PROVIDER_NOT_DETECTED(HttpStatus.BAD_REQUEST),
    PROVIDER_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    ACCOUNTING_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    PROVIDER_REJECTED(HttpStatus.UNPROCESSABLE_CONTENT),
    PROVIDER_NOT_CONFIGURED(HttpStatus.UNPROCESSABLE_CONTENT),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT),
    DUPLICATE_REFERENCE(HttpStatus.CONFLICT),
    MERCHANT_SUSPENDED(HttpStatus.FORBIDDEN),
    /** A LIVE key was asked for while the merchant is still in test mode. */
    LIVE_NOT_APPROVED(HttpStatus.UNPROCESSABLE_CONTENT),
    BILLING_BLOCKED(HttpStatus.PAYMENT_REQUIRED),
    CHECKOUT_PAYMENT_PENDING(HttpStatus.CONFLICT),
    CHECKOUT_ALREADY_PAID(HttpStatus.CONFLICT),
    CHECKOUT_CLOSED(HttpStatus.GONE),
    CHECKOUT_ATTEMPTS_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS),
    /** The phone number was asked to pay from checkout links too often lately. */
    CHECKOUT_NUMBER_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    CHECKOUT_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    CHECKOUT_METHOD_NOT_OFFERED(HttpStatus.BAD_REQUEST),
    PAYMENT_METHOD_NOT_ENABLED(HttpStatus.UNPROCESSABLE_CONTENT),
    CARD_PAYMENTS_TEST_ONLY(HttpStatus.UNPROCESSABLE_CONTENT),
    REFUND_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT),
    /** A Fineract connection an admin tried to save or restore failed its checks: not reachable, refused, or other books. */
    CONNECTION_CHECK_FAILED(HttpStatus.UNPROCESSABLE_CONTENT),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    CONFLICT(HttpStatus.CONFLICT),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
