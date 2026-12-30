package com.mobilemoney.gateway.messaging;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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

/**
 * The outbox of emails and SMS (table {@code notifications}). A message is queued once ({@code dedupeKey}), sent
 * by {@link #sendDue} through the channel's provider, and retried with backoff on a temporary failure; refused
 * ones are FAILED. With no provider for the channel, or no recipient, it is kept as SKIPPED, so it is visible.
 */
@Service
public class Notifications {

    private static final Logger log = LoggerFactory.getLogger(Notifications.class);
    private static final int BATCH = 50;
    private static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(30), Duration.ofHours(2));

    public enum Status { PENDING, SENT, FAILED, SKIPPED }

    public record Notification(long id, MessagingChannel channel, String purpose, String dedupeKey, UUID merchantId,
                               UUID invoiceId, String recipient, String subject, String body, Status status,
                               int attempts, String lastError, String provider, String providerMessageId,
                               Instant createdAt, Instant sentAt, boolean attachInvoice) {}

    /** {@code attachInvoice}: an email that carries the invoice's PDF. */
    public record NewMessage(MessagingChannel channel, String purpose, String dedupeKey, UUID merchantId,
                             UUID invoiceId, String recipient, String subject, String body, boolean attachInvoice) {

        public NewMessage(MessagingChannel channel, String purpose, String dedupeKey, UUID merchantId, UUID invoiceId,
                          String recipient, String subject, String body) {
            this(channel, purpose, dedupeKey, merchantId, invoiceId, recipient, subject, body, false);
        }
    }

    private final JdbcClient jdbc;
    private final MessagingSettings settings;
    private final Messengers messengers;
    private final ObjectProvider<MessageAttachments> attachments;
    private final Clock clock;

    public Notifications(JdbcClient jdbc, MessagingSettings settings, Messengers messengers,
                         ObjectProvider<MessageAttachments> attachments, Clock clock) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.messengers = messengers;
        this.attachments = attachments;
        this.clock = clock;
    }

    /** Queues it, once per dedupe key; returns whether it was new. */
    @Transactional
    public boolean queue(NewMessage m) {
        MessagingSettings.Config c = settings.current(m.channel());
        String skip = c.provider() == MessagingProvider.NONE ? "No " + m.channel() + " provider is set"
                : m.recipient() == null || m.recipient().isBlank() ? "No " + (m.channel() == MessagingChannel.EMAIL
                ? "email address" : "phone number") + " to send it to" : null;
        Timestamp now = Timestamp.from(clock.instant());
        return jdbc.sql("""
                        insert into notifications (channel, purpose, dedupe_key, merchant_id, invoice_id, recipient,
                                                   subject, body, status, next_attempt_at, last_error, provider,
                                                   created_at, attach_invoice)
                        values (:channel, :purpose, :key, :m, :invoice, :to, :subject, :body, :status, :now, :skip,
                                :provider, :now, :attach)
                        on conflict (dedupe_key) do nothing
                        """)
                .param("channel", m.channel().name()).param("purpose", m.purpose()).param("key", m.dedupeKey())
                .param("m", m.merchantId()).param("invoice", m.invoiceId()).param("to", m.recipient())
                .param("subject", m.subject()).param("body", m.body())
                .param("status", skip == null ? Status.PENDING.name() : Status.SKIPPED.name())
                .param("skip", skip).param("provider", c.provider().name()).param("now", now)
                .param("attach", m.attachInvoice())
                .update() == 1;
    }

    @Scheduled(fixedDelayString = "${gateway.messaging.send-poll-interval:30s}", initialDelayString = "45s")
    @SchedulerLock(name = "notifications", lockAtMostFor = "10m")
    public void scheduled() {
        sendDue();
    }

    /** Sends what is due; returns how many were sent. */
    public int sendDue() {
        List<Notification> due = jdbc.sql("""
                        select * from notifications where status = 'PENDING' and next_attempt_at <= :now
                        order by next_attempt_at, id limit :limit
                        """)
                .param("now", Timestamp.from(clock.instant())).param("limit", BATCH)
                .query(Notifications::row).list();
        int sent = 0;
        for (Notification n : due) {
            MessagingSettings.Config c = settings.current(n.channel());
            try {
                String id = messengers.send(c, n.recipient(), n.subject(), n.body(), attachment(n));
                jdbc.sql("""
                                update notifications set status = 'SENT', attempts = attempts + 1, last_error = null,
                                                         provider = :p, provider_message_id = :id, sent_at = :now
                                where id = :n
                                """)
                        .param("p", c.provider().name()).param("id", truncate(id, 200))
                        .param("now", Timestamp.from(clock.instant())).param("n", n.id()).update();
                sent++;
            } catch (Messengers.Failure e) {
                int attempt = n.attempts() + 1;
                boolean again = e.retryable && attempt <= BACKOFF.size();
                jdbc.sql("""
                                update notifications set status = :status, attempts = attempts + 1, last_error = :error,
                                                         provider = :p, next_attempt_at = :next
                                where id = :n
                                """)
                        .param("status", again ? Status.PENDING.name()
                                : c.provider() == MessagingProvider.NONE ? Status.SKIPPED.name() : Status.FAILED.name())
                        .param("error", truncate(e.getMessage(), 500)).param("p", c.provider().name())
                        .param("next", Timestamp.from(clock.instant().plus(BACKOFF.get(Math.min(attempt, BACKOFF.size()) - 1))))
                        .param("n", n.id()).update();
                log.warn("{} notification {} not sent (attempt {}){}: {}", n.channel(), n.id(), attempt,
                        again ? ", retrying" : "", e.getMessage());
            }
        }
        return sent;
    }

    private MessageAttachments.Attachment attachment(Notification n) {
        if (!n.attachInvoice()) {
            return null;
        }
        try {
            return attachments.getObject().forInvoice(n.invoiceId());
        } catch (RuntimeException e) {
            log.error("The invoice for notification {} could not be made", n.id(), e);
            throw new Messengers.Failure("The invoice's PDF could not be made: " + e.getMessage(), true);
        }
    }

    /** Puts a FAILED or SKIPPED message back in the queue (e.g. once a provider is set). Returns whether it was. */
    @Transactional
    public boolean retry(long id) {
        return jdbc.sql("""
                        update notifications set status = 'PENDING', attempts = 0, next_attempt_at = :now,
                                                 last_error = null
                        where id = :id and status in ('FAILED', 'SKIPPED') and recipient is not null
                        """)
                .param("now", Timestamp.from(clock.instant())).param("id", id).update() > 0;
    }

    /** Newest first; {@code status}, {@code merchantId} and {@code invoiceId} are optional filters. */
    @Transactional(readOnly = true)
    public List<Notification> list(Status status, UUID merchantId, UUID invoiceId, int limit) {
        return jdbc.sql("""
                        select * from notifications
                        where (cast(:status as varchar) is null or status = :status)
                          and (cast(:m as uuid) is null or merchant_id = :m)
                          and (cast(:i as uuid) is null or invoice_id = :i)
                        order by created_at desc, id desc limit :limit
                        """)
                .param("status", status == null ? null : status.name()).param("m", merchantId)
                .param("i", invoiceId).param("limit", limit)
                .query(Notifications::row).list();
    }

    private static Notification row(ResultSet rs, int n) throws SQLException {
        Timestamp sent = rs.getTimestamp("sent_at");
        return new Notification(rs.getLong("id"), MessagingChannel.valueOf(rs.getString("channel")),
                rs.getString("purpose"), rs.getString("dedupe_key"), rs.getObject("merchant_id", UUID.class),
                rs.getObject("invoice_id", UUID.class), rs.getString("recipient"), rs.getString("subject"),
                rs.getString("body"), Status.valueOf(rs.getString("status")), rs.getInt("attempts"),
                rs.getString("last_error"), rs.getString("provider"), rs.getString("provider_message_id"),
                rs.getTimestamp("created_at").toInstant(), sent == null ? null : sent.toInstant(),
                rs.getBoolean("attach_invoice"));
    }

    private static String truncate(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max);
    }
}
