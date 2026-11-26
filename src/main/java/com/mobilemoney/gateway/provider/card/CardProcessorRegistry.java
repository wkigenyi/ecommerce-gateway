package com.mobilemoney.gateway.provider.card;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.provider.ProviderCode;

/** All card processor adapters that are enabled in this deployment. There may be none. */
@Component
public class CardProcessorRegistry {

    private final Map<ProviderCode, CardProcessor> processors = new EnumMap<>(ProviderCode.class);

    public CardProcessorRegistry(List<CardProcessor> adapters) {
        for (CardProcessor p : adapters) {
            if (processors.put(p.code(), p) != null) {
                throw new IllegalStateException("Duplicate card processor adapter for " + p.code());
            }
        }
    }

    public Optional<CardProcessor> find(ProviderCode code) {
        return Optional.ofNullable(processors.get(code));
    }

    /** The simulator, when it is enabled. */
    public Optional<CardProcessor> mock() {
        return find(ProviderCode.MOCK);
    }

    /**
     * The real processor card payments go to, when there is exactly one. With none there are no real card
     * payments; with several, whoever adds the second decides how one is chosen.
     */
    public Optional<CardProcessor> real() {
        List<CardProcessor> real = processors.values().stream().filter(p -> p.code() != ProviderCode.MOCK).toList();
        return real.size() == 1 ? Optional.of(real.get(0)) : Optional.empty();
    }
}
