package com.mobilemoney.gateway.admin.api;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.AccountingCheck;
import com.mobilemoney.gateway.accounting.AccountingCheckResults;
import com.mobilemoney.gateway.accounting.MerchantBalances;
import com.mobilemoney.gateway.accounting.MerchantStatements;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.payment.PaymentStatusService;
import com.mobilemoney.gateway.reconciliation.ReconciliationReportService;
import com.mobilemoney.gateway.reconciliation.ReconciliationService;

@RestController
class AdminReconciliationController {

    /** The retired ledger's response, kept until the UI reads {@code /balances} and {@code /statement}. */
    @SuppressWarnings("removal")
    record LedgerResponse(UUID merchantId, List<MerchantBalances.AccountBalance> balances,
                          List<MerchantStatements.LedgerEntry> entries) {}

    record RecheckResponse(UUID paymentId, String status) {}

    private final ReconciliationService reconciliation;
    private final ReconciliationReportService reports;
    private final PaymentStatusService status;
    private final MerchantBalances balances;
    private final MerchantStatements statements;
    private final MerchantService merchants;
    private final ObjectProvider<AccountingCheck> accountingCheck;
    private final Clock clock;

    AdminReconciliationController(ReconciliationService reconciliation, ReconciliationReportService reports,
                                  PaymentStatusService status, MerchantBalances balances,
                                  MerchantStatements statements, MerchantService merchants,
                                  ObjectProvider<AccountingCheck> accountingCheck, Clock clock) {
        this.accountingCheck = accountingCheck;
        this.reconciliation = reconciliation;
        this.reports = reports;
        this.status = status;
        this.balances = balances;
        this.statements = statements;
        this.merchants = merchants;
        this.clock = clock;
    }

    /** Report for a UTC day (default: today so far). */
    @GetMapping({"/api/admin/reconciliation/report", "/api/ui/admin/reconciliation/report"})
    ReconciliationReportService.Report report(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reports.forDay(date != null ? date : LocalDate.now(clock.withZone(ZoneOffset.UTC)));
    }

    /**
     * Runs the gateway ↔ Fineract check now for {@code date} (default: yesterday, Africa/Kampala), replacing that
     * day's stored result. 409 when Fineract is not enabled. Can take a while: it reads every open account.
     */
    @PostMapping({"/api/admin/reconciliation/accounting-check", "/api/ui/admin/reconciliation/accounting-check"})
    AccountingCheckResults.CheckRun accountingCheck(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        AccountingCheck check = accountingCheck.getIfAvailable();
        if (check == null) {
            throw new ApiException(ErrorCode.CONFLICT, "Fineract is not enabled on this gateway");
        }
        return check.run(date != null ? date : check.yesterday());
    }

    /** Runs a reconciliation pass now instead of waiting for the schedule. */
    @PostMapping({"/api/admin/reconciliation/run", "/api/ui/admin/reconciliation/run"})
    ReconciliationService.RunResult run() {
        return reconciliation.runOnce();
    }

    /** Re-queries one payment's status from its provider. */
    @PostMapping("/api/admin/payments/{id}/recheck")
    RecheckResponse recheck(@PathVariable UUID id) {
        return new RecheckResponse(id, status.refresh(id).getStatus().name());
    }

    /**
     * Deprecated: the ledger is retired (phase D). Settlement balance and payments, in the old shape; use
     * {@code /api/ui/admin/merchants/{id}/balances} and {@code .../statement}. Removed once the UI has applied brief 0004.
     */
    @Deprecated(forRemoval = true)
    @SuppressWarnings("removal")
    @GetMapping({"/api/admin/merchants/{id}/ledger", "/api/ui/admin/merchants/{id}/ledger"})
    LedgerResponse ledger(@PathVariable UUID id, @RequestParam(defaultValue = "0") int page,
                          @RequestParam(defaultValue = "50") int size) {
        merchants.get(id); // 404 for unknown merchants
        int s = Math.clamp(size, 1, 200);
        return new LedgerResponse(id, balances.settlement(id), statements.ledgerEntries(id, Math.max(page, 0) * s, s));
    }
}
