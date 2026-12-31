package com.mobilemoney.gateway.accounting;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.accounting.AccountingBookings.Booking;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.FineractAccounts;
import com.mobilemoney.gateway.accounting.fineract.FineractCatalog;
import com.mobilemoney.gateway.accounting.fineract.FineractException;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal;
import com.mobilemoney.gateway.accounting.fineract.FineractPoster;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.provider.ProviderHttp;

/**
 * Books in Fineract. Each run first closes the days that are over (in the tenant zone, a few minutes after
 * midnight so payments finishing at 23:59 are in), turning their entries into bookings, then sends the bookings due.
 *
 * <p>A booking waits (without counting as a failure) until the Fineract set-up is ready and the merchant's account
 * is open. Network and server errors are retried with backoff for as long as it takes; a booking Fineract refuses
 * is retried a few times and then marked DEAD for an admin. Bookings for one account are sent in order: one is
 * not sent while an older one for the same account is pending, and a failure stops that account for the run.
 *
 * <p>It also keeps each account's balance copy fresh (see {@link MerchantBalances}): read after every booking it
 * posts, and for accounts not read for {@link #BALANCE_MAX_AGE}. Reading here, in the same job as posting, means a
 * booking is never half in the copy and half pending.
 *
 * <p>Metrics: {@code gateway.accounting.bookings} (gauge by status PENDING / DEAD),
 * {@code gateway.accounting.entries.unbooked} (gauge: payments whose day is not closed yet) and
 * {@code gateway.accounting.bookings.posted} (counter).
 */
@Component
@ConditionalOnProperty(name = "gateway.fineract.enabled", havingValue = "true")
public class AccountingPostingJob {

