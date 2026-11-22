package com.mobilemoney.gateway.reconciliation;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Scheduled entry points; ShedLock makes each run on one instance at a time. */
@Component
@ConditionalOnProperty(name = "gateway.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class ReconciliationJobs {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJobs.class);

    private final ReconciliationService reconciliation;
    private final ReconciliationReportService reports;
    private final Clock clock;

    ReconciliationJobs(ReconciliationService reconciliation, ReconciliationReportService reports, Clock clock) {
        this.reconciliation = reconciliation;
        this.reports = reports;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${gateway.reconciliation.interval:60s}", initialDelayString = "30s")
    @SchedulerLock(name = "reconcile-payments", lockAtMostFor = "10m")
    void reconcile() {
        reconciliation.runOnce();
    }

    /** Yesterday's report (UTC), logged as a warning when it has issues. */
    @Scheduled(cron = "0 15 0 * * *", zone = "UTC")
    @SchedulerLock(name = "daily-reconciliation-report", lockAtMostFor = "30m")
    void dailyReport() {
        var report = reports.forDay(LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(1));
        if (report.issueCount() > 0) {
            log.warn("Reconciliation report {}: {} issue(s) - overdue {}, late results {}, missing accounting entries {}, "
                            + "successful without provider id {}", report.date(), report.issueCount(),
                    report.overduePending().size(), report.lateResults().size(),
                    report.missingAccountingEntries().size(), report.successfulWithoutProviderTransactionId().size());
        } else {
            log.info("Reconciliation report {}: no issues ({} payments)", report.date(), report.totalPayments());
        }
    }
}
