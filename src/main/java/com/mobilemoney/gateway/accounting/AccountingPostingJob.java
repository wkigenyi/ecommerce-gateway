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
import com.mobilemoney.gateway.accounting.fineract.FineractCatalog;
import com.mobilemoney.gateway.accounting.fineract.FineractException;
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
    private static final Duration WAIT_FOR_ACCOUNT = Duration.ofSeconds(30);
    private static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2),
            Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofHours(1));

    private final AccountingBookings bookings;
    private final MerchantAccounts accounts;
    private final FineractSetup setup;
    private final FineractPoster poster;
    private final GatewayProperties props;
    private final Clock clock;
    private final Counter posted;

    public AccountingPostingJob(AccountingBookings bookings, AccountingEntries entries, MerchantAccounts accounts,
                                FineractSetup setup, FineractPoster poster, GatewayProperties props, Clock clock,
                                MeterRegistry meters) {
        this.bookings = bookings;
        this.accounts = accounts;
        this.setup = setup;
        this.poster = poster;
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

    /** Closes the days that are over, then sends what is due now; returns how many bookings were posted. */
    public int runOnce() {
        ZoneId zone = AccountingEntries.tenantZone(props);
        bookings.closeDays(clock.instant().minus(CLOSE_GRACE).atZone(zone).toLocalDate());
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
        return booked;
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
            boolean deposit = b.kind() == AccountingEntries.Kind.AGGREGATOR_PAYMENT;
            var booking = new FineractPoster.Booking(b.key(), account.fineractAccountId(), deposit ? b.amount() : 0,
                    deposit ? channel(b) : null, b.paymentCount() + " payment" + (b.paymentCount() == 1 ? "" : "s"),
                    deposit ? FeeCharge.COLLECTION_FEE : FeeCharge.PLATFORM_FEE, b.fee(), b.vat(), date);
            Long tx = poster.post(booking, catalog);
            bookings.markPosted(b.id(), tx);
            posted.increment();
            log.info("Posted {} in Fineract ({} payments, amount {}, fee {}, VAT {}, transaction {})", b.key(),
                    b.paymentCount(), b.amount(), b.fee(), b.vat(), tx);
            return true;
        } catch (FineractException e) {
            failed(b, e.getMessage(), e.retryable());
        } catch (RuntimeException e) {
            failed(b, ProviderHttp.rootMessage(e), false);
        }
        return false;
    }

    private static PaymentChannel channel(Booking b) {
        if (b.provider() == null) {
            throw new IllegalStateException("Booking " + b.key() + " has no provider");
        }
        return switch (b.provider()) {
            case MTN -> PaymentChannel.MTN_COLLECTION;
            case AIRTEL -> PaymentChannel.AIRTEL_COLLECTION;
            default -> throw new IllegalStateException("No Fineract payment type for provider " + b.provider());
        };
    }

    private void failed(Booking b, String error, boolean retryable) {
        int attempt = b.attempts() + 1;
        Instant next = null;
        if (retryable || attempt < MAX_REFUSED_ATTEMPTS) {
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
