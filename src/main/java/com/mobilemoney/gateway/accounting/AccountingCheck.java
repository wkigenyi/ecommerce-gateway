package com.mobilemoney.gateway.accounting;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.accounting.AccountingCheckResults.CheckRun;
import com.mobilemoney.gateway.accounting.AccountingCheckResults.IssueKind;
import com.mobilemoney.gateway.accounting.fineract.FineractAccounts;
import com.mobilemoney.gateway.accounting.fineract.FineractException;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.provider.ProviderHttp;

/**
 * Checks that Fineract has what the gateway posted, once a day after the days are booked (01:00 Africa/Kampala) or
 * on demand. Results are stored per day for the reconciliation report.
 *
 * <ul>
 *   <li>Every POSTED booking not verified yet: its totals are the sum of its payments, and Fineract has its
 *       transaction (the deposit by its key, or the fee payment by id), with the same amount and not reversed. A
 *       booking that passes is marked verified; one with an issue is checked again on the next run.</li>
 *   <li>Every OPEN account: its Fineract balance is the net of the bookings posted to it. A difference is usually
 *       something booked in Fineract by hand.</li>
 * </ul>
 * A booking posted while the check reads the account could look like a difference, so the expected figure is taken
 * before and after the read, and only a difference from both is reported. If Fineract stops answering, the run
 * ends early with an {@code error}.
 */
@Component
@ConditionalOnProperty(name = "gateway.fineract.enabled", havingValue = "true")
public class AccountingCheck {

    private static final Logger log = LoggerFactory.getLogger(AccountingCheck.class);
    private static final int MAX_BOOKINGS = 5000;

    private final AccountingCheckResults results;
    private final MerchantAccounts accounts;
    private final FineractAccounts fineract;
    private final JournalPostings journals;
    private final FineractJournal journal;
    private final GatewayProperties props;
    private final Clock clock;

