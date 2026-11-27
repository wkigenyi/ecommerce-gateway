package com.mobilemoney.gateway.accounting;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal.Line;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal.Side;

/**
 * The outbox of GL journal entries to send to Fineract (table {@code journal_postings}), like
 * {@link AccountingBookings} for merchant accounts: queued in the same transaction as what caused them, sent by
 * {@link AccountingPostingJob}, retried until Fineract has them, checked by {@link AccountingCheck}.
 */
@Service
public class JournalPostings {

    public enum Kind { CARD_SETTLEMENT, PROVIDER_STATEMENT }

    public enum Status { PENDING, POSTED, DEAD }

    public record Posting(long id, String reference, Kind kind, LocalDate valueDate, String currency, long amount,
                          List<Line> lines, String comments, Status status, int attempts, Instant nextAttemptAt,
                          String lastError, String fineractTransactionId, Instant createdAt, Instant postedAt) {}

    private static final int MAX_ERROR = 500;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public JournalPostings(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** Queues a balanced entry, due now. Returns its id. */
    @Transactional
    public long queue(String reference, Kind kind, LocalDate day, String currency, String comments, List<Line> lines) {
        long debits = lines.stream().filter(l -> l.side() == Side.DEBIT).mapToLong(Line::amount).sum();
        long credits = lines.stream().filter(l -> l.side() == Side.CREDIT).mapToLong(Line::amount).sum();
        if (debits != credits || debits <= 0) {
            throw new IllegalArgumentException("Journal entry " + reference + " does not balance: debits " + debits
                    + ", credits " + credits);
        }
        List<Map<String, Object>> stored = new ArrayList<>();
        for (Line l : lines) {
            if (l.amount() > 0) {
                stored.add(Map.of("gl", l.account().code, "side", l.side().name(), "amount", l.amount()));
            }
        }
        Timestamp now = Timestamp.from(clock.instant());
        return jdbc.sql("""
                        insert into journal_postings (reference, kind, value_date, currency, amount, lines, comments,
                                                      status, next_attempt_at, created_at)
                        values (:ref, :kind, :day, :currency, :amount, :lines, :comments, 'PENDING', :now, :now)
                        returning id
                        """)
                .param("ref", reference).param("kind", kind.name()).param("day", Date.valueOf(day))
                .param("currency", currency).param("amount", debits).param("lines", json.writeValueAsString(stored))
                .param("comments", comments.length() > 500 ? comments.substring(0, 500) : comments)
                .param("now", now)
                .query(Long.class).single();
    }

    @Transactional(readOnly = true)
    public List<Posting> due(int limit) {
        return jdbc.sql("""
                        select * from journal_postings where status = 'PENDING' and next_attempt_at <= :now
                        order by id limit :limit
                        """)
                .param("now", Timestamp.from(clock.instant())).param("limit", limit)
                .query(this::row).list();
    }

    @Transactional(readOnly = true)
    public List<Posting> list(Status status, int limit) {
        return jdbc.sql("""
                        select * from journal_postings where (cast(:status as varchar) is null or status = :status)
                        order by id desc limit :limit
                        """)
                .param("status", status == null ? null : status.name()).param("limit", limit)
                .query(this::row).list();
    }

    /** POSTED and not yet checked against Fineract. */
    @Transactional(readOnly = true)
    public List<Posting> unverified(int limit) {
        return jdbc.sql("select * from journal_postings where status = 'POSTED' and verified_at is null order by id limit :l")
                .param("l", limit).query(this::row).list();
    }

    /** DEAD, or PENDING since before {@code before}. */
    @Transactional(readOnly = true)
    public List<Posting> stuck(Instant before) {
        return jdbc.sql("""
                        select * from journal_postings
                        where status = 'DEAD' or (status = 'PENDING' and created_at < :before)
                        order by id limit 200
                        """)
                .param("before", Timestamp.from(before)).query(this::row).list();
    }

    @Transactional
    public void markPosted(long id, String transactionId) {
        jdbc.sql("""
                        update journal_postings set status = 'POSTED', attempts = attempts + 1, last_error = null,
                                                    fineract_transaction_id = :tx, posted_at = :now
                        where id = :id
                        """)
                .param("tx", transactionId).param("now", Timestamp.from(clock.instant())).param("id", id).update();
    }

    @Transactional
    public void markVerified(long id) {
        jdbc.sql("update journal_postings set verified_at = :now where id = :id")
                .param("now", Timestamp.from(clock.instant())).param("id", id).update();
    }

    /** A failed attempt: retried at {@code next}, or given up (DEAD) when that is null. */
    @Transactional
    public void markAttemptFailed(long id, String error, Instant next) {
        jdbc.sql("""
                        update journal_postings
                        set status = :status, attempts = attempts + 1, last_error = :error,
                            next_attempt_at = coalesce(:next, next_attempt_at)
                        where id = :id
                        """)
                .param("status", next == null ? Status.DEAD.name() : Status.PENDING.name())
                .param("error", error == null ? null : error.length() > MAX_ERROR ? error.substring(0, MAX_ERROR) : error)
                .param("next", next == null ? null : Timestamp.from(next)).param("id", id)
                .update();
    }

    /** Puts a DEAD entry back in the queue, due now. Returns whether it was DEAD. */
    @Transactional
    public boolean retryDead(long id) {
        return jdbc.sql("""
                        update journal_postings set status = 'PENDING', next_attempt_at = :now
                        where id = :id and status = 'DEAD'
                        """)
                .param("now", Timestamp.from(clock.instant())).param("id", id).update() > 0;
    }

    private Posting row(ResultSet rs, int n) throws SQLException {
        List<Line> lines = new ArrayList<>();
        for (JsonNode l : json.readTree(rs.getString("lines"))) {
            lines.add(new Line(gl(l.path("gl").asString()), Side.valueOf(l.path("side").asString()),
                    l.path("amount").asLong()));
        }
        Timestamp posted = rs.getTimestamp("posted_at");
        return new Posting(rs.getLong("id"), rs.getString("reference"), Kind.valueOf(rs.getString("kind")),
                rs.getDate("value_date").toLocalDate(), rs.getString("currency"), rs.getLong("amount"), lines,
                rs.getString("comments"), Status.valueOf(rs.getString("status")), rs.getInt("attempts"),
                rs.getTimestamp("next_attempt_at").toInstant(), rs.getString("last_error"),
                rs.getString("fineract_transaction_id"), rs.getTimestamp("created_at").toInstant(),
                posted == null ? null : posted.toInstant());
    }

    private static GlAccount gl(String code) {
        for (GlAccount a : GlAccount.values()) {
            if (a.code.equals(code)) {
                return a;
            }
        }
        throw new IllegalStateException("Unknown GL account " + code);
    }
}
