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
    BILLING_BLOCKED(HttpStatus.PAYMENT_REQUIRED),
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
