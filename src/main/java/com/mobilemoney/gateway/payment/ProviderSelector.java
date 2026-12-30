package com.mobilemoney.gateway.payment;

import java.net.URI;
import java.util.EnumSet;
import java.util.Set;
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
 *   <li>TEST environment with the mock enabled: the mock adapter, no credentials, unless the network's
 *       {@code for-test-payments} sends its TEST payments to its sandbox</li>
 *   <li>DIRECT merchants: the network's adapter with the merchant's own credentials</li>
 *   <li>AGGREGATOR merchants: the network's adapter with the platform's credentials</li>
 * </ul>
 * A network with {@code for-test-payments} takes no LIVE payments: its address is the sandbox, where no money moves,
 * and a LIVE payment "paid" there would be owed to the merchant.
 */
@Component
public class ProviderSelector {

    public record Selection(PaymentProvider adapter, ProviderCredentials credentials, boolean simulated) {}

    private final ProviderRegistry registry;
    private final ProviderCredentialService merchantCredentials;
    private final GatewayProperties props;
    private final Set<ProviderCode> sandboxForTest = EnumSet.noneOf(ProviderCode.class);

    public ProviderSelector(ProviderRegistry registry, ProviderCredentialService merchantCredentials,
                            GatewayProperties props) {
        this.registry = registry;
        this.merchantCredentials = merchantCredentials;
        this.props = props;
        var mtn = props.providers().mtn();
        if (mtn != null && mtn.forTestPayments()) {
            requireSandbox(ProviderCode.MTN, mtn.baseUrl(), "sandbox.momodeveloper.mtn.com");
            if (!"sandbox".equals(mtn.targetEnvironment())) {
                throw new IllegalStateException("MTN_FOR_TEST_PAYMENTS=true needs MTN_TARGET_ENVIRONMENT=sandbox");
            }
            if (blank(mtn.subscriptionKey()) || blank(mtn.apiUser()) || blank(mtn.apiKey())) {
                throw new IllegalStateException(
                        "MTN_FOR_TEST_PAYMENTS=true needs MTN_SUBSCRIPTION_KEY, MTN_API_USER and MTN_API_KEY");
            }
            sandboxForTest.add(ProviderCode.MTN);
        }
        var airtel = props.providers().airtel();
        if (airtel != null && airtel.forTestPayments()) {
            requireSandbox(ProviderCode.AIRTEL, airtel.baseUrl(), "openapiuat.airtel.africa");
            if (blank(airtel.clientId()) || blank(airtel.clientSecret())) {
                throw new IllegalStateException(
                        "AIRTEL_FOR_TEST_PAYMENTS=true needs AIRTEL_CLIENT_ID and AIRTEL_CLIENT_SECRET");
            }
            sandboxForTest.add(ProviderCode.AIRTEL);
        }
    }

    /** At any other address a TEST payment could charge a real wallet. This computer is allowed, for a stand-in. */
    private void requireSandbox(ProviderCode network, String baseUrl, String sandboxHost) {
        if (!registry.isEnabled(network)) {
            throw new IllegalStateException(network + "_FOR_TEST_PAYMENTS=true needs " + network + "_ENABLED=true");
        }
        String host = blank(baseUrl) ? null : URI.create(baseUrl.trim()).getHost();
        if (!sandboxHost.equalsIgnoreCase(host) && !"localhost".equalsIgnoreCase(host)) {
            throw new IllegalStateException(network + "_FOR_TEST_PAYMENTS=true needs " + network
                    + "_BASE_URL=https://" + sandboxHost + ", so that TEST payments cannot reach real wallets");
        }
    }

    /** For a new payment. */
    public Selection select(UUID merchantId, AccountMode mode, ApiEnvironment env, ProviderCode network) {
        boolean sandbox = sandboxForTest.contains(network);
        if (sandbox && env == ApiEnvironment.LIVE) {
            throw new ApiException(ErrorCode.PROVIDER_UNAVAILABLE,
                    network + " is connected to its sandbox on this gateway: only TEST payments are possible");
        }
        boolean simulate = env == ApiEnvironment.TEST && !sandbox && registry.isEnabled(ProviderCode.MOCK);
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
