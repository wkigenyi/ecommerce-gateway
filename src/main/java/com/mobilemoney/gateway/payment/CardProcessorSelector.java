package com.mobilemoney.gateway.payment;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.ProviderCredentialService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.card.CardProcessor;
import com.mobilemoney.gateway.provider.card.CardProcessorRegistry;

/**
 * Picks the card processor and credentials for a card payment, the way {@link ProviderSelector} does for a
 * mobile money one:
 * <ul>
 *   <li>TEST environment with the mock enabled: the mock card processor, no credentials</li>
 *   <li>DIRECT merchants: the real processor with the merchant's own credentials</li>
 *   <li>AGGREGATOR merchants: the real processor with the platform's credentials</li>
 * </ul>
 * No real processor exists yet, so today only the first applies.
 */
@Component
public class CardProcessorSelector {

    public record Selection(CardProcessor adapter, ProviderCredentials credentials, boolean simulated) {}

    private final CardProcessorRegistry registry;
    private final ProviderCredentialService merchantCredentials;

    public CardProcessorSelector(CardProcessorRegistry registry, ProviderCredentialService merchantCredentials) {
        this.registry = registry;
        this.merchantCredentials = merchantCredentials;
    }

    /** For a new payment. */
    public Selection select(UUID merchantId, AccountMode mode, ApiEnvironment env) {
        if (env == ApiEnvironment.TEST && registry.mock().isPresent()) {
            return simulated();
        }
        CardProcessor adapter = registry.real().orElseThrow(CardProcessorSelector::notEnabled);
        return real(adapter, merchantId, mode);
    }

    /** For an existing payment (status checks, notifications), using the processor it was created with. */
    public Selection selectFor(Payment p) {
        if (p.isSimulated()) {
            return simulated();
        }
        CardProcessor adapter = registry.find(p.getProvider()).orElseThrow(CardProcessorSelector::notEnabled);
        return real(adapter, p.getMerchantId(), p.getAccountMode());
    }

    private Selection simulated() {
        CardProcessor mock = registry.mock().orElseThrow(() -> new ApiException(
                ErrorCode.PROVIDER_UNAVAILABLE, "Mock card processor is not enabled"));
        return new Selection(mock, new ProviderCredentials.None(ProviderCode.MOCK), true);
    }

    private Selection real(CardProcessor adapter, UUID merchantId, AccountMode mode) {
        ProviderCode processor = adapter.code();
        ProviderCredentials creds = mode == AccountMode.DIRECT
                ? merchantCredentials.resolve(merchantId, processor).orElseThrow(() -> new ApiException(
                        ErrorCode.PROVIDER_NOT_CONFIGURED,
                        "Merchant has no " + processor + " credentials configured (DIRECT mode)"))
                : adapter.platformCredentials().orElseThrow(() -> new ApiException(
                        ErrorCode.PROVIDER_NOT_CONFIGURED,
                        "Platform " + processor + " credentials are not configured"));
        return new Selection(adapter, creds, false);
    }

    private static ApiException notEnabled() {
        return new ApiException(ErrorCode.PROVIDER_UNAVAILABLE, "Card payments are not enabled on this gateway");
    }
}
