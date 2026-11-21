package com.mobilemoney.gateway.payment;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.provider.ProviderCode;

/** Decides which network (MTN / AIRTEL) a number belongs to, from the msisdn_prefixes table. */
@Component
public class NetworkRouter {

    private final JdbcClient jdbc;
    private volatile Map<String, ProviderCode> prefixes;

    public NetworkRouter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public ProviderCode route(Msisdn msisdn, ProviderCode requested) {
        if (requested != null) {
            if (requested == ProviderCode.MOCK) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "provider must be MTN or AIRTEL");
            }
            return requested;
        }
        return detect(msisdn).orElseThrow(() -> new ApiException(ErrorCode.PROVIDER_NOT_DETECTED,
                "Could not determine the network for this number; pass 'provider' (MTN or AIRTEL)"));
    }

    public Optional<ProviderCode> detect(Msisdn msisdn) {
        String national = msisdn.nationalNumber();
        Map<String, ProviderCode> table = table();
        // Longest prefix wins, so a 3-digit entry can override a 2-digit one.
        for (int len = Math.min(4, national.length()); len >= 1; len--) {
            ProviderCode p = table.get(national.substring(0, len));
            if (p != null) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    /** Re-reads the prefix table (after editing msisdn_prefixes). */
    public void reload() {
        prefixes = null;
    }

    private Map<String, ProviderCode> table() {
        Map<String, ProviderCode> t = prefixes;
        if (t == null) {
            t = jdbc.sql("select prefix, provider from msisdn_prefixes where country_code = 'UG'")
                    .query((rs, i) -> Map.entry(rs.getString("prefix"), ProviderCode.valueOf(rs.getString("provider"))))
                    .list().stream()
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
            prefixes = t;
        }
        return t;
    }
}
