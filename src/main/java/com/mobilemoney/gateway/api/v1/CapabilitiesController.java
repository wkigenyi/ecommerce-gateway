package com.mobilemoney.gateway.api.v1;

import java.time.Instant;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.MerchantCapabilities;
import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;
import com.mobilemoney.gateway.webhook.MerchantWebhooks;

/** What the key in use can do now: a shop asks when it connects, and again from time to time. */
@RestController
@RequestMapping("/api/v1/capabilities")
class CapabilitiesController {

    /** {@code problem}: why events of this key's environment cannot be sent to the URL. */
    record Webhook(String url, MerchantWebhooks.State state, String problem, Instant lastDeliveredAt,
                   String lastError) {}

    record Capabilities(String merchantCode, ApiEnvironment environment, List<String> currencies,
                        List<MerchantCapabilities.Method> paymentMethods, Webhook webhook) {}

    private final MerchantCapabilities capabilities;
    private final MerchantWebhooks webhooks;

    CapabilitiesController(MerchantCapabilities capabilities, MerchantWebhooks webhooks) {
        this.capabilities = capabilities;
        this.webhooks = webhooks;
    }

    @GetMapping
    Capabilities capabilities(@CurrentMerchant MerchantPrincipal merchant) {
        List<MerchantCapabilities.Method> methods = capabilities.methods(merchant);
        List<String> currencies = methods.stream().flatMap(m -> m.limits().stream())
                .map(MerchantCapabilities.Limit::currency).distinct().toList();
        MerchantWebhooks.Check check = webhooks.check(merchant.merchantId());
        return new Capabilities(merchant.merchantCode(), merchant.environment(), currencies, methods,
                new Webhook(check.webhookUrl(), check.state(),
                        merchant.environment() == ApiEnvironment.LIVE ? check.liveProblem() : null,
                        check.lastDeliveredAt(), check.lastError()));
    }
}
