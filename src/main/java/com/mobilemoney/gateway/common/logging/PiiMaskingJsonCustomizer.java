package com.mobilemoney.gateway.common.logging;

import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * Applies {@link PiiMasker} to every string value of Spring Boot's structured (JSON) log output: the message,
 * MDC values and stack traces. Enabled with {@code logging.structured.json.customizer}.
 */
public class PiiMaskingJsonCustomizer implements StructuredLoggingJsonMembersCustomizer<Object> {

    @Override
    public void customize(JsonWriter.Members<Object> members) {
        members.applyingValueProcessor(JsonWriter.ValueProcessor.of(String.class, PiiMasker::mask));
    }
}
