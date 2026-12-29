package com.mobilemoney.gateway.ui.api;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.web.PageResponse;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.ui.query.UiQueries;
import com.mobilemoney.gateway.ui.query.UiQueries.WebhookFilter;
import com.mobilemoney.gateway.ui.query.UiQueries.WebhookRow;
import com.mobilemoney.gateway.ui.query.Fmt;
import com.mobilemoney.gateway.ui.query.PageView;
import com.mobilemoney.gateway.webhook.MerchantWebhooks;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.webhook.WebhookDispatcher;
import com.mobilemoney.gateway.webhook.WebhookEnqueued;
import com.mobilemoney.gateway.webhook.WebhookEnqueuer;
import com.mobilemoney.gateway.webhook.WebhookOutbox;

/**
 * Webhook deliveries for the web UI: lists, one delivery with its signed payload, and
 * replay. Merchant users see and replay only their own merchant's deliveries (another merchant's is a 404),
 * and manage their endpoint: URL, test event, signing secret rotation.
 */
@RestController
@RequestMapping("/api/ui")
class UiWebhooksController {

    private final UiQueries queries;
    private final WebhookOutbox outbox;
    private final WebhookDispatcher dispatcher;
    private final WebhookEnqueuer enqueuer;
    private final MerchantService merchants;
    private final MerchantWebhooks merchantWebhooks;
    private final Fmt fmt;
    private final Clock clock;

    UiWebhooksController(UiQueries queries, WebhookOutbox outbox, WebhookDispatcher dispatcher,
                         WebhookEnqueuer enqueuer, MerchantService merchants, MerchantWebhooks merchantWebhooks,
                         Fmt fmt, Clock clock) {
        this.merchantWebhooks = merchantWebhooks;
        this.queries = queries;
        this.outbox = outbox;
        this.dispatcher = dispatcher;
        this.enqueuer = enqueuer;
        this.merchants = merchants;
        this.fmt = fmt;
        this.clock = clock;
    }

    // --- lists ---

