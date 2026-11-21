package com.mobilemoney.gateway.provider.mtn;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.provider.AccessTokenCache;
import com.mobilemoney.gateway.provider.PaymentProvider;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderOutcome;
import com.mobilemoney.gateway.provider.ProviderRequest;
import com.mobilemoney.gateway.provider.ProviderResult;

/**
 * MTN MoMo Collections API (request-to-pay).
 *
 * <ul>
 *   <li>Token: {@code POST /collection/token/} with Basic auth (API user : API key), cached per credential set</li>
 *   <li>Initiate: {@code POST /collection/v1_0/requesttopay}, {@code X-Reference-Id} = our providerRef</li>
 *   <li>Status: {@code GET /collection/v1_0/requesttopay/{referenceId}}</li>
 * </ul>
 *
 * Every call sends {@code Ocp-Apim-Subscription-Key} (the Collections product key). A 401 on an API call drops
 * the cached token and retries once; that is safe even for request-to-pay because a 401 means MTN did not
 * process the request.
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.mtn.enabled", havingValue = "true")
public class MtnMomoProvider implements PaymentProvider {

    private static final Logger log = LoggerFactory.getLogger(MtnMomoProvider.class);

    static final String SUBSCRIPTION_KEY_HEADER = "Ocp-Apim-Subscription-Key";
    private static final int MAX_MESSAGE_LENGTH = 160;

    private static final Map<String, String> REASONS = Map.ofEntries(
            Map.entry("APPROVAL_REJECTED", "Customer declined the payment"),
            Map.entry("EXPIRED", "Customer did not approve the payment in time"),
            Map.entry("TRANSACTION_CANCELED", "Payment was cancelled"),
            Map.entry("NOT_ENOUGH_FUNDS", "Insufficient balance"),
            Map.entry("PAYER_NOT_FOUND", "Mobile money account not found for this number"),
            Map.entry("PAYER_LIMIT_REACHED", "Customer's transaction limit reached"),
            Map.entry("PAYEE_NOT_FOUND", "Collection account not found"),
            Map.entry("PAYEE_NOT_ALLOWED_TO_RECEIVE", "Collection account is not allowed to receive payments"),
            Map.entry("NOT_ALLOWED", "Payment not allowed by the provider"),
            Map.entry("NOT_ALLOWED_TARGET_ENVIRONMENT", "API credentials are not valid for this environment"),
            Map.entry("INVALID_CALLBACK_URL_HOST", "Callback host is not registered for this API user"),
            Map.entry("INVALID_CURRENCY", "Currency not supported by the provider"),
            Map.entry("COULD_NOT_PERFORM_TRANSACTION", "Provider could not perform the transaction"),
            Map.entry("INTERNAL_PROCESSING_ERROR", "Provider processing error"),
            Map.entry("SERVICE_UNAVAILABLE", "Provider service unavailable"));

    private record Response(int status, String body) {
        boolean is2xx() { return status >= 200 && status < 300; }
    }

    /** The token could not be obtained; {@code status} is 0 for network errors. */
    private static final class TokenFailure extends RuntimeException {
        final int status;
        TokenFailure(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }
    }

    private final GatewayProperties.Mtn config;
    private final RestClient http;
    private final JsonMapper json;
    private final AccessTokenCache tokens;

    @Autowired
    public MtnMomoProvider(GatewayProperties props, RestClient.Builder builder, JsonMapper json, Clock clock) {
        this(props.providers().mtn(), builder, json, clock);
    }

    MtnMomoProvider(GatewayProperties.Mtn config, RestClient.Builder builder, JsonMapper json, Clock clock) {
        if (config.baseUrl() == null || config.baseUrl().isBlank()) {
            throw new IllegalStateException("gateway.providers.mtn.base-url is required when MTN is enabled");
        }
        this.config = config;
        this.json = json;
        this.tokens = new AccessTokenCache(clock);
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
        factory.setReadTimeout(config.readTimeout());
        this.http = builder.clone().baseUrl(stripTrailingSlash(config.baseUrl())).requestFactory(factory).build();
        log.info("MTN MoMo adapter enabled: {} (target environment '{}', currency {})", config.baseUrl(),
                config.targetEnvironment(), config.currency());
    }

    @Override
    public ProviderCode code() {
        return ProviderCode.MTN;
    }

    @Override
    public ProviderResult requestToPay(ProviderRequest req, ProviderCredentials credentials) {
        ProviderCredentials.Mtn creds = mtn(credentials);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", Long.toString(req.amount()));
        body.put("currency", config.currency());
        body.put("externalId", req.paymentId().toString());
        body.put("payer", Map.of("partyIdType", "MSISDN", "partyId", req.msisdn().value()));
        body.put("payerMessage", truncate(req.description() == null ? "Payment" : req.description()));
        body.put("payeeNote", truncate(req.description() == null ? req.paymentId().toString() : req.description()));
        String payload = json.writeValueAsString(body);

        Response r;
        try {
            r = withToken(creds, token -> http.post().uri("/collection/v1_0/requesttopay")
                    .headers(h -> {
                        h.setBearerAuth(token);
                        h.set(SUBSCRIPTION_KEY_HEADER, creds.subscriptionKey());
                        h.set("X-Reference-Id", req.providerRef());
                        h.set("X-Target-Environment", config.targetEnvironment());
                        if (req.callbackUrl() != null) {
                            h.set("X-Callback-Url", req.callbackUrl());
                        }
                    })
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload));
        } catch (TokenFailure e) {
            // Nothing was sent for this payment, so it is safe to fail it.
            throw ProviderException.rejected(e.status == 401 || e.status == 403 ? "MTN_AUTH_FAILED"
                    : "MTN_TOKEN_UNAVAILABLE", e.getMessage());
        } catch (RestClientException e) {
            throw ProviderException.unavailable("MTN request-to-pay failed: " + rootMessage(e), e);
        }

        log.info("MTN request-to-pay {} for {} {} from {}: HTTP {}", req.providerRef(), req.amount(),
                config.currency(), req.msisdn(), r.status());
        if (r.status() == 202) {
            return ProviderResult.pending("PENDING");
        }
        if (r.status() == 409) {
            // MTN already has this reference: it received an earlier send. The status check will tell us more.
            return ProviderResult.pending("RESOURCE_ALREADY_EXIST");
        }
        if (r.status() == 400 || r.status() == 401 || r.status() == 403 || r.status() == 404
                || r.status() == 422) {
            String code = errorCode(r, r.status() == 401 ? "MTN_AUTH_FAILED" : "HTTP_" + r.status());
            throw ProviderException.rejected(code, describe(code, errorMessage(r)));
        }
        // 5xx and anything unexpected: MTN may or may not have accepted the request.
        throw ProviderException.unavailable("MTN request-to-pay returned HTTP " + r.status()
                + optionalCode(r), null);
    }

    @Override
    public ProviderResult checkStatus(String providerRef, ProviderCredentials credentials) {
        ProviderCredentials.Mtn creds = mtn(credentials);
        Response r;
        try {
            r = withToken(creds, token -> http.get().uri("/collection/v1_0/requesttopay/{ref}", providerRef)
                    .headers(h -> {
                        h.setBearerAuth(token);
                        h.set(SUBSCRIPTION_KEY_HEADER, creds.subscriptionKey());
                        h.set("X-Target-Environment", config.targetEnvironment());
                    }));
        } catch (TokenFailure e) {
            throw ProviderException.unavailable(e.getMessage(), e);
        } catch (RestClientException e) {
            throw ProviderException.unavailable("MTN status check failed: " + rootMessage(e), e);
        }

        if (r.status() == 404) {
            return ProviderResult.notFound();
        }
        if (!r.is2xx()) {
            throw ProviderException.unavailable("MTN status check returned HTTP " + r.status() + optionalCode(r),
                    null);
        }
        JsonNode node = parse(r.body());
        if (node == null) {
            throw ProviderException.unavailable("MTN status check returned an unreadable body", null);
        }
        return toResult(node);
    }

    /** Maps a request-to-pay status body to a normalised result. */
    static ProviderResult toResult(JsonNode node) {
        String status = text(node, "status");
        String txnId = text(node, "financialTransactionId");
        JsonNode reasonNode = node.get("reason");
        String reasonCode = null;
        String reasonMessage = null;
        if (reasonNode != null && reasonNode.isString()) {
            reasonCode = reasonNode.asString();
        } else if (reasonNode != null && reasonNode.isObject()) {
            reasonCode = text(reasonNode, "code");
            reasonMessage = text(reasonNode, "message");
        }
        String raw = reasonCode == null ? String.valueOf(status) : status + "/" + reasonCode;
        if (status == null) {
            return new ProviderResult(ProviderOutcome.AMBIGUOUS, "UNKNOWN", "Status missing from MTN response", null);
        }
        return switch (status.toUpperCase()) {
            case "SUCCESSFUL" -> ProviderResult.successful(raw, txnId);
            case "FAILED", "REJECTED", "TIMEOUT", "EXPIRED" -> ProviderResult.failed(raw,
                    describe(reasonCode != null ? reasonCode : status.toUpperCase(), reasonMessage));
            case "PENDING", "ONGOING", "CREATED" -> ProviderResult.pending(raw);
            default -> new ProviderResult(ProviderOutcome.AMBIGUOUS, raw, "Unrecognised MTN status", null);
        };
    }

    // --- HTTP plumbing ---

    /** Runs an authenticated call; on 401 drops the token and retries exactly once. */
    private Response withToken(ProviderCredentials.Mtn creds,
                               Function<String, RestClient.RequestHeadersSpec<?>> call) {
        Response r = exchange(call.apply(token(creds)));
        if (r.status() == 401) {
            log.info("MTN rejected the cached token for {}; fetching a new one", creds);
            tokens.invalidate(creds.cacheKey());
            r = exchange(call.apply(token(creds)));
        }
        return r;
    }

    private String token(ProviderCredentials.Mtn creds) {
        return tokens.get(creds.cacheKey(), () -> {
            String basic = Base64.getEncoder().encodeToString(
                    (creds.apiUser() + ":" + creds.apiKey()).getBytes(StandardCharsets.UTF_8));
            Response r;
            try {
                r = exchange(http.post().uri("/collection/token/")
                        .header("Authorization", "Basic " + basic)
                        .header(SUBSCRIPTION_KEY_HEADER, creds.subscriptionKey()));
            } catch (RestClientException e) {
                throw new TokenFailure(0, "MTN token request failed: " + rootMessage(e), e);
            }
            JsonNode node = r.is2xx() ? parse(r.body()) : null;
            String token = node == null ? null : text(node, "access_token");
            if (token == null) {
                throw new TokenFailure(r.status(), "MTN token request returned HTTP " + r.status()
                        + optionalCode(r), null);
            }
            long expiresIn = node.path("expires_in").asLong(3600);
            return new AccessTokenCache.Token(token, tokens.expiryFor(expiresIn));
        });
    }

    private static Response exchange(RestClient.RequestHeadersSpec<?> spec) {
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

    // --- helpers ---

    private JsonNode parse(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return json.readTree(body);
        } catch (JacksonException e) {
            return null;
        }
    }

    private String errorCode(Response r, String fallback) {
        JsonNode node = parse(r.body());
        String code = node == null ? null : text(node, "code");
        return code == null ? fallback : code;
    }

    private String errorMessage(Response r) {
        JsonNode node = parse(r.body());
        return node == null ? null : text(node, "message");
    }

    private String optionalCode(Response r) {
        String code = errorCode(r, null);
        return code == null ? "" : " (" + code + ")";
    }

    private static String describe(String code, String providerMessage) {
        String known = REASONS.get(code);
        if (known != null) {
            return known;
        }
        return providerMessage != null && !providerMessage.isBlank() ? providerMessage : code;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() || v.asString().isBlank() ? null : v.asString();
    }

    private static ProviderCredentials.Mtn mtn(ProviderCredentials credentials) {
        if (credentials instanceof ProviderCredentials.Mtn m) {
            return m;
        }
        throw new IllegalArgumentException("MTN adapter needs MTN credentials, got " + credentials);
    }

    private static String truncate(String s) {
        return s.length() <= MAX_MESSAGE_LENGTH ? s : s.substring(0, MAX_MESSAGE_LENGTH);
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
