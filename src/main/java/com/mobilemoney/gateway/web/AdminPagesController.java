package com.mobilemoney.gateway.web;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.payment.PaymentStatusService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.reconciliation.ReconciliationReportService;
import com.mobilemoney.gateway.reconciliation.ReconciliationService;
import com.mobilemoney.gateway.web.DashboardQueries.PaymentFilter;
import com.mobilemoney.gateway.web.DashboardQueries.StatusTotal;
import com.mobilemoney.gateway.web.DashboardQueries.WebhookFilter;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.webhook.WebhookDispatcher;
import com.mobilemoney.gateway.webhook.WebhookEnqueued;
import com.mobilemoney.gateway.webhook.WebhookOutbox;

/** Admin dashboard: overview, transactions, webhook deliveries and reconciliation. */
@Controller
@RequestMapping("/admin")
class AdminPagesController {

    static final int PAGE_SIZE = 25;

    private final DashboardQueries queries;
    private final PaymentRepository payments;
    private final PaymentStatusService paymentStatus;
    private final MerchantService merchants;
    private final WebhookOutbox outbox;
    private final WebhookDispatcher dispatcher;
    private final ReconciliationService reconciliation;
    private final ReconciliationReportService reports;
    private final Fmt fmt;
    private final Clock clock;

    AdminPagesController(DashboardQueries queries, PaymentRepository payments, PaymentStatusService paymentStatus,
                         MerchantService merchants, WebhookOutbox outbox, WebhookDispatcher dispatcher,
                         ReconciliationService reconciliation, ReconciliationReportService reports, Fmt fmt,
                         Clock clock) {
        this.queries = queries;
        this.payments = payments;
        this.paymentStatus = paymentStatus;
        this.merchants = merchants;
        this.outbox = outbox;
        this.dispatcher = dispatcher;
        this.reconciliation = reconciliation;
        this.reports = reports;
        this.fmt = fmt;
        this.clock = clock;
    }

    @GetMapping
    String overview(Model model, HttpServletRequest req) {
        Instant startOfToday = LocalDate.now(clock.withZone(fmt.zone())).atStartOfDay(fmt.zone()).toInstant();
        model.addAttribute("today", totalsByStatus(queries.statusTotals(null, startOfToday)));
        model.addAttribute("merchantCount", queries.merchantCount());
        model.addAttribute("deadWebhooks", queries.webhookCount(null, WebhookDelivery.Status.DEAD));
        model.addAttribute("pendingWebhooks", queries.webhookCount(null, WebhookDelivery.Status.PENDING));
        model.addAttribute("issueCount", reports.forDay(LocalDate.now(clock.withZone(ZoneOffset.UTC))).issueCount());
        model.addAttribute("recent", queries.payments(PaymentFilter.none(), fmt.zone(), 0, 10, Htmx.requestUri(req)));
        return "admin/overview";
    }

    // --- transactions ---

    @GetMapping("/payments")
    String payments(@RequestParam(required = false) UUID merchantId,
                    @RequestParam(required = false) PaymentStatus status,
                    @RequestParam(required = false) ProviderCode provider,
                    @RequestParam(required = false) ApiEnvironment environment,
                    @RequestParam(required = false) String q,
                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                    @RequestParam(defaultValue = "0") int page, Model model, HttpServletRequest req) {
        var filter = new PaymentFilter(merchantId, status, provider, environment, q, from, to);
        model.addAttribute("filter", filter);
        model.addAttribute("merchantOptions", queries.merchantOptions());
        model.addAttribute("results",
                queries.payments(filter, fmt.zone(), Htmx.page(page), PAGE_SIZE, Htmx.requestUri(req)));
        return "admin/payments";
    }

    @GetMapping("/payments/{id}")
    String payment(@PathVariable UUID id, Model model) {
        Payment p = payments.findById(id).orElseThrow(() -> ApiException.notFound("Payment"));
        model.addAttribute("payment", p);
        model.addAttribute("merchant", merchants.get(p.getMerchantId()));
        model.addAttribute("events", queries.events(id));
        model.addAttribute("deliveries",
                queries.webhooks(new WebhookFilter(null, null, id), 0, 50, "/admin/webhooks").items());
        return "admin/payment";
    }

    /** Re-queries the provider now (also useful for EXPIRED payments that may have a late result). */
    @PostMapping("/payments/{id}/recheck")
    String recheck(@PathVariable UUID id, RedirectAttributes flash) {
        PaymentStatus before = payments.findById(id).orElseThrow(() -> ApiException.notFound("Payment")).getStatus();
        PaymentStatus after = paymentStatus.refresh(id).getStatus();
        flash.addFlashAttribute("success", before == after
                ? "Checked with the provider: still " + after + "."
                : "Checked with the provider: " + before + " → " + after + ".");
        return "redirect:/admin/payments/" + id;
    }

