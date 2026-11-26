package com.mobilemoney.gateway.accounting.fineract;

import java.time.Duration;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/**
 * How the gateway reaches the Fineract that holds its books. From the environment, or set by an admin in the
 * console ({@link FineractConnections}). The password is never shown or logged.
 *
 * @param baseUrl the API base, e.g. {@code https://books.example.com/fineract-provider/api/v1}
 */
public record FineractConnection(String baseUrl, String tenant, String username, String password,
                                 Duration connectTimeout, Duration readTimeout) {

    static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);

    public FineractConnection {
        connectTimeout = connectTimeout == null ? DEFAULT_CONNECT_TIMEOUT : connectTimeout;
        readTimeout = readTimeout == null ? DEFAULT_READ_TIMEOUT : readTimeout;
        tenant = tenant == null || tenant.isBlank() ? "default" : tenant.trim();
    }

    public static FineractConnection of(GatewayProperties.Fineract f) {
        if (f == null) {
            return new FineractConnection(null, null, null, null, null, null);
        }
        return new FineractConnection(f.baseUrl(), f.tenant(), f.username(), f.password(), f.connectTimeout(),
                f.readTimeout());
    }

    /** Enough to make a call: an address and a user name. */
    public boolean complete() {
        return baseUrl != null && !baseUrl.isBlank() && username != null && !username.isBlank();
    }

    @Override
    public String toString() {
        return "FineractConnection[" + baseUrl + ", tenant " + tenant + ", user " + username + "]";
    }
}
