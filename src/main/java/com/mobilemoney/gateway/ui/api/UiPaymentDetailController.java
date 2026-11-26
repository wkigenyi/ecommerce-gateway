package com.mobilemoney.gateway.ui.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.AccountingBookings;
import com.mobilemoney.gateway.accounting.AccountingEntries;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.api.v1.PaymentDtos.CardView;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.payment.PaymentStatusService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.ui.query.UiQueries;
import com.mobilemoney.gateway.ui.query.UiQueries.EventRow;
import com.mobilemoney.gateway.ui.query.UiQueries.WebhookFilter;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.ui.query.Fmt;

/**
 * One payment for the web UI's detail pages. Admins get everything, including the
 * raw event log and provider internals; merchant users get their own payments only, with the status history
 * but not provider calls, and admin-only fields left null.
 */
@RestController
@RequestMapping("/api/ui")
class UiPaymentDetailController {

    /** Deliveries listed with a payment. */
    static final int MAX_DELIVERIES = 50;

    private final PaymentRepository payments;
    private final MerchantService merchants;
    private final PaymentStatusService paymentStatus;
    private final UiQueries queries;
    private final Fmt fmt;
    private final AccountingEntries entries;
    private final AccountingBookings bookings;

    UiPaymentDetailController(PaymentRepository payments, MerchantService merchants,
                              PaymentStatusService paymentStatus, UiQueries queries, Fmt fmt,
                              AccountingEntries entries, AccountingBookings bookings) {
        this.entries = entries;
        this.bookings = bookings;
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
                .webhooks(new WebhookFilter(admin ? null : p.getMerchantId(), null, p.getId()), 0, MAX_DELIVERIES)
                .items().stream()
                .map(w -> DeliveryItem.of(w.delivery()))
                .toList();
        return new PaymentDetail(p.getId(), m.getId(), m.getCode(), m.getName(), p.getMerchantReference(),
                p.getMethod(), p.getProvider(), p.isSimulated(), p.getEnvironment(),
                admin ? p.getAccountMode() : null,
                p.getStatus(), p.getStatus().isTerminal(), p.getAmount(), p.getCurrency(), p.getFeeAmount(),
                p.getVatAmount(), netAmount(p), fmt.msisdn(p.getMsisdn()), CardView.of(p),
                p.getDescription(), p.getFailureReason(),
                admin ? p.getCallbackUrl() : null, admin ? p.getIdempotencyKey() : null,
                admin ? p.getProviderRef() : null, p.getProviderTransactionId(),
                admin ? p.getProviderStatus() : null, admin ? p.getCheckCount() : null,
                admin ? p.getLastCheckedAt() : null, p.getCreatedAt(), p.getCompletedAt(), events, deliveries,
                admin ? accounting(p) : null);
    }

    /**
     * {@code accountMode}, {@code callbackUrl}, {@code idempotencyKey}, {@code providerRef},
     * {@code providerStatus}, {@code checkCount} and {@code lastCheckedAt} are admin only (null in the portal).
     * {@code terminal}: the status can never change again, so a re-check is pointless.
     * {@code feeAmount} / {@code vatAmount}: our fee and the VAT on it, fixed when the payment succeeded (null
     * before that, and for payments made before fees existed). {@code netAmount}: what an AGGREGATOR merchant is
     * owed for the payment (amount less fee and VAT); null for DIRECT payments, whose money the merchant already has,
     * and while there is no fee.
     * {@code method} is MOBILE_MONEY or CARD. A card payment has no {@code msisdn}; its {@code card} is the brand
     * and last four digits once the processor has reported them, its {@code provider} is the card processor, and
     * it has no fee, net amount or accounting (card money is not booked yet).
     */
    record PaymentDetail(UUID id, UUID merchantId, String merchantCode, String merchantName,
                         String merchantReference, PaymentMethod method, ProviderCode provider, boolean simulated,
                         ApiEnvironment environment, AccountMode accountMode, PaymentStatus status, boolean terminal,
                         long amount, String currency, Long feeAmount, Long vatAmount, Long netAmount, String msisdn,
                         CardView card, String description, String failureReason,
                         String callbackUrl, String idempotencyKey, String providerRef, String providerTransactionId,
                         String providerStatus, Integer checkCount, Instant lastCheckedAt, Instant createdAt,
                         Instant completedAt, List<EventItem> events, List<DeliveryItem> deliveries,
                         AccountingItem accounting) {}

    private static Long netAmount(Payment p) {
        if (p.getAccountMode() != AccountMode.AGGREGATOR || p.getFeeAmount() == null) {
            return null;
        }
        return p.getAmount() - p.getFeeAmount() - (p.getVatAmount() == null ? 0 : p.getVatAmount());
    }

    private AccountingItem accounting(Payment p) {
        return entries.forPayment(p.getId()).map(e -> {
            BookingItem booking = e.bookingId() == null ? null
                    : bookings.byId(e.bookingId()).map(BookingItem::of).orElse(null);
            return new AccountingItem(e.kind(), booking == null ? AWAITING_DAY_END : booking.status().name(),
                    e.amount(), e.fee(), e.vat(), e.valueDate(), booking);
        }).orElse(null);
    }

    static final String AWAITING_DAY_END = "AWAITING_DAY_END";

    /**
     * How the payment is booked in Fineract (admin only). Null when nothing is booked for it: not successful,
     * TEST or simulated, or a DIRECT payment with no fee. Payments are booked per day, not one by one:
     * {@code amount} / {@code fee} / {@code vat} are this payment's share, {@code booking} the day's booking it
     * is part of (null until the day is closed). {@code status}: AWAITING_DAY_END, then the booking's status
     * (PENDING, POSTED, DEAD).
     */
    record AccountingItem(AccountingEntries.Kind kind, String status, long amount, long fee, long vat,
                          LocalDate valueDate, BookingItem booking) {}

    record BookingItem(String key, LocalDate valueDate, int payments, long amount, long fee, long vat,
                       AccountingBookings.Status status, int attempts, Instant nextAttemptAt, String lastError,
                       Long fineractTransactionId, Instant postedAt) {
        static BookingItem of(AccountingBookings.Booking b) {
            return new BookingItem(b.key(), b.valueDate(), b.paymentCount(), b.amount(), b.fee(), b.vat(),
                    b.status(), b.attempts(),
                    b.status() == AccountingBookings.Status.PENDING ? b.nextAttemptAt() : null, b.lastError(),
                    b.fineractTransactionId(), b.postedAt());
        }
    }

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
