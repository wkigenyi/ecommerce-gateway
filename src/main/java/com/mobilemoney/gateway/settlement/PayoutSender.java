package com.mobilemoney.gateway.settlement;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderResult;
import com.mobilemoney.gateway.provider.mtn.MtnDisbursement;

/**
 * Sends approved payouts to MTN wallets (MTN Disbursements) and records MTN's answer on the line.
 *
 * <p>Never pays twice. Each line has a disbursement reference fixed at approval, and MTN refuses a reference it
 * already has. A line is claimed (UNKNOWN) in its own transaction before MTN is called, so a crash mid-call leaves
 * it UNKNOWN, never QUEUED. UNKNOWN and SENT lines are only ever checked: one MTN has never heard of (404) is
 * sent again under the same reference; one it has is waited for until it is SUCCESSFUL (paid: the withdrawal is
 * booked) or FAILED (the amount is available again).
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.mtn-disbursement.enabled", havingValue = "true")
public class PayoutSender {

    private static final Logger log = LoggerFactory.getLogger(PayoutSender.class);
    private static final int BATCH = 20;
    private static final List<Duration> CHECK_AFTER = List.of(Duration.ofSeconds(15), Duration.ofSeconds(30),
            Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1));

    record Due(UUID id, UUID batchId, String sendStatus, UUID reference, String msisdn, long amount, long fee,
               String note, int attempts) {}

    private final JdbcClient jdbc;
    private final MtnDisbursement mtn;
    private final SettlementBatches batches;
    private final TransactionTemplate tx;
    private final Clock clock;

    public PayoutSender(JdbcClient jdbc, MtnDisbursement mtn, SettlementBatches batches, TransactionTemplate tx,
                        Clock clock) {
        this.jdbc = jdbc;
        this.mtn = mtn;
        this.batches = batches;
        this.tx = tx;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${gateway.settlement.send-poll-interval:15s}", initialDelayString = "30s")
    @SchedulerLock(name = "payout-sender", lockAtMostFor = "10m")
    public void scheduled() {
        runOnce();
    }

    /** Sends and checks what is due; returns how many lines got a final answer. */
    public int runOnce() {
        int done = 0;
        for (Due d : due()) {
            try {
                if (handle(d)) {
                    done++;
                }
            } catch (RuntimeException e) {
                log.error("Payout line {} could not be handled; tried again later", d.id(), e);
                later(d, "Gateway error: " + e.getMessage(), null);
            }
        }
        return done;
    }

    private List<Due> due() {
        return jdbc.sql("""
                        select l.id, l.batch_id, l.send_status, l.disbursement_ref, l.msisdn, l.amount, l.fee,
                               b.number || ' ' || m.code as note, l.send_attempts
                        from payout_lines l
                        join settlement_batches b on b.id = l.batch_id
                        join merchants m on m.id = l.merchant_id
                        where l.status = 'PENDING' and b.status = 'APPROVED'
                          and l.send_status in ('QUEUED', 'SENT', 'UNKNOWN') and l.next_send_at <= :now
                        order by l.next_send_at limit :limit
                        """)
                .param("now", Timestamp.from(clock.instant())).param("limit", BATCH)
                .query((rs, n) -> new Due(rs.getObject("id", UUID.class), rs.getObject("batch_id", UUID.class),
                        rs.getString("send_status"), rs.getObject("disbursement_ref", UUID.class),
                        rs.getString("msisdn"), rs.getLong("amount"), rs.getLong("fee"), rs.getString("note"),
                        rs.getInt("send_attempts")))
                .list();
    }

    /** Returns whether the line got a final answer. */
    private boolean handle(Due d) {
        if ("QUEUED".equals(d.sendStatus())) {
            return send(d);
        }
        ProviderResult r;
        try {
            r = mtn.status(d.reference());
        } catch (ProviderException e) {
            later(d, e.getMessage(), null);
            return false;
        }
        return switch (r.outcome()) {
            case SUCCESSFUL -> {
                batches.sentAndPaid(d.batchId(), d.id(), r.providerTransactionId());
                status(d, r.rawStatus());
                log.info("Payout line {} paid by MTN ({})", d.id(), r.providerTransactionId());
                yield true;
            }
            case FAILED -> {
                batches.sentAndFailed(d.batchId(), d.id(), "MTN: " + (r.reason() == null ? r.rawStatus() : r.reason()));
                status(d, r.rawStatus());
                log.warn("Payout line {} failed at MTN: {}", d.id(), r.reason());
                yield true;
            }
            // MTN never received it: safe to send again under the same reference.
            case NOT_FOUND -> send(d);
            default -> {
                later(d, null, r.rawStatus());
                yield false;
            }
        };
    }

    private boolean send(Due d) {
        if (!claim(d)) {
            return false;
        }
        try {
            ProviderResult r = mtn.transfer(d.reference(), d.msisdn(), d.amount() - d.fee(), d.id().toString(),
                    d.note());
            jdbc.sql("""
                            update payout_lines set send_status = 'SENT', provider_status = :status,
                                                    last_send_error = null, next_send_at = :next
                            where id = :id
                            """)
                    .param("status", r.rawStatus()).param("next", Timestamp.from(clock.instant().plus(CHECK_AFTER.get(0))))
                    .param("id", d.id()).update();
            return false;
        } catch (ProviderException e) {
            if (e.kind() == ProviderException.Kind.REJECTED) {
                batches.sentAndFailed(d.batchId(), d.id(), "MTN refused: " + e.getMessage());
                return true;
            }
            // Not known whether MTN has it: leave it UNKNOWN, for the status check.
            later(d, e.getMessage(), null);
            return false;
        }
    }

    /** QUEUED or checked lines become UNKNOWN before MTN is called; false when another run got there first. */
    private boolean claim(Due d) {
        Boolean claimed = tx.execute(s -> {
            String batchStatus = jdbc.sql("select status from settlement_batches where id = :b for update")
                    .param("b", d.batchId()).query(String.class).single();
            if (!"APPROVED".equals(batchStatus)) {
                return false;
            }
            return jdbc.sql("""
                            update payout_lines set send_status = 'UNKNOWN', send_attempts = send_attempts + 1,
                                                    next_send_at = :next
                            where id = :id and status = 'PENDING' and send_status = :expected
                            """)
                    .param("next", Timestamp.from(clock.instant().plus(CHECK_AFTER.get(1))))
                    .param("id", d.id()).param("expected", d.sendStatus())
                    .update() == 1;
        });
        return Boolean.TRUE.equals(claimed);
    }

    private void later(Due d, String error, String providerStatus) {
        Duration wait = CHECK_AFTER.get(Math.min(d.attempts() + 1, CHECK_AFTER.size() - 1));
        Instant next = clock.instant().plus(wait);
        jdbc.sql("""
                        update payout_lines set send_attempts = send_attempts + 1, next_send_at = :next,
                                                last_send_error = coalesce(:error, last_send_error),
                                                provider_status = coalesce(:status, provider_status)
                        where id = :id
                        """)
                .param("next", Timestamp.from(next)).param("error", truncate(error)).param("status", providerStatus)
                .param("id", d.id()).update();
    }

    private void status(Due d, String providerStatus) {
        jdbc.sql("update payout_lines set provider_status = :s where id = :id")
                .param("s", providerStatus).param("id", d.id()).update();
    }

    private static String truncate(String s) {
        return s == null ? null : s.length() <= 300 ? s : s.substring(0, 300);
    }
}
