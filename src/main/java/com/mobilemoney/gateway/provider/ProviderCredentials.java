package com.mobilemoney.gateway.provider;

import java.util.Map;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/** Credentials used to call a provider: either the platform's (aggregator) or a merchant's (direct). */
public sealed interface ProviderCredentials {

    ProviderCode provider();

    /**
     * Stable key for caching access tokens per credential set. It includes a short hash of the secret, so a
     * credential change gets a new token; it never contains the secret itself.
     */
    String cacheKey();

    record Mtn(String subscriptionKey, String apiUser, String apiKey) implements ProviderCredentials {
        public ProviderCode provider() { return ProviderCode.MTN; }
        public String cacheKey() { return "mtn:" + apiUser + ":" + fingerprint(subscriptionKey + ":" + apiKey); }
        @Override public String toString() { return "Mtn[apiUser=" + apiUser + "]"; }
    }

    record Airtel(String clientId, String clientSecret, String callbackHashKey) implements ProviderCredentials {
        public ProviderCode provider() { return ProviderCode.AIRTEL; }
        public String cacheKey() { return "airtel:" + clientId + ":" + fingerprint(clientSecret); }
        @Override public String toString() { return "Airtel[clientId=" + clientId + "]"; }
    }

    /** The platform's Flutterwave account for one environment: its secret key and its webhook secret hash. */
    record Flutterwave(String secretKey, String webhookHash) implements ProviderCredentials {
        public ProviderCode provider() { return ProviderCode.FLUTTERWAVE; }
        public String cacheKey() { return "flutterwave:" + fingerprint(secretKey); }
        @Override public String toString() { return "Flutterwave[" + (secretKey.contains("_TEST") ? "test" : "live") + "]"; }
    }

    record None(ProviderCode provider) implements ProviderCredentials {
        public String cacheKey() { return provider.name(); }
    }

    /** Builds and validates credentials from the admin API's key/value form. */
    static ProviderCredentials fromMap(ProviderCode provider, Map<String, String> values) {
        return switch (provider) {
            case MTN -> new Mtn(required(values, "subscriptionKey"), required(values, "apiUser"),
                    required(values, "apiKey"));
            case AIRTEL -> new Airtel(required(values, "clientId"), required(values, "clientSecret"),
                    blankToNull(values.get("callbackHashKey")));
            case MOCK -> throw new ApiException(ErrorCode.VALIDATION_FAILED, "MOCK provider takes no credentials");
            case FLUTTERWAVE -> throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "Card payments use the platform's FLUTTERWAVE account; merchants bring no credentials");
        };
    }

    /** Inverse of {@link #fromMap}, used for encrypted storage. */
    default Map<String, String> toMap() {
        return switch (this) {
            case Mtn m -> Map.of("subscriptionKey", m.subscriptionKey(), "apiUser", m.apiUser(), "apiKey", m.apiKey());
            case Airtel a -> a.callbackHashKey() == null
                    ? Map.of("clientId", a.clientId(), "clientSecret", a.clientSecret())
                    : Map.of("clientId", a.clientId(), "clientSecret", a.clientSecret(),
                            "callbackHashKey", a.callbackHashKey());
            case Flutterwave f -> Map.of();
            case None n -> Map.of();
        };
    }

    private static String required(Map<String, String> values, String key) {
        String v = values == null ? null : values.get(key);
        if (v == null || v.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Missing credential field: " + key);
        }
        return v.trim();
    }

    private static String fingerprint(String secret) {
        return com.mobilemoney.gateway.common.crypto.Hashing.sha256Hex(secret).substring(0, 12);
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
