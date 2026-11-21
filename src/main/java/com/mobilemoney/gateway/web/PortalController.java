package com.mobilemoney.gateway.web;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.ledger.LedgerService;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.ApiKeyService;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.web.DashboardQueries.PaymentFilter;
import com.mobilemoney.gateway.web.DashboardQueries.WebhookFilter;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.webhook.WebhookDispatcher;
import com.mobilemoney.gateway.webhook.WebhookEnqueuer;
import com.mobilemoney.gateway.webhook.WebhookOutbox;

/**
 * Merchant portal. Every query is scoped to the logged-in user's merchant; ids belonging to another
 * merchant are answered with 404, exactly like ids that don't exist.
 */
@Controller
@RequestMapping("/portal")
class PortalController {

    private static final Duration OVERVIEW_WINDOW = Duration.ofDays(7);

    private final DashboardQueries queries;
    private final PaymentRepository payments;
    private final MerchantService merchants;
    private final ApiKeyService apiKeys;
    private final LedgerService ledger;
    private final WebhookOutbox outbox;
    private final WebhookDispatcher dispatcher;
    private final WebhookEnqueuer enqueuer;
    private final Fmt fmt;
    private final Clock clock;

    PortalController(DashboardQueries queries, PaymentRepository payments, MerchantService merchants,
                     ApiKeyService apiKeys, LedgerService ledger, WebhookOutbox outbox, WebhookDispatcher dispatcher,
                     WebhookEnqueuer enqueuer, Fmt fmt, Clock clock) {
        this.queries = queries;
        this.payments = payments;
        this.merchants = merchants;
        this.apiKeys = apiKeys;
        this.ledger = ledger;
        this.outbox = outbox;
        this.dispatcher = dispatcher;
        this.enqueuer = enqueuer;
        this.fmt = fmt;
        this.clock = clock;
    }

    @GetMapping
    String overview(@AuthenticationPrincipal AppUserDetails user, Model model, HttpServletRequest req) {
        UUID merchantId = merchantId(user);
        model.addAttribute("week", AdminPagesController.totalsByStatus(
                queries.statusTotals(merchantId, clock.instant().minus(OVERVIEW_WINDOW))));
        model.addAttribute("balances", ledger.balances(merchantId));
        model.addAttribute("deadWebhooks", queries.webhookCount(merchantId, WebhookDelivery.Status.DEAD));
        model.addAttribute("recent", queries.payments(PaymentFilter.none().forMerchant(merchantId), fmt.zone(), 0,
                10, Htmx.requestUri(req)));
        return "portal/overview";
    }

    // --- transactions ---

    @GetMapping("/payments")
    String payments(@AuthenticationPrincipal AppUserDetails user,
                    @RequestParam(required = false) PaymentStatus status,
                    @RequestParam(required = false) ProviderCode provider,
                    @RequestParam(required = false) ApiEnvironment environment,
                    @RequestParam(required = false) String q,
                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                    @RequestParam(defaultValue = "0") int page, Model model, HttpServletRequest req) {
        var filter = new PaymentFilter(merchantId(user), status, provider, environment, q, from, to);
        model.addAttribute("filter", filter);
        model.addAttribute("results", queries.payments(filter, fmt.zone(), Htmx.page(page),
                AdminPagesController.PAGE_SIZE, Htmx.requestUri(req)));
        return "portal/payments";
    }

    @GetMapping("/payments/{id}")
    String payment(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id, Model model) {
        Payment p = payments.findById(id).filter(x -> x.getMerchantId().equals(merchantId(user)))
                .orElseThrow(() -> ApiException.notFound("Payment"));
        model.addAttribute("payment", p);
        // Merchants see the status history; raw provider calls stay admin-only.
        model.addAttribute("events", queries.events(id).stream().filter(DashboardQueries.EventRow::stateChange)
                .toList());
        model.addAttribute("deliveries",
                queries.webhooks(new WebhookFilter(p.getMerchantId(), null, id), 0, 50, "/portal/webhooks").items());
        return "portal/payment";
    }

    // --- API keys ---

    @GetMapping("/api-keys")
    String apiKeys(@AuthenticationPrincipal AppUserDetails user, Model model) {
        model.addAttribute("keys", apiKeys.list(merchantId(user)));
        model.addAttribute("keysBase", "/portal/api-keys");
        return "portal/api-keys";
    }

