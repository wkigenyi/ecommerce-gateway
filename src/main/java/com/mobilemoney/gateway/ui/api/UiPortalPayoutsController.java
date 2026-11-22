package com.mobilemoney.gateway.ui.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.settlement.PayoutSettings;
import com.mobilemoney.gateway.settlement.SettlementBatches;
import com.mobilemoney.gateway.user.AppUserDetails;

/** A merchant's own payouts: where it is paid (masked), what is available, and the payouts so far. */
@RestController
class UiPortalPayoutsController {

    private static final int MAX_PAGE_SIZE = 200;

    /**
     * {@code status}: PENDING (on its way), PAID or FAILED. {@code reference}: the bank or wallet reference, once
     * paid.
     */
    record Payout(UUID id, long amount, String currency, SettlementBatches.LineStatus status,
                  PayoutSettings.Method method, String reference, LocalDate paidOn, String failureReason) {}

    /** {@code settings} is omitted until the operator has set payout details. */
    record PayoutsView(PayoutSettings.Settings settings, long available, long minimumPayout,
                       PayoutSettings.Schedule schedule, List<Payout> items, int page, int size, long total) {}

    private final PayoutSettings settings;
    private final SettlementBatches batches;

    UiPortalPayoutsController(PayoutSettings settings, SettlementBatches batches) {
        this.settings = settings;
        this.batches = batches;
    }

    @GetMapping("/api/ui/portal/payouts")
    PayoutsView payouts(@AuthenticationPrincipal AppUserDetails user, @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "50") int size) {
        UUID merchant = user.merchantId();
        int p = Math.max(page, 0);
        int s = Math.clamp(size, 1, MAX_PAGE_SIZE);
        var mine = settings.get(merchant);
        var found = batches.forMerchant(merchant, p * s, s);
        return new PayoutsView(mine.map(PayoutSettings.Settings::masked).orElse(null), batches.available(merchant),
                mine.map(PayoutSettings.Settings::minimumPayout).orElse(settings.platformMinimum()),
                mine.map(PayoutSettings.Settings::schedule).orElse(settings.platformSchedule()),
                found.items().stream().map(l -> new Payout(l.id(), l.amount(), l.currency(), l.status(), l.method(),
                        l.reference(), l.paidOn(), l.failureReason())).toList(),
                p, s, found.total());
    }
}
