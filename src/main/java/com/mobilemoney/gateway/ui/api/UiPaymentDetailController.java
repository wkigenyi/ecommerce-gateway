package com.mobilemoney.gateway.ui.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.payment.PaymentStatusService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.web.DashboardQueries;
import com.mobilemoney.gateway.web.DashboardQueries.EventRow;
import com.mobilemoney.gateway.web.DashboardQueries.WebhookFilter;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.web.Fmt;

/**
 * One payment for the web UI, as the dashboard's detail pages show it. Admins get everything, including the
 * raw event log and provider internals; merchant users get their own payments only, with the status history
 * but not provider calls (the portal page's rule), and admin-only fields left null.
 */
@RestController
@RequestMapping("/api/ui")
class UiPaymentDetailController {

    /** Deliveries listed with a payment, as on the dashboard. */
    static final int MAX_DELIVERIES = 50;

    private final PaymentRepository payments;
    private final MerchantService merchants;
    private final PaymentStatusService paymentStatus;
    private final DashboardQueries queries;
    private final Fmt fmt;

    UiPaymentDetailController(PaymentRepository payments, MerchantService merchants,
                              PaymentStatusService paymentStatus, DashboardQueries queries, Fmt fmt) {
        this.payments = payments;
        this.merchants = merchants;
        this.paymentStatus = paymentStatus;
        this.queries = queries;
        this.fmt = fmt;
    }

    @GetMapping("/admin/payments/{id}")
    @Transactional(readOnly = true)
    PaymentDetail adminPayment(@PathVariable UUID id) {
        Payment p = payments.findById(id).orElseThrow(() -> ApiException.notFound("Payment"));
        return detail(p, true);
    }

    @GetMapping("/portal/payments/{id}")
    @Transactional(readOnly = true)
    PaymentDetail portalPayment(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id) {
        // Another merchant's payment is a plain 404, so ids can't be probed.
        Payment p = payments.findById(id).filter(x -> x.getMerchantId().equals(user.merchantId()))
                .orElseThrow(() -> ApiException.notFound("Payment"));
        return detail(p, false);
    }

    /** Re-queries the provider now (also for EXPIRED payments that may have a late result). */
    @PostMapping("/admin/payments/{id}/recheck")
    RecheckResult recheck(@PathVariable UUID id) {
        PaymentStatus before = payments.findById(id).orElseThrow(() -> ApiException.notFound("Payment"))
                .getStatus();
        PaymentStatus after = paymentStatus.refresh(id).getStatus();
        return new RecheckResult(id, before, after);
    }

    private PaymentDetail detail(Payment p, boolean admin) {
        Merchant m = merchants.get(p.getMerchantId());
        List<EventItem> events = queries.events(p.getId()).stream()
                .filter(e -> admin || e.stateChange())
                .map(e -> new EventItem(e.id(), e.type(), e.fromStatus(), e.toStatus(),
                        admin && e.detail() != null ? fmt.prettyJson(e.detail()) : null, e.createdAt()))
                .toList();
        List<DeliveryItem> deliveries = queries
                .webhooks(new WebhookFilter(admin ? null : p.getMerchantId(), null, p.getId()), 0, MAX_DELIVERIES,
                        null)
                .items().stream()
                .map(w -> DeliveryItem.of(w.delivery()))
                .toList();
        return new PaymentDetail(p.getId(), m.getId(), m.getCode(), m.getName(), p.getMerchantReference(),
                p.getProvider(), p.isSimulated(), p.getEnvironment(), admin ? p.getAccountMode() : null,
                p.getStatus(), p.getStatus().isTerminal(), p.getAmount(), p.getCurrency(), fmt.msisdn(p.getMsisdn()),
                p.getDescription(), p.getFailureReason(),
                admin ? p.getCallbackUrl() : null, admin ? p.getIdempotencyKey() : null,
                admin ? p.getProviderRef() : null, p.getProviderTransactionId(),
                admin ? p.getProviderStatus() : null, admin ? p.getCheckCount() : null,
                admin ? p.getLastCheckedAt() : null, p.getCreatedAt(), p.getCompletedAt(), events, deliveries);
    }

    /**
     * {@code accountMode}, {@code callbackUrl}, {@code idempotencyKey}, {@code providerRef},
     * {@code providerStatus}, {@code checkCount} and {@code lastCheckedAt} are admin only (null in the portal).
     * {@code terminal}: the status can never change again, so a re-check is pointless.
     */
    record PaymentDetail(UUID id, UUID merchantId, String merchantCode, String merchantName,
                         String merchantReference, ProviderCode provider, boolean simulated,
                         ApiEnvironment environment, AccountMode accountMode, PaymentStatus status, boolean terminal,
                         long amount, String currency, String msisdn, String description, String failureReason,
                         String callbackUrl, String idempotencyKey, String providerRef, String providerTransactionId,
                         String providerStatus, Integer checkCount, Instant lastCheckedAt, Instant createdAt,
                         Instant completedAt, List<EventItem> events, List<DeliveryItem> deliveries) {}

    /** {@code detail} is pretty-printed JSON with personal data already masked; admin only. */
    record EventItem(long id, String type, String fromStatus, String toStatus, String detail, Instant createdAt) {}

    record DeliveryItem(UUID id, String eventType, String targetUrl, WebhookDelivery.Status status, int attempts,
                        Instant nextAttemptAt, Integer lastResponseCode, String lastError, Instant createdAt,
                        Instant deliveredAt) {
        static DeliveryItem of(WebhookDelivery d) {
            return new DeliveryItem(d.id(), d.eventType(), d.targetUrl(), d.status(), d.attempts(), d.nextAttemptAt(),
                    d.lastResponseCode(), d.lastError(), d.createdAt(), d.deliveredAt());
        }
    }

    record RecheckResult(UUID paymentId, PaymentStatus previousStatus, PaymentStatus status) {}
}
