package com.mobilemoney.gateway.payment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.card.CardProcessor;
import com.mobilemoney.gateway.provider.card.CardProcessorRegistry;

/**
 * Picks the card processor and credentials for a card payment, the way {@link ProviderSelector} does for a
 * mobile money one:
 * <ul>
 *   <li>TEST environment with the mock enabled: the mock card processor, no credentials, unless
 *       {@code gateway.providers.flutterwave.for-test-payments} sends TEST cards to the real processor's test
 *       account</li>
 *   <li>otherwise: the real processor with the platform's credentials</li>
 * </ul>
 * Every card payment is aggregated, whatever the merchant's mode: no merchant processes its own cards, all go
 * through the platform's processor account (docs/accounting-design.md 10.2, C1).
 */
@Component
public class CardProcessorSelector {

    public record Selection(CardProcessor adapter, ProviderCredentials credentials, boolean simulated) {}

    private final CardProcessorRegistry registry;
    private final boolean realForTest;

    public CardProcessorSelector(CardProcessorRegistry registry,
            @Value("${gateway.providers.flutterwave.for-test-payments:false}") boolean realForTest) {
        if (realForTest && registry.real().isEmpty()) {
            throw new IllegalStateException("FLUTTERWAVE_FOR_TEST_PAYMENTS=true needs FLUTTERWAVE_ENABLED=true");
        }
        this.registry = registry;
        this.realForTest = realForTest;
    }

    /** For a new payment. */
    public Selection select(ApiEnvironment env) {
        if (env == ApiEnvironment.TEST && !realForTest && registry.mock().isPresent()) {
            return simulated();
        }
        return real(registry.real().orElseThrow(CardProcessorSelector::notEnabled), env);
    }

    /** For an existing payment (status checks, notifications), using the processor it was created with. */
    public Selection selectFor(Payment p) {
        if (p.isSimulated()) {
            return simulated();
        }
        return real(registry.find(p.getProvider()).orElseThrow(CardProcessorSelector::notEnabled), p.getEnvironment());
    }

    private Selection simulated() {
        CardProcessor mock = registry.mock().orElseThrow(() -> new ApiException(
                ErrorCode.PROVIDER_UNAVAILABLE, "Mock card processor is not enabled"));
        return new Selection(mock, new ProviderCredentials.None(ProviderCode.MOCK), true);
    }

    private static Selection real(CardProcessor adapter, ApiEnvironment env) {
        ProviderCredentials creds = adapter.platformCredentials(env).orElseThrow(() -> new ApiException(
                ErrorCode.PROVIDER_NOT_CONFIGURED, "Platform " + adapter.code() + " credentials are not configured for "
                        + env + " payments"));
        return new Selection(adapter, creds, false);
    }

    private static ApiException notEnabled() {
        return new ApiException(ErrorCode.PROVIDER_UNAVAILABLE, "Card payments are not enabled on this gateway");
    }
}
