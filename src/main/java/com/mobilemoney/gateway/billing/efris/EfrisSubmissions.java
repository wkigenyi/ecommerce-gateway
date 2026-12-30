package com.mobilemoney.gateway.billing.efris;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Submits issued invoices to EFRIS (those {@code efris_status} PENDING: queued when issued, with an EFRIS client
 * configured) and stores the fiscal document number and verification code URA gives back. A temporary failure is
 * retried with backoff; one URA refuses is FAILED, shown on the invoice, and retried by an admin once fixed.
 */
@Service
public class EfrisSubmissions {

    private static final Logger log = LoggerFactory.getLogger(EfrisSubmissions.class);
    private static final int BATCH = 20;
    private static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(30), Duration.ofHours(2), Duration.ofHours(6));

    private record Due(UUID id, String number, String merchantName, String tin, java.time.LocalDate issuedOn, String currency,
                       long fee, long vat, long total, java.time.LocalDate periodStart, int attempts) {}

    private final JdbcClient jdbc;
    private final ObjectProvider<EfrisClient> client;
    private final Clock clock;

    public EfrisSubmissions(JdbcClient jdbc, ObjectProvider<EfrisClient> client, Clock clock) {
        this.jdbc = jdbc;
        this.client = client;
        this.clock = clock;
    }

    /** Whether invoices are submitted to EFRIS by the gateway. */
    public boolean enabled() {
        return client.getIfAvailable() != null;
    }

    @Scheduled(fixedDelayString = "${gateway.efris.poll-interval:1m}", initialDelayString = "50s")
    @SchedulerLock(name = "efris-submissions", lockAtMostFor = "10m")
    public void scheduled() {
        submitDue();
    }

    /** Submits what is due; returns how many were fiscalised. */
    public int submitDue() {
        EfrisClient efris = client.getIfAvailable();
        if (efris == null) {
            return 0;
        }
        List<Due> due = jdbc.sql("""
                        select i.id, i.number, i.issued_on, i.currency, i.fee, i.vat, i.total, i.period_start,
                               i.efris_attempts,
                               coalesce(i.buyer_details::json ->> 'legalName', b.legal_name, m.name) as name,
                               case when i.buyer_details is null then b.tin
                                    else i.buyer_details::json ->> 'tin' end as tin
                        from invoices i join merchants m on m.id = i.merchant_id
                        left join merchant_billing b on b.merchant_id = i.merchant_id
                        where i.efris_status = 'PENDING' and i.efris_next_attempt_at <= :now
                        order by i.efris_next_attempt_at limit :limit
                        """)
                .param("now", Timestamp.from(clock.instant())).param("limit", BATCH)
                .query((rs, n) -> new Due(rs.getObject("id", UUID.class), rs.getString("number"), rs.getString("name"),
                        rs.getString("tin"),
                        rs.getDate("issued_on").toLocalDate(), rs.getString("currency"), rs.getLong("fee"),
                        rs.getLong("vat"), rs.getLong("total"), rs.getDate("period_start").toLocalDate(),
                        rs.getInt("efris_attempts")))
                .list();
        int done = 0;
        for (Due d : due) {
            try {
                EfrisClient.Fiscalised f = efris.submit(new EfrisClient.Invoice(d.number(), d.merchantName(), d.tin(),
                        d.issuedOn(), d.currency(), d.fee(), d.vat(), d.total(),
                        "Payment gateway fees, " + d.periodStart().getMonth() + " " + d.periodStart().getYear()));
                jdbc.sql("""
                                update invoices set efris_status = 'SUBMITTED', efris_fdn = :fdn,
                                                    efris_verification_code = :code, efris_last_error = null,
                                                    efris_attempts = efris_attempts + 1, efris_submitted_at = :now
                                where id = :id and efris_status = 'PENDING'
                                """)
                        .param("fdn", f.fdn()).param("code", f.verificationCode())
                        .param("now", Timestamp.from(clock.instant())).param("id", d.id()).update();
                log.info("Invoice {} fiscalised with EFRIS: {}", d.number(), f.fdn());
                done++;
            } catch (EfrisClient.Failure e) {
                int attempt = d.attempts() + 1;
                boolean again = e.retryable && attempt <= BACKOFF.size();
                jdbc.sql("""
                                update invoices set efris_status = :status, efris_last_error = :error,
                                                    efris_attempts = efris_attempts + 1, efris_next_attempt_at = :next
                                where id = :id
                                """)
                        .param("status", again ? "PENDING" : "FAILED")
                        .param("error", e.getMessage().length() > 500 ? e.getMessage().substring(0, 500) : e.getMessage())
                        .param("next", Timestamp.from(clock.instant().plus(BACKOFF.get(Math.min(attempt, BACKOFF.size()) - 1))))
                        .param("id", d.id()).update();
                log.warn("Invoice {} not fiscalised (attempt {}){}: {}", d.number(), attempt, again ? ", retrying" : "",
                        e.getMessage());
            }
        }
        return done;
    }

    /** Puts a FAILED invoice back in the queue, due now. */
    @Transactional
    public void retry(UUID invoiceId) {
        if (!enabled()) {
            throw new ApiException(ErrorCode.CONFLICT, "EFRIS is not set up on this gateway; enter the numbers by hand");
        }
        int n = jdbc.sql("""
                        update invoices set efris_status = 'PENDING', efris_next_attempt_at = :now, efris_attempts = 0
                        where id = :id and efris_status = 'FAILED'
                        """)
                .param("now", Timestamp.from(clock.instant())).param("id", invoiceId).update();
        if (n == 0) {
            throw new ApiException(ErrorCode.CONFLICT, "Only an invoice whose EFRIS submission FAILED can be retried");
        }
    }
}
