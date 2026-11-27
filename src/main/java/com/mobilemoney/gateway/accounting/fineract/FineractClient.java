package com.mobilemoney.gateway.accounting.fineract;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.provider.ProviderHttp;

/**
 * Thin client for the Fineract REST API: HTTP Basic, the tenant header, JSON in and out. Callers build request
 * bodies as maps; dates go through {@link #date(LocalDate)} with {@link #DATE_FORMAT} and {@link #LOCALE}.
 *
 * <p>Writes are made safe to repeat by the caller: deposits and withdrawals carry a unique {@code externalId}
 * (Fineract rejects a second transaction with the same one), and each batch request carries its own
 * {@code Idempotency-Key} (Fineract then answers a repeat from its cache). A key on the batch call itself is
 * ignored by Fineract.
 */
public class FineractClient {

    public static final String DATE_FORMAT = "dd MMMM yyyy";
    public static final String LOCALE = "en";
    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final DateTimeFormatter DATES = DateTimeFormatter.ofPattern(DATE_FORMAT, Locale.ENGLISH);

    /** One request of a batch. {@code reference} is the requestId whose {@code $.resourceId} this one uses. */
    public record BatchRequest(int requestId, Integer reference, String method, String relativeUrl,
                               Map<String, Object> body, String idempotencyKey) {}

    /** One response of a batch: Fineract's status for that request and its parsed body. */
    public record BatchResponse(int requestId, int status, JsonNode body, boolean fromCache) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    private final RestClient.Builder builder;
    private final JsonMapper json;
    /** Swapped as a whole when an admin changes the connection; null while none is configured. */
    private volatile RestClient http;

    public FineractClient(RestClient.Builder builder, GatewayProperties.Fineract config, JsonMapper json) {
        this(builder, FineractConnection.of(config), json);
    }

    public FineractClient(RestClient.Builder builder, FineractConnection connection, JsonMapper json) {
        this.builder = builder;
        this.json = json;
        configure(connection);
    }

    /**
     * Points the client at {@code connection} for every call from now on. Calls already under way finish on the
     * old one. Null or incomplete: calls fail with "not configured" until a complete one is given.
     */
    public void configure(FineractConnection connection) {
        this.http = connection == null || !connection.complete() ? null : build(builder, connection);
    }

    private static RestClient build(RestClient.Builder builder, FineractConnection c) {
        String basic = Base64.getEncoder().encodeToString(
                (c.username() + ":" + (c.password() == null ? "" : c.password())).getBytes(StandardCharsets.UTF_8));
        return ProviderHttp.client(builder, c.baseUrl(), c.connectTimeout(), c.readTimeout())
                .mutate()
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + basic)
                .defaultHeader("Fineract-Platform-TenantId", c.tenant())
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    private RestClient http() {
        RestClient current = http;
        if (current == null) {
            throw new FineractException("Fineract is not configured: no address or user name", 0, "");
        }
        return current;
    }

    public static String date(LocalDate d) {
        return DATES.format(d);
    }

    public JsonNode get(String path) {
        return send("GET " + path, http().get().uri(path));
    }

    public JsonNode post(String path, Map<String, Object> body) {
        return send("POST " + path, http().post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .body(json.writeValueAsString(body)));
    }

    /** A POST that Fineract answers from its cache when repeated with the same key ({@code x-served-from-cache}). */
    public JsonNode post(String path, Map<String, Object> body, String idempotencyKey) {
        return send("POST " + path, http().post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .header(IDEMPOTENCY_KEY, idempotencyKey).body(json.writeValueAsString(body)));
    }

    public JsonNode put(String path, Map<String, Object> body) {
        return send("PUT " + path, http().put().uri(path).contentType(MediaType.APPLICATION_JSON)
                .body(json.writeValueAsString(body)));
    }

    /**
     * Runs the requests in one Fineract database transaction: if any fails, none is applied. Returns every
     * response; check {@link BatchResponse#ok()} on each.
     */
    public List<BatchResponse> batch(List<BatchRequest> requests) {
        List<Map<String, Object>> payload = new ArrayList<>();
        for (BatchRequest r : requests) {
            List<Map<String, String>> headers = new ArrayList<>();
            headers.add(Map.of("name", "Content-Type", "value", MediaType.APPLICATION_JSON_VALUE));
            if (r.idempotencyKey() != null) {
                headers.add(Map.of("name", IDEMPOTENCY_KEY, "value", r.idempotencyKey()));
            }
            var item = new LinkedHashMap<String, Object>();
            item.put("requestId", r.requestId());
            if (r.reference() != null) {
                item.put("reference", r.reference());
            }
            item.put("method", r.method());
            item.put("relativeUrl", r.relativeUrl());
            item.put("headers", headers);
            item.put("body", r.body() == null ? "{}" : json.writeValueAsString(r.body()));
            payload.add(item);
        }
        JsonNode result = send("POST batches", http().post().uri("/batches?enclosingTransaction=true")
                .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(payload)));
        List<BatchResponse> out = new ArrayList<>();
        for (JsonNode r : result) {
            boolean cached = false;
            for (JsonNode h : r.path("headers")) {
                if ("x-served-from-cache".equalsIgnoreCase(h.path("name").asString())
                        && "true".equalsIgnoreCase(h.path("value").asString())) {
                    cached = true;
                }
            }
            String body = r.path("body").asString("");
            out.add(new BatchResponse(r.path("requestId").asInt(), r.path("statusCode").asInt(),
                    ProviderHttp.parse(json, body), cached));
        }
        return out;
    }

    private JsonNode send(String what, RestClient.RequestHeadersSpec<?> spec) {
        ProviderHttp.Response res;
        try {
            res = ProviderHttp.exchange(spec);
        } catch (RestClientException e) {
            throw new FineractException("Fineract " + what + " failed: " + ProviderHttp.rootMessage(e), e);
        }
        JsonNode body = ProviderHttp.parse(json, res.body());
        if (!res.is2xx()) {
            throw new FineractException("Fineract " + what + " returned " + res.status() + ": " + errorMessage(body),
                    res.status(), res.body());
        }
        return body == null ? json.createObjectNode() : body;
    }

    /** The most specific message in a Fineract error body. */
    public static String errorMessage(JsonNode body) {
        if (body == null) {
            return "(no body)";
        }
        JsonNode errors = body.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            String m = errors.get(0).path("developerMessage").asString("");
            if (!m.isBlank()) {
                return m;
            }
        }
        return body.path("developerMessage").asString(body.path("defaultUserMessage").asString("(no message)"));
    }
}
