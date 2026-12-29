package com.mobilemoney.gateway.admin.api;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.webhook.MerchantWebhooks;
import com.mobilemoney.gateway.webhook.WebhookEnqueuer;

/** One merchant's webhooks, for admins: do they work (shown before approving it for live), test, resend missed. */
@RestController
@RequestMapping({"/api/admin/merchants/{id}/webhooks", "/api/ui/admin/merchants/{id}/webhooks"})
class AdminMerchantWebhookController {

    private final MerchantWebhooks webhooks;
    private final WebhookEnqueuer enqueuer;

    AdminMerchantWebhookController(MerchantWebhooks webhooks, WebhookEnqueuer enqueuer) {
        this.webhooks = webhooks;
        this.enqueuer = enqueuer;
    }

    @GetMapping("/check")
    MerchantWebhooks.Check check(@PathVariable UUID id) {
        return webhooks.check(id);
    }

    @PostMapping("/test")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Queued test(@PathVariable UUID id, @RequestParam(defaultValue = "TEST") ApiEnvironment environment) {
        return new Queued(enqueuer.enqueueTest(id, environment));
    }

    @PostMapping("/resend-missed")
    Resent resendMissed(@PathVariable UUID id) {
        return new Resent(webhooks.resendMissed(id));
    }

    record Queued(UUID webhookId) {}

    record Resent(int queued) {}
}
