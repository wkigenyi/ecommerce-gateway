package com.mobilemoney.gateway.accounting;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.accounting.fineract.FineractAccountOpener;
import com.mobilemoney.gateway.accounting.fineract.FineractCatalog;
import com.mobilemoney.gateway.accounting.fineract.FineractException;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantRepository;
import com.mobilemoney.gateway.provider.ProviderHttp;

/**
 * Opens queued merchant accounts in Fineract. Waits until the Fineract set-up is ready. Network and server
 * errors are retried with backoff for as long as it takes; anything else (Fineract refusing the request, an
 * account in an unusable state) is retried a few times and then marked FAILED for an admin to look at and retry.
 */
@Component
@ConditionalOnProperty(name = "gateway.fineract.enabled", havingValue = "true")
public class MerchantAccountsJob {

    private static final Logger log = LoggerFactory.getLogger(MerchantAccountsJob.class);
    private static final int BATCH = 20;
    private static final int MAX_REFUSED_ATTEMPTS = 3;
    private static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(15), Duration.ofHours(1));

    private final MerchantAccounts accounts;
    private final MerchantRepository merchants;
    private final FineractSetup setup;
    private final FineractAccountOpener opener;
    private final GatewayProperties props;
    private final Clock clock;

    public MerchantAccountsJob(MerchantAccounts accounts, MerchantRepository merchants, FineractSetup setup,
                               FineractAccountOpener opener, GatewayProperties props, Clock clock) {
        this.accounts = accounts;
        this.merchants = merchants;
        this.setup = setup;
        this.opener = opener;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${gateway.fineract.account-poll-interval:15s}", initialDelayString = "20s")
    @SchedulerLock(name = "fineract-merchant-accounts", lockAtMostFor = "10m")
    public void scheduled() {
        runOnce();
    }

    /** Opens what is due now; returns how many accounts were opened. */
    public int runOnce() {
        Optional<FineractCatalog> catalog = setup.catalog();
        if (catalog.isEmpty()) {
            return 0;
        }
        LocalDate today = LocalDate.now(clock.withZone(props.fineract().tenantZone()));
        int opened = 0;
        for (MerchantAccounts.Row row : accounts.due(BATCH)) {
            if (open(row, catalog.get(), today)) {
                opened++;
            }
        }
        return opened;
    }

    private boolean open(MerchantAccounts.Row row, FineractCatalog catalog, LocalDate today) {
        Merchant merchant = merchants.findById(row.merchantId()).orElse(null);
        if (merchant == null) {
            accounts.markAttemptFailed(row.id(), "Merchant not found", null);
            return false;
        }
        try {
            var result = opener.open(new FineractAccountOpener.Holder(merchant.getId(), merchant.getName(),
                    merchant.getContactPhone(), merchant.getContactEmail()), row.product(), catalog, today);
            accounts.markOpen(row.id(), result.clientId(), result.accountId(), result.accountNo());
            log.info("Fineract {} account {} open for merchant {}", row.product(), result.accountNo(),
                    merchant.getCode());
            return true;
        } catch (FineractException e) {
            failed(row, e.getMessage(), e.retryable(), e.held());
        } catch (FineractAccountOpener.AccountUnusable e) {
            failed(row, e.getMessage(), false, false);
        } catch (RuntimeException e) {
            failed(row, ProviderHttp.rootMessage(e), false, false);
        }
        return false;
    }

    /** {@code held}: a person approves it in Fineract, then retries; repeating it here would only ask again. */
    private void failed(MerchantAccounts.Row row, String error, boolean retryable, boolean held) {
        int attempt = row.attempts() + 1;
        Instant next = null;
        if (retryable || (!held && attempt < MAX_REFUSED_ATTEMPTS)) {
            next = clock.instant().plus(BACKOFF.get(Math.min(attempt, BACKOFF.size()) - 1));
        }
        accounts.markAttemptFailed(row.id(), error, next);
        if (next == null) {
            log.error("Fineract {} account for merchant {} FAILED after {} attempts: {}", row.product(),
                    row.merchantId(), attempt, error);
        } else {
            log.warn("Fineract {} account for merchant {} not opened (attempt {}), retrying at {}: {}",
                    row.product(), row.merchantId(), attempt, next, error);
        }
    }
}
