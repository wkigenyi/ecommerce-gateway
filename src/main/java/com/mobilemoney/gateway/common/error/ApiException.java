package com.mobilemoney.gateway.common.error;

import java.util.Map;

public class ApiException extends RuntimeException {

    private final ErrorCode code;
    private final Map<String, String> fields;

    public ApiException(ErrorCode code, String message) {
        this(code, message, (Map<String, String>) null);
    }

    public ApiException(ErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.fields = null;
    }

    private ApiException(ErrorCode code, String message, Map<String, String> fields) {
        super(message);
        this.code = code;
        this.fields = fields;
    }

    public ErrorCode code() {
        return code;
    }

    /** The request fields at fault and what is wrong with each ({@code fields} in the problem body), or null. */
    public Map<String, String> fields() {
        return fields;
    }

    public static ApiException notFound(String what) {
        return new ApiException(ErrorCode.NOT_FOUND, what + " not found");
    }

    /** A refusal that belongs under one field of the request. */
    public static ApiException forField(ErrorCode code, String field, String message) {
        return new ApiException(code, message, Map.of(field, message));
    }

    /** VALIDATION_FAILED for one field, shaped like a failed bean validation. */
    public static ApiException invalidField(String field, String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "Request validation failed", Map.of(field, message));
    }
}
