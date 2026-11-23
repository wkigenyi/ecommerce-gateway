package com.mobilemoney.gateway.admin.api;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.payment.PaymentStatusService;
import com.mobilemoney.gateway.reconciliation.ReconciliationReportService;
import com.mobilemoney.gateway.reconciliation.ReconciliationService;

@RestController
class AdminReconciliationController {

    record RecheckResponse(UUID paymentId, String status) {}

    private final ReconciliationService reconciliation;
    private final ReconciliationReportService reports;
    private final PaymentStatusService status;
    private final ObjectProvider<AccountingCheck> accountingCheck;
    private final Clock clock;

    AdminReconciliationController(ReconciliationService reconciliation, ReconciliationReportService reports,
                                  PaymentStatusService status,
                                  ObjectProvider<AccountingCheck> accountingCheck, Clock clock) {
        this.accountingCheck = accountingCheck;
        this.reconciliation = reconciliation;
        this.reports = reports;
        this.status = status;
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

}