    // --- webhooks ---

    @GetMapping("/webhooks")
    String webhooks(@RequestParam(required = false) WebhookDelivery.Status status,
                    @RequestParam(required = false) UUID merchantId,
                    @RequestParam(required = false) UUID paymentId,
                    @RequestParam(defaultValue = "0") int page, Model model, HttpServletRequest req) {
        var filter = new WebhookFilter(merchantId, status, paymentId);
        model.addAttribute("filter", filter);
        model.addAttribute("merchantOptions", queries.merchantOptions());
        model.addAttribute("results", queries.webhooks(filter, Htmx.page(page), PAGE_SIZE, Htmx.requestUri(req)));
        model.addAttribute("base", "/admin/webhooks");
        model.addAttribute("showMerchant", true);
        return "admin/webhooks";
    }

    @GetMapping("/webhooks/{id}")
    String webhook(@PathVariable UUID id, Model model) {
        WebhookDelivery d = outbox.find(id).orElseThrow(() -> ApiException.notFound("Webhook delivery"));
        model.addAttribute("d", d);
        model.addAttribute("merchant", merchants.get(d.merchantId()));
        model.addAttribute("base", "/admin/webhooks");
        return "admin/webhook";
    }

    /** Re-queues a delivery: htmx gets the updated table row, a plain form post goes back to the detail page. */
    @PostMapping("/webhooks/{id}/replay")
    String replay(@PathVariable UUID id, Model model, HttpServletRequest req, RedirectAttributes flash) {
        WebhookDelivery d = outbox.find(id).orElseThrow(() -> ApiException.notFound("Webhook delivery"));
        return replay(d, outbox, dispatcher, clock, merchants.get(d.merchantId()).getCode(), "/admin/webhooks",
                true, model, req, flash);
    }

    static String replay(WebhookDelivery d, WebhookOutbox outbox, WebhookDispatcher dispatcher, Clock clock,
                         String merchantCode, String base, boolean showMerchant, Model model,
                         HttpServletRequest req, RedirectAttributes flash) {
        outbox.replay(d.id(), clock.instant());
        dispatcher.onEnqueued(new WebhookEnqueued(d.id()));
        if (!Htmx.isHtmx(req)) {
            flash.addFlashAttribute("success", "Webhook re-queued for delivery.");
            return "redirect:" + base + "/" + d.id();
        }
        WebhookDelivery updated = outbox.find(d.id()).orElseThrow();
        model.addAttribute("w", new DashboardQueries.WebhookRow(updated, merchantCode));
        model.addAttribute("base", base);
        model.addAttribute("showMerchant", showMerchant);
        model.addAttribute("replayed", true);
        return "fragments/webhooks :: row";
    }

    // --- reconciliation ---

    @GetMapping("/reconciliation")
    String reconciliation(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                          LocalDate date, Model model) {
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        LocalDate day = date == null || date.isAfter(today) ? today : date;
        model.addAttribute("report", reports.forDay(day));
        model.addAttribute("day", day);
        model.addAttribute("previousDay", day.minusDays(1));
        model.addAttribute("nextDay", day.isBefore(today) ? day.plusDays(1) : null);
        model.addAttribute("merchantCodes", merchantCodes());
        return "admin/reconciliation";
    }

    @PostMapping("/reconciliation/run")
    String runReconciliation(RedirectAttributes flash) {
        var r = reconciliation.runOnce();
        flash.addFlashAttribute("success", "Reconciliation run: %d checked, %d resolved, %d expired, %d errors."
                .formatted(r.checked(), r.resolved(), r.expired(), r.errors()));
        return "redirect:/admin/reconciliation";
    }

    private Map<UUID, String> merchantCodes() {
        Map<UUID, String> codes = new HashMap<>();
        queries.merchantOptions().forEach(m -> codes.put(m.id(), m.code()));
        return codes;
    }

    /**
     * Keyed by status name (templates index it as {@code today['SUCCESSFUL']}); every status is present,
     * zero when there were none.
     */
    static Map<String, StatusTotal> totalsByStatus(List<StatusTotal> totals) {
        Map<String, StatusTotal> map = new LinkedHashMap<>();
        for (PaymentStatus s : PaymentStatus.values()) {
            map.put(s.name(), new StatusTotal(s, 0, 0));
        }
        totals.forEach(t -> map.put(t.status().name(), t));
        return map;
    }
}