    public AccountingCheck(AccountingCheckResults results, MerchantAccounts accounts, FineractAccounts fineract,
                           JournalPostings journals, FineractJournal journal, GatewayProperties props, Clock clock) {
        this.results = results;
        this.accounts = accounts;
        this.fineract = fineract;
        this.journals = journals;
        this.journal = journal;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(cron = "0 0 1 * * *", zone = "Africa/Kampala")
    @SchedulerLock(name = "accounting-check", lockAtMostFor = "1h")
    public void scheduled() {
        CheckRun run = run(yesterday());
        if (run.error() != null || !run.issues().isEmpty()) {
            log.warn("Accounting check {}: {} issue(s){}", run.date(), run.issues().size(),
                    run.error() == null ? "" : ", stopped early: " + run.error());
        } else {
            log.info("Accounting check {}: no issues ({} bookings, {} accounts)", run.date(), run.bookingsChecked(),
                    run.accountsChecked());
        }
    }

    /** The day a scheduled run is for: yesterday in the tenant zone. */
    public LocalDate yesterday() {
        return LocalDate.now(clock.withZone(AccountingEntries.tenantZone(props))).minusDays(1);
    }

    public CheckRun run(LocalDate date) {
        long runId = results.startRun(date);
        int bookings = 0;
        int accountsChecked = 0;
        String error = null;
        Map<String, MerchantAccounts.Row> open = new HashMap<>();
        try {
            for (AccountingBookings.Booking b : results.unverified(MAX_BOOKINGS)) {
                bookings++;
                if (checkBooking(runId, b, account(open, b))) {
                    results.markVerified(b.id());
                }
            }
            for (JournalPostings.Posting j : journals.unverified(MAX_BOOKINGS)) {
                bookings++;
                if (checkJournal(runId, j)) {
                    journals.markVerified(j.id());
                }
            }
            for (MerchantAccounts.Row a : accounts.open()) {
                accountsChecked++;
                checkBalance(runId, a);
            }
        } catch (FineractException e) {
            error = "Fineract did not answer: " + e.getMessage();
        } catch (RuntimeException e) {
            error = ProviderHttp.rootMessage(e);
            log.error("Accounting check {} failed", date, e);
        }
        results.finishRun(runId, bookings, accountsChecked, error);
        return results.forDate(date).orElseThrow();
    }

    /** Returns whether the booking passed. */
    private boolean checkBooking(long runId, AccountingBookings.Booking b, MerchantAccounts.Row account) {
        boolean ok = true;
        // Invoice payments, payouts, card releases and covers have no payments behind them.
        Optional<String> totals = b.kind().ofEntries() ? results.totalsDifference(b.id()) : Optional.empty();
        if (totals.isPresent()) {
            results.addIssue(runId, IssueKind.TOTALS_MISMATCH, b.merchantId(), b.product(), b.key(), null, null,
                    totals.get());
            ok = false;
        }
        if (account == null) {
            results.addIssue(runId, IssueKind.NO_ACCOUNT, b.merchantId(), b.product(), b.key(), null, null,
                    "Booking is POSTED but the merchant has no open " + b.product() + " account here");
            return false;
        }
        boolean deposit = !b.kind().feeOnly();
        // A fee-only booking has no deposit: its transaction id is the last fee payment (VAT when there is VAT).
        long expected = b.kind().withdrawal() ? -b.amount()
                : deposit ? b.amount() : -(b.vat() > 0 ? b.vat() : b.fee());
        Optional<FineractAccounts.Transaction> tx = deposit
                ? fineract.byExternalId(account.fineractAccountId(), b.key())
                : b.fineractTransactionId() == null ? Optional.empty()
                : fineract.byId(account.fineractAccountId(), b.fineractTransactionId());
        if (tx.isEmpty()) {
            results.addIssue(runId, IssueKind.MISSING_IN_FINERACT, b.merchantId(), b.product(), b.key(), expected,
                    null, "Fineract account " + account.fineractAccountNo() + " has no "
                            + (deposit ? "deposit with this key" : "transaction " + b.fineractTransactionId()));
            return false;
        }
        if (tx.get().reversed()) {
            results.addIssue(runId, IssueKind.REVERSED_IN_FINERACT, b.merchantId(), b.product(), b.key(), expected,
                    tx.get().amount(), "Fineract transaction " + tx.get().id() + " was reversed");
            ok = false;
        } else if (tx.get().amount() != expected) {
            results.addIssue(runId, IssueKind.AMOUNT_MISMATCH, b.merchantId(), b.product(), b.key(), expected,
                    tx.get().amount(), "Fineract transaction " + tx.get().id() + " is " + tx.get().amount()
                            + ", the booking " + expected);
            ok = false;
        }
        return ok;
    }

    /**
     * A journal entry (no merchant account): Fineract has it under the transaction id it gave, not reversed, with
     * the same amount on each GL account and side. Returns whether it passed.
     */
    private boolean checkJournal(long runId, JournalPostings.Posting j) {
        List<FineractJournal.EntryLine> lines;
        try {
            lines = j.fineractTransactionId() == null ? List.of() : journal.lines(j.fineractTransactionId());
        } catch (FineractException e) {
            if (e.status() != 404) {
                throw e;
            }
            lines = List.of(); // reported as missing below; the rest of the check goes on
        }
        if (lines.isEmpty()) {
            results.addIssue(runId, IssueKind.MISSING_IN_FINERACT, null, null, j.reference(), j.amount(), null,
                    "Fineract has no journal entry " + j.fineractTransactionId() + " for " + j.reference());
            return false;
        }
        if (lines.stream().anyMatch(FineractJournal.EntryLine::reversed)) {
            results.addIssue(runId, IssueKind.REVERSED_IN_FINERACT, null, null, j.reference(), j.amount(), null,
                    "Fineract journal entry " + j.fineractTransactionId() + " was reversed");
            return false;
        }
        Map<String, Long> expected = new TreeMap<>();
        for (FineractJournal.Line l : j.lines()) {
            expected.merge(l.side() + " " + l.account().code, l.amount(), Long::sum);
        }
        Map<String, Long> actual = new TreeMap<>();
        for (FineractJournal.EntryLine l : lines) {
            actual.merge(l.side() + " " + l.glCode(), l.amount(), Long::sum);
        }
        if (!expected.equals(actual)) {
            long actualDebits = lines.stream().filter(l -> l.side() == FineractJournal.Side.DEBIT)
                    .mapToLong(FineractJournal.EntryLine::amount).sum();
            results.addIssue(runId, IssueKind.AMOUNT_MISMATCH, null, null, j.reference(), j.amount(), actualDebits,
                    "Fineract journal entry " + j.fineractTransactionId() + " is " + actual + ", the gateway sent "
                            + expected);
            return false;
        }
        return true;
    }

    private void checkBalance(long runId, MerchantAccounts.Row a) {
        long before = results.postedNet(a.merchantId(), a.product());
        long actual;
        try {
            actual = fineract.balance(a.fineractAccountId());
        } catch (FineractException e) {
            if (e.status() != 404) {
                throw e;
            }
            results.addIssue(runId, IssueKind.MISSING_IN_FINERACT, a.merchantId(), a.product(), null, before, null,
                    "Fineract has no savings account " + a.fineractAccountNo() + " (id " + a.fineractAccountId() + ")");
            return;
        }
        long after = results.postedNet(a.merchantId(), a.product());
        if (actual != before && actual != after) {
            results.addIssue(runId, IssueKind.BALANCE_MISMATCH, a.merchantId(), a.product(), null, after, actual,
                    "Fineract account " + a.fineractAccountNo() + " has " + actual + "; the gateway posted " + after
                            + " (difference " + (actual - after) + ")");
        }
    }

    private MerchantAccounts.Row account(Map<String, MerchantAccounts.Row> cache, AccountingBookings.Booking b) {
        return cache.computeIfAbsent(b.merchantId() + "/" + b.product(), k -> accounts.forMerchant(b.merchantId())
                .stream()
                .filter(a -> a.product() == b.product() && a.status() == MerchantAccounts.Status.OPEN)
                .findFirst().orElse(null));
    }
}