    private static final Logger log = LoggerFactory.getLogger(AccountingPostingJob.class);
    private static final int BATCH = 50;
    private static final int MAX_REFUSED_ATTEMPTS = 3;
    /** A day is closed this long after it ended, so a payment committed just after midnight is still in it. */
    static final Duration CLOSE_GRACE = Duration.ofMinutes(10);
    static final Duration BALANCE_MAX_AGE = Duration.ofMinutes(10);
    private static final Duration STALE_CHECK_EVERY = Duration.ofMinutes(1);
    private static final int STALE_PER_RUN = 20;
    private static final Duration WAIT_FOR_ACCOUNT = Duration.ofSeconds(30);
    private static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2),
            Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofHours(1));

    private final AccountingBookings bookings;
    private final CardReleases cardReleases;
    private final JournalPostings journals;
    private final FineractJournal journal;
    private final MerchantAccounts accounts;
    private final FineractSetup setup;
    private final FineractPoster poster;
    private final FineractAccounts fineractAccounts;
    private final GatewayProperties props;
    private final Clock clock;
    private final Counter posted;
    private Instant nextStaleCheck = Instant.MIN;

    public AccountingPostingJob(AccountingBookings bookings, CardReleases cardReleases, JournalPostings journals,
                                FineractJournal journal, AccountingEntries entries, MerchantAccounts accounts,
                                FineractSetup setup, FineractPoster poster, FineractAccounts fineractAccounts,
                                GatewayProperties props, Clock clock, MeterRegistry meters) {
        this.bookings = bookings;
        this.cardReleases = cardReleases;
        this.journals = journals;
        this.journal = journal;
        this.accounts = accounts;
        this.setup = setup;
        this.poster = poster;
        this.fineractAccounts = fineractAccounts;
        this.props = props;
        this.clock = clock;
        this.posted = Counter.builder("gateway.accounting.bookings.posted")
                .description("Bookings posted in Fineract").register(meters);
        for (AccountingBookings.Status s : List.of(AccountingBookings.Status.PENDING, AccountingBookings.Status.DEAD)) {
            Gauge.builder("gateway.accounting.bookings", bookings, b -> b.countByStatus(s))
                    .tag("status", s.name())
                    .description("Accounting bookings by status")
                    .register(meters);
        }
        Gauge.builder("gateway.accounting.entries.unbooked", entries, AccountingEntries::countUnbooked)
                .description("Payments waiting for their day to be closed")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${gateway.fineract.posting-poll-interval:5s}", initialDelayString = "25s")
    @SchedulerLock(name = "accounting-postings", lockAtMostFor = "10m")
    public void scheduled() {
        runOnce();
    }

    /**
     * Closes the days that are over, queues the day's card releases and covers, then sends what is due now; returns
     * how many bookings were posted.
     */
    public int runOnce() {
        ZoneId zone = AccountingEntries.tenantZone(props);
        LocalDate closeBefore = clock.instant().minus(CLOSE_GRACE).atZone(zone).toLocalDate();
        bookings.closeDays(closeBefore);
        // Once yesterday is closed: a release counts the closed days' card money, so not before.
        cardReleases.queueDue(closeBefore);
        Optional<FineractCatalog> catalog = setup.catalog();
        if (catalog.isEmpty()) {
            return 0;
        }
        Set<String> stopped = new HashSet<>();
        int booked = 0;
        for (Booking b : bookings.due(BATCH)) {
            String account = b.merchantId() + "/" + b.product();
            if (stopped.contains(account)) {
                continue;
            }
            if (send(b, catalog.get(), zone)) {
                booked++;
            } else {
                stopped.add(account);
            }
        }
        for (JournalPostings.Posting j : journals.due(BATCH)) {
            if (sendJournal(j, catalog.get())) {
                booked++;
            }
        }
        if (!clock.instant().isBefore(nextStaleCheck)) {
            nextStaleCheck = clock.instant().plus(STALE_CHECK_EVERY);
            refreshStaleBalances();
        }
        return booked;
    }

    /**
     * Sends a GL journal entry. A retry first looks for the entry in Fineract: it does not keep reference numbers
     * unique, and its idempotency cache may have expired since the attempt whose answer was lost.
     */
    private boolean sendJournal(JournalPostings.Posting j, FineractCatalog catalog) {
        try {
            Optional<String> existing = j.attempts() > 0 ? journal.find(j.reference(), j.valueDate())
                    : Optional.empty();
            String tx = existing.isPresent() ? existing.get()
                    : journal.post(j.reference(), j.valueDate(), j.currency(), j.comments(), j.lines(), catalog);
            journals.markPosted(j.id(), tx);
            posted.increment();
            log.info("Posted journal entry {} in Fineract ({} {}, transaction {})", j.reference(), j.amount(),
                    j.currency(), tx);
            return true;
        } catch (FineractException e) {
            journalFailed(j, e.getMessage(), e.retryable(), e.held());
        } catch (RuntimeException e) {
            journalFailed(j, ProviderHttp.rootMessage(e), false, false);
        }
        return false;
    }

    /** {@code held}: a person approves it in Fineract, then retries; the retry finds the entry there. */
    private void journalFailed(JournalPostings.Posting j, String error, boolean retryable, boolean held) {
        int attempt = j.attempts() + 1;
        Instant next = retryable || (!held && attempt < MAX_REFUSED_ATTEMPTS)
                ? clock.instant().plus(BACKOFF.get(Math.min(attempt, BACKOFF.size()) - 1)) : null;
        journals.markAttemptFailed(j.id(), error, next);
        if (next == null) {
            log.error("Journal entry {} DEAD after {} attempts: {}", j.reference(), attempt, error);
        } else {
            log.warn("Journal entry {} not posted (attempt {}), retrying at {}: {}", j.reference(), attempt, next,
                    error);
        }
    }

    /** Reads the balance of accounts not read for {@link #BALANCE_MAX_AGE}, a few at a time. */
    public void refreshStaleBalances() {
        for (MerchantAccounts.Row a : accounts.staleBalances(clock.instant().minus(BALANCE_MAX_AGE), STALE_PER_RUN)) {
            readBalance(a);
        }
    }

    /** Best effort: a failed read leaves the old copy, and the account is read again later. */
    private void readBalance(MerchantAccounts.Row a) {
        Instant readAt = clock.instant();
        try {
            accounts.recordBalance(a.id(), fineractAccounts.balance(a.fineractAccountId()), readAt);
        } catch (RuntimeException e) {
            log.warn("Could not read the Fineract balance of {} account {} for merchant {}: {}", a.product(),
                    a.fineractAccountNo(), a.merchantId(), ProviderHttp.rootMessage(e));
        }
    }

    private boolean send(Booking b, FineractCatalog catalog, ZoneId zone) {
        MerchantAccounts.Row account = accounts.forMerchant(b.merchantId()).stream()
                .filter(a -> a.product() == b.product())
                .findFirst().orElse(null);
        if (account == null || account.status() != MerchantAccounts.Status.OPEN) {
            String why = account == null ? "no " + b.product() + " account is queued for the merchant"
                    : account.status() == MerchantAccounts.Status.FAILED
                    ? "the merchant's " + b.product() + " account failed to open; retry it on the merchant"
                    : "waiting for the merchant's " + b.product() + " account to open";
            bookings.defer(b.id(), "Not sent: " + why, clock.instant().plus(WAIT_FOR_ACCOUNT));
            return false;
        }
        try {
            // Fineract refuses transactions dated before the account was activated (accounts opened after the
            // payments, e.g. by the backfill, book them on their first day).
            LocalDate opened = account.openedAt().atZone(zone).toLocalDate();
            LocalDate date = b.valueDate().isBefore(opened) ? opened : b.valueDate();
            boolean deposit = !b.kind().feeOnly();
            String receipt = b.receipt() != null ? b.receipt()
                    : b.paymentCount() + " payment" + (b.paymentCount() == 1 ? "" : "s");
            FeeCharge feeCharge = switch (b.kind()) {
                case AGGREGATOR_PAYMENT -> FeeCharge.COLLECTION_FEE;
                case CARD_PAYMENT -> FeeCharge.CARD_FEE;
                case CHARGEBACK_FEE -> FeeCharge.CHARGEBACK_FEE;
                case PAYOUT_FEE -> FeeCharge.PAYOUT_FEE;
                default -> FeeCharge.PLATFORM_FEE;
            };
            // A withdrawal is always alone in its batch (its fee 0): Fineract does not roll one back (Q9).
            var booking = new FineractPoster.Booking(b.key(), account.fineractAccountId(), deposit ? b.amount() : 0,
                    deposit ? channel(b) : null, receipt, feeCharge, b.fee(), b.vat(), date, b.kind().withdrawal());
            FineractPoster.Posted tx = poster.post(booking, catalog);
            bookings.markPosted(b.id(), tx);
            posted.increment();
            readBalance(account);
            log.info("Posted {} in Fineract ({} payments, amount {}, fee {}, VAT {}, transaction {})", b.key(),
                    b.paymentCount(), b.amount(), b.fee(), b.vat(), tx.transactionId());
            return true;
        } catch (FineractException e) {
            failed(b, e.getMessage(), e.retryable(), e.held());
        } catch (RuntimeException e) {
            failed(b, ProviderHttp.rootMessage(e), false, false);
        }
        return false;
    }

    private static PaymentChannel channel(Booking b) {
        if (b.channel() != null) {
            return b.channel();
        }
        if (b.provider() == null) {
            throw new IllegalStateException("Booking " + b.key() + " has no provider");
        }
        return switch (b.provider()) {
            case MTN -> PaymentChannel.MTN_COLLECTION;
            case AIRTEL -> PaymentChannel.AIRTEL_COLLECTION;
            // MOCK: simulated card payments, booked on a test installation (simulated MTN and Airtel keep their name).
            case FLUTTERWAVE, MOCK -> PaymentChannel.FLUTTERWAVE_CARD;
        };
    }

    private void failed(Booking b, String error, boolean retryable, boolean held) {
        int attempt = b.attempts() + 1;
        Instant next = null;
        if (retryable || (!held && attempt < MAX_REFUSED_ATTEMPTS)) {
            next = clock.instant().plus(BACKOFF.get(Math.min(attempt, BACKOFF.size()) - 1));
        }
        bookings.markAttemptFailed(b.id(), error, next);
        if (next == null) {
            log.error("Accounting booking {} DEAD after {} attempts: {}", b.key(), attempt, error);
        } else {
            log.warn("Accounting booking {} not posted (attempt {}), retrying at {}: {}", b.key(), attempt, next,
                    error);
        }
    }
}
