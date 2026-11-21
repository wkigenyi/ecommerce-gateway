package com.mobilemoney.gateway.provider;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared HTTP plumbing for provider adapters: a RestClient with explicit timeouts and no redirects, responses
 * read whole (status + body) so adapters decide what each status means, and lenient JSON helpers.
 */
public final class ProviderHttp {

    /** A provider response; the body is "" when empty or unreadable. */
    public record Response(int status, String body) {
        public boolean is2xx() {
            return status >= 200 && status < 300;
        }
    }

    private ProviderHttp() {}

    public static RestClient client(RestClient.Builder builder, String baseUrl, Duration connectTimeout,
                                    Duration readTimeout) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
        factory.setReadTimeout(readTimeout);
        return builder.clone().baseUrl(stripTrailingSlash(baseUrl)).requestFactory(factory).build();
    }

    /** Sends the request; network errors surface as {@link org.springframework.web.client.RestClientException}. */
    public static Response exchange(RestClient.RequestHeadersSpec<?> spec) {
        return spec.exchange((request, response) -> {
            String body;
            try {
                body = new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                body = "";
            }
            return new Response(response.getStatusCode().value(), body);
        }, true);
    }

    /** Parses JSON, or returns null for an empty or malformed body. */
    public static JsonNode parse(JsonMapper json, String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return json.readTree(body);
        } catch (JacksonException e) {
            return null;
        }
    }

    /** A non-blank string field, or null. */
    public static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        return v == null || v.isNull() || !v.isValueNode() || v.asString().isBlank() ? null : v.asString();
    }

    /** OAuth {@code expires_in}, which some providers send as a string. */
    public static long expiresIn(JsonNode node, long fallback) {
        String v = text(node, "expires_in");
        if (v == null) {
            return fallback;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Innermost cause, e.g. "HttpTimeoutException: request timed out". */
    public static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    public static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
