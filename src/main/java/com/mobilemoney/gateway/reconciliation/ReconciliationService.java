package com.mobilemoney.gateway.reconciliation;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settings.PlatformSettings;
import com.mobilemoney.gateway.common.metrics.GatewayMetrics;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.payment.PaymentStatusService;

/**
 * Resolves payments that callbacks didn't: lost callbacks, uncertain initiations, providers that never call back.
 *
 * <p>Each run picks unresolved payments that are due and, for each, re-queries the provider; payments still
 * without a final result after {@code payments.pending-timeout} ({@code cards.pending-timeout} for a card
 * payment, whose payer is filling in a page rather than answering a prompt) are marked EXPIRED. Re-checks back off
 * exponentially from {@code payments.recheck-after} up to {@code reconciliation.max-check-interval}. EXPIRED
 * payments keep being re-checked for {@code reconciliation.late-result-window}, so a customer who paid late is
 * still recorded (and the merchant notified) as paid.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    /** Outcome of one run. */
    public record RunResult(int checked, int resolved, int expired, int errors) {}

    private final JdbcClient jdbc;
    private final PaymentStatusService status;
    private final GatewayProperties props;
    private final Clock clock;
    private final GatewayMetrics metrics;
    private final PlatformSettings settings;

    public ReconciliationService(JdbcClient jdbc, PaymentStatusService status, GatewayProperties props,
                                 Clock clock, GatewayMetrics metrics, PlatformSettings settings) {
        this.settings = settings;
        this.metrics = metrics;
        this.jdbc = jdbc;
        this.status = status;
        this.props = props;
        this.clock = clock;
    }

    public RunResult runOnce() {
        Instant now = clock.instant();
        List<UUID> due = findDue(now);
        if (due.isEmpty()) {
            return new RunResult(0, 0, 0, 0);
        }
        var rec = props.reconciliation();
        Semaphore permits = new Semaphore(Math.max(1, rec.concurrency()));
        List<Callable<Outcome>> tasks = new ArrayList<>();
        for (UUID id : due) {
            tasks.add(() -> {
                permits.acquire();
                try {
                    return reconcile(id);
                } finally {
                    permits.release();
                }
            });
        }
        int resolved = 0, expired = 0, errors = 0;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Outcome> f : executor.invokeAll(tasks)) {
                switch (outcomeOf(f)) {
                    case RESOLVED -> resolved++;
                    case EXPIRED -> expired++;
                    case ERROR -> errors++;
                    case UNCHANGED -> { }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        RunResult result = new RunResult(due.size(), resolved, expired, errors);
        metrics.reconciliationRun(result.checked(), result.resolved(), result.expired(), result.errors());
        log.info("Reconciliation: {} checked, {} resolved, {} expired, {} errors", result.checked(),
                result.resolved(), result.expired(), result.errors());
        return result;
    }

    private enum Outcome { RESOLVED, EXPIRED, UNCHANGED, ERROR }

    private Outcome reconcile(UUID id) {
        try {
            // Only unresolved payments are selected, so ending up SUCCESSFUL/FAILED means this run resolved it
            // (or a concurrent callback did, which is equally fine).
            Payment after = status.refresh(id);
            PaymentStatus s = after.getStatus();
            if (s.isTerminal()) {
                return Outcome.RESOLVED;
            }
            if (s != PaymentStatus.EXPIRED
                    && after.getCreatedAt().plus(status.pendingTimeout(after.getMethod())).isBefore(clock.instant())) {
                return status.expire(id).getStatus() == PaymentStatus.EXPIRED ? Outcome.EXPIRED : Outcome.UNCHANGED;
            }
            return Outcome.UNCHANGED;
        } catch (RuntimeException e) {
            log.warn("Reconciling payment {} failed: {}", id, e.toString());
            return Outcome.ERROR;
        }
    }

    private static Outcome outcomeOf(Future<Outcome> f) {
        try {
            return f.get();
        } catch (Exception e) {
            return Outcome.ERROR;
        }
    }

    /**
     * Unresolved payments that are due a re-check (exponential backoff since the last check), plus pending ones
     * past the timeout (so expiry is never delayed by the backoff). Oldest-checked first.
     */
    List<UUID> findDue(Instant now) {
        var rec = props.reconciliation();
        Instant settled = now.minus(props.payments().recheckAfter());
        Instant expireBefore = now.minus(props.payments().pendingTimeout());
        Instant cardExpireBefore = now.minus(settings.cardPendingTimeout());
        Instant lateCutoff = now.minus(rec.lateResultWindow());
        return jdbc.sql("""
                        select id from payments
                        where status in ('CREATED', 'PENDING', 'EXPIRED')
                          and created_at <= :settled
                          and (status <> 'EXPIRED' or created_at >= :lateCutoff)
                          and (
                            coalesce(last_checked_at, created_at)
                              + make_interval(secs => least(:baseSecs * power(2, least(check_count, 20)), :maxSecs))
                              <= :now
                            or (status in ('CREATED', 'PENDING') and created_at <=
                                  case when method = 'CARD' then cast(:cardExpireBefore as timestamptz)
                                       else cast(:expireBefore as timestamptz) end)
                          )
                        order by coalesce(last_checked_at, created_at)
                        limit :limit
                        """)
                .param("settled", Timestamp.from(settled))
                .param("lateCutoff", Timestamp.from(lateCutoff))
                .param("baseSecs", (double) Math.max(1, props.payments().recheckAfter().toSeconds()))
                .param("maxSecs", (double) rec.maxCheckInterval().toSeconds())
                .param("now", Timestamp.from(now))
                .param("expireBefore", Timestamp.from(expireBefore))
                .param("cardExpireBefore", Timestamp.from(cardExpireBefore))
                .param("limit", rec.batchSize())
                .query(UUID.class)
                .list();
    }
}
