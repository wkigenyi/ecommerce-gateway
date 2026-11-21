package com.mobilemoney.gateway.provider.mtn;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Sandbox only: creates an MTN API user and API key from a Collections subscription key, which is what
 * momodeveloper.mtn.com expects you to do yourself (production credentials come from the MTN partner portal).
 * Only active when {@code gateway.providers.mtn.target-environment} is {@code sandbox}.
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.mtn.target-environment", havingValue = "sandbox",
        matchIfMissing = true)
public class MtnSandboxProvisioner {

    private static final Logger log = LoggerFactory.getLogger(MtnSandboxProvisioner.class);

    public record SandboxUser(String apiUser, String apiKey, String providerCallbackHost) {}

    private final RestClient http;
    private final JsonMapper json;
    private final GatewayProperties props;

    public MtnSandboxProvisioner(GatewayProperties props, RestClient.Builder builder, JsonMapper json) {
        this.props = props;
        this.json = json;
        String base = props.providers().mtn().baseUrl();
        this.http = builder.clone()
                .baseUrl(base == null ? "https://sandbox.momodeveloper.mtn.com" : com.mobilemoney.gateway.provider.ProviderHttp.stripTrailingSlash(base))
                .build();
    }

    /**
     * @param subscriptionKey Collections primary key; defaults to the configured platform key
     * @param callbackHost    host MTN will allow in X-Callback-Url; defaults to the host of the public base URL
     */
    public SandboxUser create(String subscriptionKey, String callbackHost) {
        String key = blank(subscriptionKey) ? props.providers().mtn().subscriptionKey() : subscriptionKey.trim();
        if (blank(key)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "subscriptionKey is required (or set MTN_SUBSCRIPTION_KEY)");
        }
        String host = blank(callbackHost) ? URI.create(props.publicBaseUrl()).getHost() : callbackHost.trim();
        String apiUser = UUID.randomUUID().toString();
        try {
            int created = http.post().uri("/v1_0/apiuser")
                    .header("X-Reference-Id", apiUser)
                    .header(MtnMomoProvider.SUBSCRIPTION_KEY_HEADER, key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json.writeValueAsString(Map.of("providerCallbackHost", host)))
                    .exchange((req, res) -> res.getStatusCode().value(), true);
            if (created != 201) {
                throw failed("creating API user", created);
            }
            String apiKey = http.post().uri("/v1_0/apiuser/{id}/apikey", apiUser)
                    .header(MtnMomoProvider.SUBSCRIPTION_KEY_HEADER, key)
                    .exchange((req, res) -> {
                        if (res.getStatusCode().value() != 201) {
                            throw failed("creating API key", res.getStatusCode().value());
                        }
                        String body = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
                        return json.readTree(body).path("apiKey").asString();
                    }, true);
            log.info("Created MTN sandbox API user {} (callback host {})", apiUser, host);
            return new SandboxUser(apiUser, apiKey, host);
        } catch (RestClientException e) {
            throw new ApiException(ErrorCode.PROVIDER_UNAVAILABLE, "MTN sandbox unreachable: " + e.getMessage());
        }
    }

    private static ApiException failed(String step, int status) {
        String hint = status == 401 ? " (check the Collections subscription key)" : "";
        return new ApiException(ErrorCode.PROVIDER_REJECTED, "MTN sandbox returned HTTP " + status + " " + step + hint);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
