package com.mobilemoney.gateway.provider.airtel;

import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.provider.AccessTokenCache;
import com.mobilemoney.gateway.provider.PaymentProvider;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderHttp;
import com.mobilemoney.gateway.provider.ProviderOutcome;
import com.mobilemoney.gateway.provider.ProviderRequest;
import com.mobilemoney.gateway.provider.ProviderResult;

/**
 * Airtel Money Africa collections API.
 *
 * <ul>
 *   <li>Token: {@code POST /auth/oauth2/token} (client credentials, JSON body), cached per credential set</li>
 *   <li>Initiate: {@code POST /merchant/v1/payments/}; {@code transaction.id} is our providerRef</li>
 *   <li>Status: {@code GET /standard/v1/payments/{id}}; TS = success, TF = failed, TIP/TA = not final yet</li>
 * </ul>
 *
 * Airtel reports most business errors as HTTP 200 with {@code status.success=false} and a
 * {@code DP008000010xx} response code, so the body (not the HTTP status) decides the outcome. The callback URL
 * is configured per application in the Airtel portal, not per request.
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.airtel.enabled", havingValue = "true")
public class AirtelMoneyProvider implements PaymentProvider {

    private static final Logger log = LoggerFactory.getLogger(AirtelMoneyProvider.class);

    static final String NOT_FOUND_CODE = "DP00800001025";

    /** Response codes, with the reason shown to merchants. */
    static final Map<String, String> REASONS = Map.ofEntries(
            Map.entry("DP00800001000", "Transaction outcome is ambiguous"),
            Map.entry("DP00800001001", "Success"),
            Map.entry("DP00800001002", "Customer entered an incorrect PIN"),
            Map.entry("DP00800001003", "Customer's transaction limit exceeded"),
            Map.entry("DP00800001004", "Invalid amount"),
            Map.entry("DP00800001005", "Invalid transaction id"),
            Map.entry("DP00800001006", "Transaction in progress"),
            Map.entry("DP00800001007", "Insufficient balance"),
            Map.entry("DP00800001008", "Customer declined the payment"),
            Map.entry("DP00800001009", "Payment refused by the provider"),
            Map.entry("DP00800001010", "Transaction not permitted to payee"),
            Map.entry("DP00800001024", "Customer did not approve the payment in time"),
            Map.entry("DP00800001025", "Transaction not found"),
            Map.entry("DP00800001026", "Request not authorised by the provider"),
            Map.entry("DP00800001029", "Payment expired"));

    /**
     * Codes on an initiation response that definitively mean "not processed": safe to fail the payment.
     * Anything else that isn't a success is treated as uncertain and left for a status check.
     */
    private static final Set<String> REJECTION_CODES = Set.of("DP00800001002", "DP00800001003", "DP00800001004",
            "DP00800001005", "DP00800001007", "DP00800001008", "DP00800001009", "DP00800001010", "DP00800001026");

    /** The token could not be obtained; {@code status} is 0 for network errors. */
    private static final class TokenFailure extends RuntimeException {
        final int status;
        TokenFailure(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }
    }

    private final GatewayProperties.Airtel config;
    private final RestClient http;
    private final JsonMapper json;
    private final AccessTokenCache tokens;

    @Autowired
    public AirtelMoneyProvider(GatewayProperties props, RestClient.Builder builder, JsonMapper json, Clock clock) {
        this(props.providers().airtel(), builder, json, clock);
    }

    AirtelMoneyProvider(GatewayProperties.Airtel config, RestClient.Builder builder, JsonMapper json, Clock clock) {
        if (config.baseUrl() == null || config.baseUrl().isBlank()) {
            throw new IllegalStateException("gateway.providers.airtel.base-url is required when Airtel is enabled");
        }
        this.config = config;
        this.json = json;
        this.tokens = new AccessTokenCache(clock);
        this.http = ProviderHttp.client(builder, config.baseUrl(), config.connectTimeout(), config.readTimeout());
        log.info("Airtel Money adapter enabled: {} (country {}, currency {})", config.baseUrl(), config.country(),
                config.currency());
    }

    @Override
    public ProviderCode code() {
        return ProviderCode.AIRTEL;
    }

    /** Airtel transaction ids are kept short: our UUID reference without hyphens. */
    public static String transactionId(String providerRef) {
        return providerRef.replace("-", "");
    }

    /** Inverse of {@link #transactionId}, for matching callbacks to payments. Returns null if malformed. */
    public static String providerRef(String transactionId) {
        if (transactionId == null || !transactionId.matches("[0-9a-fA-F]{32}")) {
            return null;
        }
        String s = transactionId.toLowerCase();
        return s.substring(0, 8) + "-" + s.substring(8, 12) + "-" + s.substring(12, 16) + "-"
                + s.substring(16, 20) + "-" + s.substring(20);
    }

    @Override
    public ProviderResult requestToPay(ProviderRequest req, ProviderCredentials credentials) {
        ProviderCredentials.Airtel creds = airtel(credentials);
        String payload = json.writeValueAsString(Map.of(
                "reference", truncate(req.description() == null ? "Payment" : req.description(), 64),
                "subscriber", Map.of("country", config.country(), "currency", config.currency(),
                        "msisdn", req.msisdn().nationalNumber()),
                "transaction", Map.of("amount", req.amount(), "country", config.country(),
                        "currency", config.currency(), "id", transactionId(req.providerRef()))));

        ProviderHttp.Response r;
        try {
            r = withToken(creds, token -> http.post().uri("/merchant/v1/payments/")
                    .headers(h -> {
                        h.setBearerAuth(token);
                        h.set("X-Country", config.country());
                        h.set("X-Currency", config.currency());
                    })
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.ALL)
                    .body(payload));
        } catch (TokenFailure e) {
            // Nothing was sent for this payment, so it is safe to fail it.
            throw ProviderException.rejected(e.status == 400 || e.status == 401 || e.status == 403
                    ? "AIRTEL_AUTH_FAILED" : "AIRTEL_TOKEN_UNAVAILABLE", e.getMessage());
        } catch (RestClientException e) {
            throw ProviderException.unavailable("Airtel payment request failed: " + ProviderHttp.rootMessage(e), e);
        }

        JsonNode body = ProviderHttp.parse(json, r.body());
        JsonNode status = body == null ? null : body.path("status");
        String responseCode = ProviderHttp.text(status, "response_code");
        log.info("Airtel payment {} for {} {} from {}: HTTP {} {}", req.providerRef(), req.amount(),
                config.currency(), req.msisdn(), r.status(), responseCode);

        if (r.is2xx() && status != null && status.path("success").asBoolean(false)) {
            return ProviderResult.pending(responseCode == null ? "ACCEPTED" : responseCode);
        }
        if (responseCode != null && REJECTION_CODES.contains(responseCode)) {
            throw ProviderException.rejected(responseCode, describe(responseCode, status));
        }
        if (r.status() == 400 || r.status() == 401 || r.status() == 403) {
            String code = responseCode != null ? responseCode
                    : r.status() == 400 ? "HTTP_400" : "AIRTEL_AUTH_FAILED";
            throw ProviderException.rejected(code, describe(code, status));
        }
        // 5xx, ambiguous codes, unrecognised bodies: Airtel may have accepted the request.
        throw ProviderException.unavailable("Airtel payment request returned HTTP " + r.status()
                + (responseCode == null ? "" : " (" + responseCode + ")"), null);
    }

    @Override
    public ProviderResult checkStatus(String providerRef, ProviderCredentials credentials) {
        ProviderCredentials.Airtel creds = airtel(credentials);
        ProviderHttp.Response r;
        try {
            r = withToken(creds, token -> http.get().uri("/standard/v1/payments/{id}", transactionId(providerRef))
                    .headers(h -> {
                        h.setBearerAuth(token);
                        h.set("X-Country", config.country());
                        h.set("X-Currency", config.currency());
                    })
                    .accept(MediaType.ALL));
        } catch (TokenFailure e) {
            throw ProviderException.unavailable(e.getMessage(), e);
        } catch (RestClientException e) {
            throw ProviderException.unavailable("Airtel status check failed: " + ProviderHttp.rootMessage(e), e);
        }
        if (r.status() == 404) {
            return ProviderResult.notFound();
        }
        JsonNode body = ProviderHttp.parse(json, r.body());
        if (!r.is2xx() || body == null) {
            throw ProviderException.unavailable("Airtel status check returned HTTP " + r.status(), null);
        }
        return toResult(body);
    }

    /** Maps an enquiry response body to a normalised result. */
    static ProviderResult toResult(JsonNode body) {
        JsonNode status = body.path("status");
        JsonNode txn = body.path("data").path("transaction");
        String responseCode = ProviderHttp.text(status, "response_code");
        if (!status.path("success").asBoolean(false)) {
            if (NOT_FOUND_CODE.equals(responseCode) || "404".equals(ProviderHttp.text(status, "code"))) {
                return ProviderResult.notFound();
            }
            throw ProviderException.unavailable("Airtel status check unsuccessful"
                    + (responseCode == null ? "" : " (" + responseCode + ")"), null);
        }
        String txnStatus = ProviderHttp.text(txn, "status");
        if (txnStatus == null) {
            return new ProviderResult(ProviderOutcome.AMBIGUOUS, "UNKNOWN", "Status missing from Airtel response",
                    null);
        }
        String raw = responseCode == null ? txnStatus : txnStatus + "/" + responseCode;
        return switch (txnStatus.toUpperCase()) {
            case "TS" -> ProviderResult.successful(raw, ProviderHttp.text(txn, "airtel_money_id"));
            case "TF", "TE" -> ProviderResult.failed(raw, failureReason(responseCode, txn));
            case "TIP" -> ProviderResult.pending(raw);
            // TA = ambiguous at Airtel: keep checking until it settles.
            default -> new ProviderResult(ProviderOutcome.AMBIGUOUS, raw, null, null);
        };
    }

    // --- HTTP plumbing ---

    /** Runs an authenticated call; on 401 drops the token and retries exactly once (401 = not processed). */
    private ProviderHttp.Response withToken(ProviderCredentials.Airtel creds,
                                            Function<String, RestClient.RequestHeadersSpec<?>> call) {
        ProviderHttp.Response r = ProviderHttp.exchange(call.apply(token(creds)));
        if (r.status() == 401) {
            log.info("Airtel rejected the cached token for {}; fetching a new one", creds);
            tokens.invalidate(creds.cacheKey());
            r = ProviderHttp.exchange(call.apply(token(creds)));
        }
        return r;
    }

    private String token(ProviderCredentials.Airtel creds) {
        return tokens.get(creds.cacheKey(), () -> {
            String body = json.writeValueAsString(Map.of("client_id", creds.clientId(),
                    "client_secret", creds.clientSecret(), "grant_type", "client_credentials"));
            ProviderHttp.Response r;
            try {
                r = ProviderHttp.exchange(http.post().uri("/auth/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.ALL)
                        .body(body));
            } catch (RestClientException e) {
                throw new TokenFailure(0, "Airtel token request failed: " + ProviderHttp.rootMessage(e), e);
            }
            JsonNode node = r.is2xx() ? ProviderHttp.parse(json, r.body()) : null;
            String token = ProviderHttp.text(node, "access_token");
            if (token == null) {
                throw new TokenFailure(r.status(), "Airtel token request returned HTTP " + r.status(), null);
            }
            // Airtel tokens are short-lived (often 180s) and expires_in may be a string.
            return new AccessTokenCache.Token(token, tokens.expiryFor(ProviderHttp.expiresIn(node, 180)));
        });
    }

    // --- helpers ---

    private static String failureReason(String responseCode, JsonNode txn) {
        String known = responseCode == null ? null : REASONS.get(responseCode);
        if (known != null && !"DP00800001001".equals(responseCode) && !"DP00800001006".equals(responseCode)) {
            return known;
        }
        String message = ProviderHttp.text(txn, "message");
        return message != null ? truncate(message, 200) : "Payment failed at Airtel Money";
    }

    private static String describe(String code, JsonNode status) {
        String known = REASONS.get(code);
        if (known != null) {
            return known;
        }
        String message = ProviderHttp.text(status, "message");
        return message != null ? message : code;
    }

    private static ProviderCredentials.Airtel airtel(ProviderCredentials credentials) {
        if (credentials instanceof ProviderCredentials.Airtel a) {
            return a;
        }
        throw new IllegalArgumentException("Airtel adapter needs Airtel credentials, got " + credentials);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
