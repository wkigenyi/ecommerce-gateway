package com.mobilemoney.gateway.payment;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.ProviderCredentialService;
import com.mobilemoney.gateway.provider.PaymentProvider;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderRegistry;

/**
 * Picks the adapter and credentials for a payment:
 * <ul>
 *   <li>TEST environment with the mock enabled: the mock adapter, no credentials</li>
 *   <li>DIRECT merchants: the network's adapter with the merchant's own credentials</li>
 *   <li>AGGREGATOR merchants: the network's adapter with the platform's credentials</li>
 * </ul>
 */
@Component
public class ProviderSelector {

    public record Selection(PaymentProvider adapter, ProviderCredentials credentials, boolean simulated) {}

    private final ProviderRegistry registry;
    private final ProviderCredentialService merchantCredentials;
    private final GatewayProperties props;

    public ProviderSelector(ProviderRegistry registry, ProviderCredentialService merchantCredentials,
                            GatewayProperties props) {
        this.registry = registry;
        this.merchantCredentials = merchantCredentials;
        this.props = props;
    }

    /** For a new payment. */
    public Selection select(UUID merchantId, AccountMode mode, ApiEnvironment env, ProviderCode network) {
        boolean simulate = env == ApiEnvironment.TEST && registry.isEnabled(ProviderCode.MOCK);
        return resolve(merchantId, mode, network, simulate);
    }

    /** For an existing payment (status checks), using the same adapter it was created with. */
    public Selection selectFor(Payment p) {
        return resolve(p.getMerchantId(), p.getAccountMode(), p.getProvider(), p.isSimulated());
    }

    private Selection resolve(UUID merchantId, AccountMode mode, ProviderCode network, boolean simulated) {
        if (simulated) {
            PaymentProvider mock = registry.find(ProviderCode.MOCK).orElseThrow(() -> new ApiException(
                    ErrorCode.PROVIDER_UNAVAILABLE, "Mock provider is not enabled"));
            return new Selection(mock, new ProviderCredentials.None(ProviderCode.MOCK), true);
        }
        PaymentProvider adapter = registry.find(network).orElseThrow(() -> new ApiException(
                ErrorCode.PROVIDER_UNAVAILABLE, network + " payments are not enabled on this gateway"));
        ProviderCredentials creds = mode == AccountMode.DIRECT
                ? merchantCredentials.resolve(merchantId, network).orElseThrow(() -> new ApiException(
                        ErrorCode.PROVIDER_NOT_CONFIGURED,
                        "Merchant has no " + network + " credentials configured (DIRECT mode)"))
                : platformCredentials(network);
        return new Selection(adapter, creds, false);
    }

    private ProviderCredentials platformCredentials(ProviderCode network) {
        return switch (network) {
            case MTN -> {
                var m = props.providers().mtn();
                if (blank(m.subscriptionKey()) || blank(m.apiUser()) || blank(m.apiKey())) {
                    throw notConfigured(network);
                }
                yield new ProviderCredentials.Mtn(m.subscriptionKey(), m.apiUser(), m.apiKey());
            }
            case AIRTEL -> {
                var a = props.providers().airtel();
                if (blank(a.clientId()) || blank(a.clientSecret())) {
                    throw notConfigured(network);
                }
                yield new ProviderCredentials.Airtel(a.clientId(), a.clientSecret(),
                        blank(a.callbackHashKey()) ? null : a.callbackHashKey());
            }
            case MOCK -> new ProviderCredentials.None(ProviderCode.MOCK);
            case FLUTTERWAVE -> throw new ApiException(ErrorCode.PROVIDER_UNAVAILABLE,
                    "FLUTTERWAVE is a card processor, not a mobile money network");
        };
    }

    private static ApiException notConfigured(ProviderCode network) {
        return new ApiException(ErrorCode.PROVIDER_NOT_CONFIGURED,
                "Platform " + network + " credentials are not configured");
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
