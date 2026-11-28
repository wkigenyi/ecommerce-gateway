package com.mobilemoney.gateway.common.error;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * Renders errors for the JSON API as RFC 9457 problem details with a stable {@code code}. Only applies to
 * {@code @RestController}s, which is every controller in the gateway.
 */
@RestControllerAdvice(annotations = RestController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ProblemDetail handleApi(ApiException ex) {
        if (ex.code().status().is5xxServerError()) {
            log.warn("API error {}: {}", ex.code(), ex.getMessage(), ex);
        }
        ProblemDetail pd = problem(ex.code(), ex.getMessage());
        if (ex.fields() != null) {
            pd.setProperty("fields", ex.fields());
        }
        return pd;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ProblemDetail handleValidation(MethodArgumentNotValidException ex) {
        Map<String, String> fields = ex.getBindingResult().getFieldErrors().stream()
                .collect(Collectors.toMap(
                        fe -> fe.getField(),
                        fe -> String.valueOf(fe.getDefaultMessage()),
                        (a, b) -> a));
        ProblemDetail pd = problem(ErrorCode.VALIDATION_FAILED, "Request validation failed");
        pd.setProperty("fields", fields);
        return pd;
    }

    /**
     * A body that can't be read: malformed JSON, or a value of the wrong type (an unknown enum constant, text for a
     * number). The field and, for enums, the accepted values are named.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail handleUnreadable(HttpMessageNotReadableException ex) {
        for (Throwable t = ex.getCause(); t != null; t = t.getCause()) {
            if (t instanceof MismatchedInputException mie && !mie.getPath().isEmpty()) {
                String field = mie.getPath().stream()
                        .map(r -> r.getPropertyName() != null ? r.getPropertyName() : "[" + r.getIndex() + "]")
                        .collect(Collectors.joining("."));
                String message = expected(mie.getTargetType(),
                        t instanceof InvalidFormatException ife ? ife.getValue() : null);
                ProblemDetail pd = problem(ErrorCode.VALIDATION_FAILED, field + ": " + message);
                pd.setProperty("fields", Map.of(field, message));
                return pd;
            }
        }
        return problem(ErrorCode.VALIDATION_FAILED, "The request body is not valid JSON");
    }

    /** A query or path parameter of the wrong type ({@code ?status=X}, a malformed id or date). */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        String message = expected(ex.getRequiredType(), ex.getValue());
        ProblemDetail pd = problem(ErrorCode.VALIDATION_FAILED, ex.getName() + ": " + message);
        pd.setProperty("fields", Map.of(ex.getName(), message));
        return pd;
    }

    private static String expected(Class<?> type, Object value) {
        String given = value == null ? "the value" : "'" + value + "'";
        if (type != null && type.isEnum()) {
            return given + " is not one of " + Arrays.stream(type.getEnumConstants()).map(String::valueOf).toList();
        }
        return given + " is not a valid " + (type == null ? "value" : type.getSimpleName());
    }

    /** A multipart upload without its file (or another part), named under {@code fields}. */
    @ExceptionHandler(MissingServletRequestPartException.class)
    ProblemDetail handleMissingPart(MissingServletRequestPartException ex) {
        return missing(ex.getRequestPartName());
    }

    /** A required query or form parameter left out, named under {@code fields}. */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    ProblemDetail handleMissingParameter(MissingServletRequestParameterException ex) {
        return missing(ex.getParameterName());
    }

    private static ProblemDetail missing(String name) {
        ProblemDetail pd = problem(ErrorCode.VALIDATION_FAILED, name + " is required");
        pd.setProperty("fields", Map.of(name, "is required"));
        return pd;
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ProblemDetail handleMissingHeader(MissingRequestHeaderException ex) {
        return problem(ErrorCode.VALIDATION_FAILED, "Missing required header: " + ex.getHeaderName());
    }

    /** Unique-constraint races (e.g. two concurrent creates with the same code). */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail handleIntegrity(DataIntegrityViolationException ex) {
        log.info("Data integrity violation: {}", ex.getMostSpecificCause().getMessage());
        return problem(ErrorCode.CONFLICT, "Request conflicts with existing data");
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    ProblemDetail handleOptimisticLock(OptimisticLockingFailureException ex) {
        return problem(ErrorCode.CONFLICT, "Resource was modified concurrently; retry the request");
    }

    static ProblemDetail problem(ErrorCode code, String detail) {
        HttpStatus status = code.status();
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(status.getReasonPhrase());
        pd.setProperty("code", code.name());
        return pd;
    }
}
