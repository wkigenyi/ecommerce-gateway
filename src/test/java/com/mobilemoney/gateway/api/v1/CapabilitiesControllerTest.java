package com.mobilemoney.gateway.api.v1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.MerchantCapabilities;
import com.mobilemoney.gateway.security.MerchantPrincipal;
import com.mobilemoney.gateway.webhook.MerchantWebhooks;

class CapabilitiesControllerTest {

    /** The integration tests allow local URLs, so there no URL is ever a problem. */
    @Test
    void aUrlThatLiveEventsCannotUseIsAProblemForALiveKeyOnly() {
        MerchantCapabilities capabilities = mock(MerchantCapabilities.class);
        when(capabilities.methods(any())).thenReturn(List.of());
        MerchantWebhooks webhooks = mock(MerchantWebhooks.class);
        when(webhooks.check(any())).thenReturn(new MerchantWebhooks.Check("http://shop.example/hook",
                MerchantWebhooks.State.WORKING, "must use https", null, null, 0));
        CapabilitiesController controller = new CapabilitiesController(capabilities, webhooks);

        assertThat(controller.capabilities(key(ApiEnvironment.LIVE)).webhook().problem()).isEqualTo("must use https");
        assertThat(controller.capabilities(key(ApiEnvironment.TEST)).webhook().problem()).isNull();
    }

    private static MerchantPrincipal key(ApiEnvironment environment) {
        return new MerchantPrincipal(UUID.randomUUID(), "shop", AccountMode.AGGREGATOR, environment, UUID.randomUUID());
    }
}
