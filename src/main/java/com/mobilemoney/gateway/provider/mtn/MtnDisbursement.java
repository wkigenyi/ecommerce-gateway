package com.mobilemoney.gateway.provider.mtn;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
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
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderHttp;
import com.mobilemoney.gateway.provider.ProviderResult;

/**
 * MTN MoMo Disbursements (transfer), for payouts to MTN wallets.
 *
 * <ul>
 *   <li>Token: {@code POST /disbursement/token/} with Basic auth (API user : API key), cached</li>
 *   <li>Send: {@code POST /disbursement/v1_0/transfer}, {@code X-Reference-Id} = the payout line's disbursement
 *       reference, fixed before the first send. MTN refuses a reference it already has (409), so sending again
 *       can never pay twice.</li>
 *   <li>Status: {@code GET /disbursement/v1_0/transfer/{referenceId}}: 404 means MTN never received it.</li>
 * </ul>
 * The address, target environment and currency are the Collections ones ({@code gateway.providers.mtn}); the
 * subscription key and API user are the Disbursements product's own ({@code gateway.providers.mtn-disbursement}).
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.mtn-disbursement.enabled", havingValue = "true")
public class MtnDisbursement {

    private static final Logger log = LoggerFactory.getLogger(MtnDisbursement.class);
    private static final int MAX_NOTE = 160;

    private final GatewayProperties.Mtn mtn;
    private final GatewayProperties.MtnDisbursement config;
    private final RestClient http;
    private final JsonMapper json;
    private final AccessTokenCache tokens;

    @Autowired
    public MtnDisbursement(GatewayProperties props, RestClient.Builder builder, JsonMapper json, Clock clock) {
        this(props.providers().mtn(), props.providers().mtnDisbursement(), builder, json, clock);
    }

    MtnDisbursement(GatewayProperties.Mtn mtn, GatewayProperties.MtnDisbursement config, RestClient.Builder builder,
                    JsonMapper json, Clock clock) {
        if (mtn == null || mtn.baseUrl() == null || mtn.baseUrl().isBlank()) {
            throw new IllegalStateException("gateway.providers.mtn.base-url is required for MTN Disbursements");
        }
        if (blank(config.subscriptionKey()) || blank(config.apiUser()) || blank(config.apiKey())) {
            throw new IllegalStateException("MTN Disbursements needs its subscription key, API user and API key");
        }
        this.mtn = mtn;
        this.config = config;
        this.json = json;
        this.tokens = new AccessTokenCache(clock);
        this.http = ProviderHttp.client(builder, mtn.baseUrl(), mtn.connectTimeout(), mtn.readTimeout());
        log.info("MTN Disbursements enabled: {} (target environment '{}', currency {})", mtn.baseUrl(),
                mtn.targetEnvironment(), mtn.currency());
    }

    /**
     * Asks MTN to pay {@code amount} to {@code msisdn} (256XXXXXXXXX). PENDING when MTN took it (202), or already had
     * this reference (409: an earlier send arrived).
     *
     * @throws ProviderException REJECTED when MTN refused it (nothing was sent), UNAVAILABLE when it is not known
     *         whether MTN received it: then only {@link #status} decides
     */
    public ProviderResult transfer(UUID reference, String msisdn, long amount, String externalId, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", Long.toString(amount));
        body.put("currency", mtn.currency());
        body.put("externalId", externalId);
        body.put("payee", Map.of("partyIdType", "MSISDN", "partyId", msisdn));
        String n = note == null ? "Payout" : note.length() > MAX_NOTE ? note.substring(0, MAX_NOTE) : note;
        body.put("payerMessage", n);
        body.put("payeeNote", n);
        String payload = json.writeValueAsString(body);
        ProviderHttp.Response r;
        try {
            r = withToken(token -> http.post().uri("/disbursement/v1_0/transfer")
                    .headers(h -> {
                        h.setBearerAuth(token);
                        h.set(MtnMomoProvider.SUBSCRIPTION_KEY_HEADER, config.subscriptionKey());
                        h.set("X-Reference-Id", reference.toString());
                        h.set("X-Target-Environment", mtn.targetEnvironment());
                    })
                    .contentType(MediaType.APPLICATION_JSON).body(payload));
        } catch (TokenFailure e) {
            // Nothing was sent.
            throw ProviderException.rejected("MTN_DISBURSEMENT_AUTH", e.getMessage());
        } catch (RestClientException e) {
            throw ProviderException.unavailable("MTN transfer failed: " + ProviderHttp.rootMessage(e), e);
        }
        log.info("MTN transfer {} of {} {}: HTTP {}", reference, amount, mtn.currency(), r.status());
        if (r.status() == 202) {
            return ProviderResult.pending("PENDING");
        }
        if (r.status() == 409) {
            return ProviderResult.pending("RESOURCE_ALREADY_EXIST");
        }
        if (r.status() >= 400 && r.status() < 500) {
            throw ProviderException.rejected(code(r, "HTTP_" + r.status()), "MTN refused the transfer (HTTP "
                    + r.status() + code(r, "") + ")");
        }
        throw ProviderException.unavailable("MTN transfer returned HTTP " + r.status(), null);
    }

    /** The transfer's state: NOT_FOUND when MTN never received it. */
    public ProviderResult status(UUID reference) {
        ProviderHttp.Response r;
        try {
            r = withToken(token -> http.get().uri("/disbursement/v1_0/transfer/{ref}", reference.toString())
                    .headers(h -> {
                        h.setBearerAuth(token);
                        h.set(MtnMomoProvider.SUBSCRIPTION_KEY_HEADER, config.subscriptionKey());
                        h.set("X-Target-Environment", mtn.targetEnvironment());
                    }));
        } catch (TokenFailure e) {
            throw ProviderException.unavailable(e.getMessage(), e);
        } catch (RestClientException e) {
            throw ProviderException.unavailable("MTN transfer status failed: " + ProviderHttp.rootMessage(e), e);
        }
        if (r.status() == 404) {
            return ProviderResult.notFound();
        }
        JsonNode node = r.is2xx() ? ProviderHttp.parse(json, r.body()) : null;
        if (node == null) {
            throw ProviderException.unavailable("MTN transfer status returned HTTP " + r.status(), null);
        }
        return MtnMomoProvider.toResult(node);
    }

    /** The disbursement wallet's available balance, as MTN reports it, in whole units. */
    public long balance() {
        ProviderHttp.Response r = withToken(token -> http.get().uri("/disbursement/v1_0/account/balance")
                .headers(h -> {
                    h.setBearerAuth(token);
                    h.set(MtnMomoProvider.SUBSCRIPTION_KEY_HEADER, config.subscriptionKey());
                    h.set("X-Target-Environment", mtn.targetEnvironment());
                }));
        JsonNode node = r.is2xx() ? ProviderHttp.parse(json, r.body()) : null;
        if (node == null) {
            throw ProviderException.unavailable("MTN balance returned HTTP " + r.status(), null);
        }
        return Math.round(node.path("availableBalance").asDouble());
    }

    private static final class TokenFailure extends RuntimeException {
        TokenFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private ProviderHttp.Response withToken(Function<String, RestClient.RequestHeadersSpec<?>> call) {
        ProviderHttp.Response r = ProviderHttp.exchange(call.apply(token()));
        if (r.status() == 401) {
            tokens.invalidate(cacheKey());
            r = ProviderHttp.exchange(call.apply(token()));
        }
        return r;
    }

    private String token() {
        return tokens.get(cacheKey(), () -> {
            String basic = Base64.getEncoder().encodeToString(
                    (config.apiUser() + ":" + config.apiKey()).getBytes(StandardCharsets.UTF_8));
            ProviderHttp.Response r;
            try {
                r = ProviderHttp.exchange(http.post().uri("/disbursement/token/")
                        .header("Authorization", "Basic " + basic)
                        .header(MtnMomoProvider.SUBSCRIPTION_KEY_HEADER, config.subscriptionKey()));
            } catch (RestClientException e) {
                throw new TokenFailure("MTN disbursement token request failed: " + ProviderHttp.rootMessage(e), e);
            }
            JsonNode node = r.is2xx() ? ProviderHttp.parse(json, r.body()) : null;
            String token = node == null ? null : ProviderHttp.text(node, "access_token");
            if (token == null) {
                throw new TokenFailure("MTN disbursement token request returned HTTP " + r.status(), null);
            }
            return new AccessTokenCache.Token(token, tokens.expiryFor(ProviderHttp.expiresIn(node, 3600)));
        });
    }

    private String cacheKey() {
        return "mtn-disbursement:" + config.apiUser();
    }

    private String code(ProviderHttp.Response r, String fallback) {
        JsonNode node = ProviderHttp.parse(json, r.body());
        String c = node == null ? null : ProviderHttp.text(node, "code");
        return c == null ? fallback : (fallback.isEmpty() ? ", " + c : c);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
