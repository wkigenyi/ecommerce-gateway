package com.mobilemoney.gateway.ui.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.MerchantBalances;
import com.mobilemoney.gateway.accounting.MerchantBalances.AccountBalance;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.reconciliation.ReconciliationReportService;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.ui.query.UiQueries;
import com.mobilemoney.gateway.ui.query.UiQueries.StatusTotal;
import com.mobilemoney.gateway.ui.query.Fmt;
import com.mobilemoney.gateway.webhook.WebhookDelivery;

/**
 * The numbers behind the two overview pages: admins see today so far (reporting time zone) across
 * all merchants; merchant users see their own last 7 days. The latest transactions come from the payments
 * endpoints. {@code environment} limits the payment totals to TEST or LIVE; without it they are combined.
 */
@RestController
@RequestMapping("/api/ui")
class UiOverviewController {

    /** The portal overview's window. */
    static final Duration PORTAL_WINDOW = Duration.ofDays(7);

    private final UiQueries queries;
    private final ReconciliationReportService reports;
    private final MerchantBalances balances;
    private final MerchantService merchants;
    private final Fmt fmt;
    private final Clock clock;

    UiOverviewController(UiQueries queries, ReconciliationReportService reports, MerchantBalances balances,
                         MerchantService merchants, Fmt fmt, Clock clock) {
        this.queries = queries;
        this.reports = reports;
        this.balances = balances;
        this.merchants = merchants;
        this.fmt = fmt;
        this.clock = clock;
    }

    @GetMapping("/admin/overview")
    AdminOverview admin(@RequestParam(required = false) ApiEnvironment environment) {
        Instant since = LocalDate.now(clock.withZone(fmt.zone())).atStartOfDay(fmt.zone()).toInstant();
        return new AdminOverview(fmt.zone().getId(), since, totals(queries.statusTotals(null, environment, since)),
                queries.merchantCount(),
                queries.webhookCount(null, WebhookDelivery.Status.PENDING),
                queries.webhookCount(null, WebhookDelivery.Status.DEAD),
                reports.forDay(LocalDate.now(clock.withZone(ZoneOffset.UTC))).issueCount());
    }

    @GetMapping("/portal/overview")
    PortalOverview portal(@AuthenticationPrincipal AppUserDetails user,
                          @RequestParam(required = false) ApiEnvironment environment) {
        Merchant m = merchants.get(user.merchantId());
        Instant since = clock.instant().minus(PORTAL_WINDOW);
        return new PortalOverview(m.getName(), m.getAccountMode(), since,
                totals(queries.statusTotals(m.getId(), environment, since)),
                balances.forMerchant(m.getId()).stream().map(AccountBalance::withoutInternals).toList(),
                queries.webhookCount(m.getId(), WebhookDelivery.Status.DEAD));
    }

    /** Every status, in enum order, zero when there were none. */
    private static List<StatusTotal> totals(List<StatusTotal> found) {
        Map<PaymentStatus, StatusTotal> byStatus = found.stream()
                .collect(Collectors.toMap(StatusTotal::status, Function.identity()));
        return Arrays.stream(PaymentStatus.values())
                .map(s -> byStatus.getOrDefault(s, new StatusTotal(s, 0, 0)))
                .toList();
    }

    /** {@code reconciliationIssues}: today's (UTC) issues needing attention. */
    record AdminOverview(String zone, Instant since, List<StatusTotal> totals, long merchantCount,
                         long pendingWebhooks, long deadWebhooks, int reconciliationIssues) {}

    record PortalOverview(String merchantName, AccountMode accountMode, Instant since, List<StatusTotal> totals,
                          List<MerchantBalances.AccountBalance> accounts, long deadWebhooks) {}
}
