package com.mobilemoney.gateway.api.v1;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;
import com.mobilemoney.gateway.webhook.WebhookEnqueuer;

/** Lets merchants check their webhook endpoint and signature verification. */
@RestController
@RequestMapping("/api/v1/webhooks")
class WebhookTestController {

    private final WebhookEnqueuer enqueuer;

    WebhookTestController(WebhookEnqueuer enqueuer) {
        this.enqueuer = enqueuer;
    }

    @PostMapping("/test")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, UUID> sendTest(@CurrentMerchant MerchantPrincipal merchant) {
        return Map.of("webhookId", enqueuer.enqueueTest(merchant.merchantId(), merchant.environment()));
    }
}