    @GetMapping("/admin/webhooks")
    PageResponse<DeliveryRow> adminList(@RequestParam(required = false) UUID merchantId,
                                        @RequestParam(required = false) WebhookDelivery.Status status,
                                        @RequestParam(required = false) UUID paymentId,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "" + UiPaymentsController.DEFAULT_SIZE) int size) {
        return list(new WebhookFilter(merchantId, status, paymentId), page, size);
    }

    @GetMapping("/portal/webhooks")
    PageResponse<DeliveryRow> portalList(@AuthenticationPrincipal AppUserDetails user,
                                         @RequestParam(required = false) WebhookDelivery.Status status,
                                         @RequestParam(required = false) UUID paymentId,
                                         @RequestParam(defaultValue = "0") int page,
                                         @RequestParam(defaultValue = "" + UiPaymentsController.DEFAULT_SIZE) int size) {
        return list(new WebhookFilter(user.merchantId(), status, paymentId), page, size);
    }

    // --- one delivery ---

    @GetMapping("/admin/webhooks/{id}")
    DeliveryDetail adminDelivery(@PathVariable UUID id) {
        return detail(find(id));
    }

    @GetMapping("/portal/webhooks/{id}")
    DeliveryDetail portalDelivery(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id) {
        return detail(own(user, id));
    }

    /** Queues the delivery again now, whatever its status (DELIVERED too: the UI confirms that first). */
    @PostMapping("/admin/webhooks/{id}/replay")
    DeliveryRow adminReplay(@PathVariable UUID id) {
        return replay(find(id));
    }

    @PostMapping("/portal/webhooks/{id}/replay")
    DeliveryRow portalReplay(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id) {
        return replay(own(user, id));
    }

    // --- the merchant's endpoint ---

    @GetMapping("/portal/webhook-settings")
    WebhookSettings settings(@AuthenticationPrincipal AppUserDetails user) {
        return new WebhookSettings(merchants.get(user.merchantId()).getWebhookUrl());
    }

    /** An empty URL stops webhooks. Invalid URLs are a 400 VALIDATION_FAILED with the reason. */
    @PutMapping("/portal/webhook-settings")
    WebhookSettings updateSettings(@AuthenticationPrincipal AppUserDetails user,
                                   @Valid @RequestBody UpdateSettings req) {
        String url = req.webhookUrl() == null ? "" : req.webhookUrl();
        Merchant m = merchants.update(user.merchantId(), MerchantService.UpdateCommand.webhookUrl(url));
        return new WebhookSettings(m.getWebhookUrl());
    }

    /** Queues a {@code webhook.test} event to the configured URL (400 when there is none). */
    @PostMapping("/portal/webhook-settings/test")
    DeliveryRow sendTest(@AuthenticationPrincipal AppUserDetails user,
                         @RequestParam(defaultValue = "TEST") ApiEnvironment environment) {
        UUID id = enqueuer.enqueueTest(user.merchantId(), environment);
        return DeliveryRow.of(outbox.find(id).orElseThrow(), null);
    }

    /** The new secret is in this response only; it is never stored in plaintext or shown again. */
    @PostMapping("/portal/webhook-settings/secret")
    RotatedSecret rotateSecret(@AuthenticationPrincipal AppUserDetails user) {
        return new RotatedSecret(merchants.rotateWebhookSecret(user.merchantId()).webhookSecret());
    }

    /** Whether the webhooks work, and how many payment events of the last 7 days were missed. */
    @GetMapping("/portal/webhook-settings/check")
    MerchantWebhooks.Check check(@AuthenticationPrincipal AppUserDetails user) {
        return merchantWebhooks.check(user.merchantId());
    }

    /** Queues those missed events again (400 when there is no URL). */
    @PostMapping("/portal/webhook-settings/resend-missed")
    Resent resendMissed(@AuthenticationPrincipal AppUserDetails user) {
        return new Resent(merchantWebhooks.resendMissed(user.merchantId()));
    }

    // --- helpers ---

    private PageResponse<DeliveryRow> list(WebhookFilter filter, int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.clamp(size, 1, UiPaymentsController.MAX_SIZE);
        PageView<WebhookRow> result = queries.webhooks(filter, safePage, safeSize);
        List<DeliveryRow> items = result.items().stream()
                .map(r -> DeliveryRow.of(r.delivery(), r.merchantCode()))
                .toList();
        int totalPages = (int) ((result.total() + safeSize - 1) / safeSize);
        return new PageResponse<>(items, safePage, safeSize, result.total(), totalPages);
    }

    private WebhookDelivery find(UUID id) {
        return outbox.find(id).orElseThrow(() -> ApiException.notFound("Webhook delivery"));
    }

    private WebhookDelivery own(AppUserDetails user, UUID id) {
        return outbox.find(id).filter(d -> d.merchantId().equals(user.merchantId()))
                .orElseThrow(() -> ApiException.notFound("Webhook delivery"));
    }

    private DeliveryDetail detail(WebhookDelivery d) {
        Merchant m = merchants.get(d.merchantId());
        return new DeliveryDetail(DeliveryRow.of(d, m.getCode()), m.getName(), fmt.prettyJson(d.payload()));
    }

    private DeliveryRow replay(WebhookDelivery d) {
        dispatcher.requireTarget(d.id());
        outbox.replay(d.id(), clock.instant());
        dispatcher.onEnqueued(new WebhookEnqueued(d.id()));
        WebhookDelivery updated = outbox.find(d.id()).orElseThrow();
        return DeliveryRow.of(updated, null);
    }

    /** {@code paymentId} is null for test events; {@code merchantCode} is set on admin lists and details. */
    record DeliveryRow(UUID id, UUID merchantId, String merchantCode, UUID paymentId, String eventType,
                       String targetUrl, WebhookDelivery.Status status, int attempts, Instant nextAttemptAt,
                       Integer lastResponseCode, String lastError, Instant createdAt, Instant deliveredAt) {
        static DeliveryRow of(WebhookDelivery d, String merchantCode) {
            return new DeliveryRow(d.id(), d.merchantId(), merchantCode, d.paymentId(), d.eventType(),
                    d.targetUrl(), d.status(), d.attempts(), d.nextAttemptAt(), d.lastResponseCode(), d.lastError(),
                    d.createdAt(), d.deliveredAt());
        }
    }

    /** {@code payload}: the exact signed body, pretty-printed for reading. */
    record DeliveryDetail(DeliveryRow delivery, String merchantName, String payload) {}

    record WebhookSettings(String webhookUrl) {}

    record UpdateSettings(@Size(max = 1024) String webhookUrl) {}

    record Resent(int queued) {}

    record RotatedSecret(String webhookSecret) {}
}
