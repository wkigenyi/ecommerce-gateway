package com.mobilemoney.gateway.ui.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.web.PageResponse;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.api.v1.PaymentDtos.CardView;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.card.CardDetails;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.ui.query.UiQueries;
import com.mobilemoney.gateway.ui.query.UiQueries.PaymentFilter;
import com.mobilemoney.gateway.ui.query.UiQueries.PaymentRow;
import com.mobilemoney.gateway.ui.query.Fmt;
import com.mobilemoney.gateway.ui.query.PageView;

/**
 * Transactions lists for the web UI. Admin and portal paths are
 * guarded by the acting user's role (X-UI-User); the portal list is always the user's own merchant.
 */
@RestController
@RequestMapping("/api/ui")
class UiPaymentsController {

    static final int DEFAULT_SIZE = 25;
    static final int MAX_SIZE = 100;

    private final UiQueries queries;
    private final Fmt fmt;

    UiPaymentsController(UiQueries queries, Fmt fmt) {
        this.queries = queries;
        this.fmt = fmt;
    }

    @GetMapping("/admin/payments")
    PageResponse<PaymentItem> adminPayments(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) UUID merchantId,
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(required = false) ProviderCode provider,
            @RequestParam(required = false) ApiEnvironment environment,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + DEFAULT_SIZE) int size) {
        return list(new PaymentFilter(merchantId, status, provider, environment, q, from, to), page, size);
    }

    @GetMapping("/portal/payments")
    PageResponse<PaymentItem> portalPayments(
            @AuthenticationPrincipal AppUserDetails user,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(required = false) ProviderCode provider,
            @RequestParam(required = false) ApiEnvironment environment,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + DEFAULT_SIZE) int size) {
        // Never from the request: merchant users only ever see their own merchant.
        return list(new PaymentFilter(user.merchantId(), status, provider, environment, q, from, to), page, size);
    }

    /** Merchant filter options for the admin transactions list. */
    @GetMapping("/admin/merchants/options")
    List<MerchantOptionItem> merchantOptions() {
        return queries.merchantOptions().stream()
                .map(m -> new MerchantOptionItem(m.id(), m.code(), m.name()))
                .toList();
    }

    private PageResponse<PaymentItem> list(PaymentFilter filter, int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.clamp(size, 1, MAX_SIZE);
        PageView<PaymentRow> result = queries.payments(filter, fmt.zone(), safePage, safeSize);
        List<PaymentItem> items = result.items().stream().map(this::item).toList();
        int totalPages = (int) ((result.total() + safeSize - 1) / safeSize);
        return new PageResponse<>(items, safePage, safeSize, result.total(), totalPages);
    }

    private PaymentItem item(PaymentRow p) {
        CardDetails card = CardDetails.ofNullable(p.cardBrand(), p.cardLast4());
        return new PaymentItem(p.id(), p.merchantId(), p.merchantCode(), p.merchantReference(), p.method(),
                p.provider(), p.simulated(), p.environment(), p.status(), p.amount(), p.currency(),
                fmt.msisdn(p.msisdn()), card == null ? null : new CardView(card.brand(), card.last4()),
                p.createdAt(), p.completedAt());
    }

    /**
     * A payment list row. {@code method} is MOBILE_MONEY or CARD. {@code msisdn} is always masked (search with
     * the full number) and null for a card payment; {@code card} is the brand and last four digits of a card
     * payment once the processor has reported them, else null. For a card payment {@code provider} is the card
     * processor.
     */
    record PaymentItem(UUID id, UUID merchantId, String merchantCode, String merchantReference,
                       PaymentMethod method, ProviderCode provider, boolean simulated, ApiEnvironment environment,
                       PaymentStatus status, long amount, String currency, String msisdn, CardView card,
                       Instant createdAt, Instant completedAt) {}

    record MerchantOptionItem(UUID id, String code, String name) {}
}
