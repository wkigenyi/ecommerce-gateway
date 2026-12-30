package com.mobilemoney.gateway.billing;

import java.time.YearMonth;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Scheduled billing: invoices on the 1st, and the payment block kept up to date. */
@Component
@ConditionalOnProperty(name = "gateway.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class BillingJobs {

    private static final Logger log = LoggerFactory.getLogger(BillingJobs.class);

    private final Invoices invoices;
    private final InvoiceIssuing issuing;
    private final MerchantBilling billing;

    BillingJobs(Invoices invoices, InvoiceIssuing issuing, MerchantBilling billing) {
        this.invoices = invoices;
        this.issuing = issuing;
        this.billing = billing;
    }

    /** 02:00 on the 1st, Kampala: the month before is booked by then (days close a few minutes after midnight). */
    @Scheduled(cron = "0 0 2 1 * *", zone = "Africa/Kampala")
    @SchedulerLock(name = "issue-invoices", lockAtMostFor = "1h")
    void issueInvoices() {
        YearMonth month = YearMonth.from(invoices.today()).minusMonths(1);
        log.info("Issued {} invoice(s) for {}", issuing.issueFor(month), month);
    }

    /**
     * Fees build up with every payment, and invoices pass their grace days at midnight, so the block is re-checked
     * regularly; recording an invoice payment re-checks that merchant at once.
     */
    @Scheduled(fixedDelayString = "${gateway.billing.block-check-interval:5m}", initialDelayString = "40s")
    @SchedulerLock(name = "billing-blocks", lockAtMostFor = "10m")
    void evaluateBlocks() {
        billing.evaluateAll();
    }
}