    /** htmx: the new key is in this response only; it is never stored or shown again. */
    @PostMapping("/api-keys")
    String issueKey(@AuthenticationPrincipal AppUserDetails user, @RequestParam ApiEnvironment environment,
                    Model model) {
        UUID merchantId = merchantId(user);
        model.addAttribute("issued", apiKeys.issue(merchantId, environment));
        model.addAttribute("keys", apiKeys.list(merchantId));
        model.addAttribute("keysBase", "/portal/api-keys");
        return "fragments/api-keys :: issued";
    }

    @PostMapping("/api-keys/{keyId}/revoke")
    String revokeKey(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID keyId, Model model) {
        model.addAttribute("key", apiKeys.revoke(merchantId(user), keyId));
        model.addAttribute("keysBase", "/portal/api-keys");
        return "fragments/api-keys :: keyRow";
    }

    // --- webhooks ---

    @GetMapping("/webhooks")
    String webhooks(@AuthenticationPrincipal AppUserDetails user,
                    @RequestParam(required = false) WebhookDelivery.Status status,
                    @RequestParam(defaultValue = "0") int page, Model model, HttpServletRequest req) {
        UUID merchantId = merchantId(user);
        var filter = new WebhookFilter(merchantId, status, null);
        model.addAttribute("merchant", merchants.get(merchantId));
        model.addAttribute("filter", filter);
        model.addAttribute("results", queries.webhooks(filter, Htmx.page(page), AdminPagesController.PAGE_SIZE,
                Htmx.requestUri(req)));
        model.addAttribute("base", "/portal/webhooks");
        model.addAttribute("showMerchant", false);
        return "portal/webhooks";
    }

    @PostMapping("/webhooks/url")
    String updateWebhookUrl(@AuthenticationPrincipal AppUserDetails user,
                            @RequestParam(defaultValue = "") String webhookUrl, RedirectAttributes flash) {
        try {
            merchants.update(merchantId(user), new MerchantService.UpdateCommand(null, null, webhookUrl, null, null));
            flash.addFlashAttribute("success", webhookUrl.isBlank() ? "Webhook URL removed." : "Webhook URL saved.");
        } catch (ApiException e) {
            if (e.code() == ErrorCode.NOT_FOUND) {
                throw e;
            }
            flash.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/portal/webhooks";
    }

    /** htmx: rotates the signing secret; the new one is shown once. */
    @PostMapping("/webhooks/secret")
    String rotateSecret(@AuthenticationPrincipal AppUserDetails user, Model model) {
        model.addAttribute("secret", merchants.rotateWebhookSecret(merchantId(user)).webhookSecret());
        return "fragments/secrets :: webhookSecret";
    }

    /** htmx: queues a {@code webhook.test} delivery and returns its row for the deliveries table. */
    @PostMapping("/webhooks/test")
    String sendTest(@AuthenticationPrincipal AppUserDetails user,
                    @RequestParam(defaultValue = "TEST") ApiEnvironment environment, Model model) {
        Merchant m = merchants.get(merchantId(user));
        UUID id = enqueuer.enqueueTest(m.getId(), environment);
        model.addAttribute("w", new DashboardQueries.WebhookRow(outbox.find(id).orElseThrow(), m.getCode()));
        model.addAttribute("base", "/portal/webhooks");
        model.addAttribute("showMerchant", false);
        model.addAttribute("message", "Test webhook queued to " + m.getWebhookUrl() + ".");
        return "fragments/webhooks :: testSent";
    }

    @GetMapping("/webhooks/{id}")
    String webhook(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id, Model model) {
        model.addAttribute("d", ownDelivery(user, id));
        model.addAttribute("base", "/portal/webhooks");
        return "portal/webhook";
    }

    @PostMapping("/webhooks/{id}/replay")
    String replay(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id, Model model,
                  HttpServletRequest req, RedirectAttributes flash) {
        WebhookDelivery d = ownDelivery(user, id);
        return AdminPagesController.replay(d, outbox, dispatcher, clock, null, "/portal/webhooks", false, model,
                req, flash);
    }

    private WebhookDelivery ownDelivery(AppUserDetails user, UUID id) {
        return outbox.find(id).filter(d -> d.merchantId().equals(merchantId(user)))
                .orElseThrow(() -> ApiException.notFound("Webhook delivery"));
    }

    private static UUID merchantId(AppUserDetails user) {
        if (user.merchantId() == null) {
            throw ApiException.notFound("Merchant");
        }
        return user.merchantId();
    }
}
