package com.mobilemoney.gateway.provider;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

/** All provider adapters that are enabled in this deployment. */
@Component
public class ProviderRegistry {

    private final Map<ProviderCode, PaymentProvider> providers = new EnumMap<>(ProviderCode.class);

    public ProviderRegistry(List<PaymentProvider> adapters) {
        for (PaymentProvider p : adapters) {
            if (providers.put(p.code(), p) != null) {
                throw new IllegalStateException("Duplicate provider adapter for " + p.code());
            }
        }
    }

    public Optional<PaymentProvider> find(ProviderCode code) {
        return Optional.ofNullable(providers.get(code));
    }

    public boolean isEnabled(ProviderCode code) {
        return providers.containsKey(code);
    }
}
