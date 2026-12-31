package com.mobilemoney.gateway.accounting;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.accounting.BookingLines.Account;
import com.mobilemoney.gateway.accounting.BookingLines.Match;
import com.mobilemoney.gateway.accounting.BookingLines.Unlinked;
import com.mobilemoney.gateway.accounting.fineract.FineractAccounts;
import com.mobilemoney.gateway.accounting.fineract.FineractAccounts.Transaction;
import com.mobilemoney.gateway.provider.ProviderHttp;

/**
 * Looks up in Fineract the fee and VAT lines of posted bookings that do not have them: those posted before the
 * gateway kept their ids, and the odd one whose answer was lost. Reads only. A booking whose lines cannot be told
 * for certain is marked unclear and left alone. Usually there is nothing to do, and nothing is read.
 */
@Component
@ConditionalOnProperty(name = "gateway.fineract.enabled", havingValue = "true")
public class BookingLinesJob {

    private static final Logger log = LoggerFactory.getLogger(BookingLinesJob.class);
    private static final int PAGE = 200;

    private final BookingLines lines;
    private final MerchantAccounts accounts;
    private final FineractAccounts fineract;

    public BookingLinesJob(BookingLines lines, MerchantAccounts accounts, FineractAccounts fineract) {
        this.lines = lines;
        this.accounts = accounts;
        this.fineract = fineract;
    }

    @Scheduled(fixedDelayString = "PT15M", initialDelayString = "PT1M")
    @SchedulerLock(name = "accounting-booking-lines", lockAtMostFor = "1h")
    public void scheduled() {
        runOnce();
    }

    /** Returns how many bookings got their lines. */
    public int runOnce() {
        int linked = 0;
        for (Account a : lines.accountsToLink()) {
            try {
                linked += link(a);
            } catch (RuntimeException e) {
                // Fineract not answering, say: tried again on the next run.
                log.warn("Could not look up the {} booking lines of merchant {}: {}", a.product(), a.merchantId(),
                        ProviderHttp.rootMessage(e));
            }
        }
        return linked;
    }

    private int link(Account a) {
        Optional<MerchantAccounts.Row> account = accounts.forMerchant(a.merchantId()).stream()
                .filter(r -> r.product() == a.product() && r.status() == MerchantAccounts.Status.OPEN).findFirst();
        List<Unlinked> bookings = lines.unlinked(a);
        if (account.isEmpty() || bookings.isEmpty()) {
            return 0;
        }
        long oldest = bookings.stream().min(Comparator.comparingLong(Unlinked::transactionId)).orElseThrow()
                .transactionId();
        List<Transaction> history = history(account.get().fineractAccountId(), oldest);
        Set<Long> known = lines.linkedIds(a);
        int linked = 0;
        for (Unlinked b : bookings) {
            Optional<Match> m = BookingLines.match(b, history, known);
            if (m.isPresent()) {
                lines.link(b.id(), m.get().feeTransactionId(), m.get().vatTransactionId());
                linked++;
            } else {
                lines.markUnclear(b.id());
                log.warn("The fee or VAT line of booking {} (Fineract transaction {}) could not be told for certain",
                        b.id(), b.transactionId());
            }
        }
        log.info("Found the Fineract lines of {} of {} {} booking(s) of merchant {}", linked, bookings.size(),
                a.product(), a.merchantId());
        return linked;
    }

    /** The account's lines from just before {@code oldest} on, oldest first. */
    private List<Transaction> history(long accountId, long oldest) {
        // By id, so a line read twice (new ones shift the pages) counts once.
        TreeMap<Long, Transaction> byId = new TreeMap<>();
        for (int offset = 0; ; offset += PAGE) {
            List<Transaction> page = fineract.transactions(accountId, offset, PAGE).items();
            page.forEach(t -> byId.put(t.id(), t));
            // One line before the oldest is enough: a fee comes right before its VAT.
            if (page.size() < PAGE || byId.firstKey() < oldest) {
                return new ArrayList<>(byId.values());
            }
        }
    }
}
