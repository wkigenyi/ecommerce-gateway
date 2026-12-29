package com.mobilemoney.gateway.webhook;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.webhook.WebhookDelivery.Status;

/**
 * Transactional outbox for merchant webhooks. Rows are inserted in the same transaction as the payment status
 * change; workers then <em>claim</em> due rows by pushing {@code next_attempt_at} forward by a lease
 * ({@code FOR UPDATE SKIP LOCKED}), so several gateway instances can deliver concurrently without sending
 * the same attempt twice. Delivery is at-least-once: merchants should de-duplicate on the webhook id.
 */
@Repository
public class WebhookOutbox {

    private final JdbcClient jdbc;

    public WebhookOutbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * {@code id} is chosen by the caller because it is also embedded in the signed payload. Without a
     * {@code targetUrl} the row is SKIPPED: kept, and not sent until it is replayed.
     */
    public UUID insertWithId(UUID id, UUID merchantId, UUID paymentId, String eventType, String targetUrl,
                             String payload, Instant now) {
        jdbc.sql("""
                        insert into webhook_outbox (id, merchant_id, payment_id, event_type, target_url, payload,
                                                    status, attempts, next_attempt_at, created_at)
                        values (:id, :merchantId, :paymentId, :eventType, :targetUrl, :payload,
                                :status, 0, :now, :now)
                        """)
                .param("id", id)
                .param("merchantId", merchantId)
                .param("paymentId", paymentId)
                .param("eventType", eventType)
                .param("targetUrl", targetUrl)
                .param("status", targetUrl == null ? Status.SKIPPED.name() : Status.PENDING.name())
                .param("payload", payload)
                .param("now", Timestamp.from(now))
                .update();
        return id;
    }

    /** Claims up to {@code limit} due deliveries for this worker until {@code leaseUntil}. */
    public List<UUID> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.sql("""
                        update webhook_outbox set next_attempt_at = :leaseUntil
                        where id in (select id from webhook_outbox
                                     where status = 'PENDING' and next_attempt_at <= :now
                                     order by next_attempt_at
                                     limit :limit
                                     for update skip locked)
                        returning id
                        """)
                .param("now", Timestamp.from(now))
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    /** Claims one specific delivery if it is due. */
    public boolean claim(UUID id, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                        update webhook_outbox set next_attempt_at = :leaseUntil
                        where id = :id and status = 'PENDING' and next_attempt_at <= :now
                        """)
                .param("id", id)
                .param("now", Timestamp.from(now))
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .update() == 1;
    }

    /** Where a delivery goes now, and the environment of its event. {@code url} is null when there is none. */
    public record Target(String url, ApiEnvironment environment) {}

    /** The payment's own callback URL, else the merchant's current one: a corrected URL also gets older events. */
    public Target target(UUID id) {
        return jdbc.sql("""
                        select coalesce(p.callback_url, m.webhook_url) as url,
                               cast(w.payload as json) ->> 'environment' as environment
                        from webhook_outbox w
                        join merchants m on m.id = w.merchant_id
                        left join payments p on p.id = w.payment_id
                        where w.id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> new Target(rs.getString("url"), ApiEnvironment.valueOf(rs.getString("environment"))))
                .single();
    }

    /** Records where this attempt goes. */
    public void setTarget(UUID id, String url) {
        jdbc.sql("update webhook_outbox set target_url = :url where id = :id").param("url", url).param("id", id).update();
    }

    /** There is no URL any more. */
    public void markSkipped(UUID id) {
        jdbc.sql("update webhook_outbox set status = 'SKIPPED', target_url = null, last_error = null where id = :id")
                .param("id", id).update();
    }

    private static final String MISSED = """
             where merchant_id = :merchantId and payment_id is not null and status in ('DEAD', 'SKIPPED')
               and created_at >= :since
            """;

    public long countMissed(UUID merchantId, Instant since) {
        return jdbc.sql("select count(*) from webhook_outbox" + MISSED)
                .param("merchantId", merchantId).param("since", Timestamp.from(since)).query(Long.class).single();
    }

    /** Queues a merchant's DEAD and SKIPPED payment events again, with a fresh retry schedule. */
    public int requeueMissed(UUID merchantId, Instant since, Instant now) {
        return jdbc.sql("update webhook_outbox set status = 'PENDING', attempts = 0, next_attempt_at = :now" + MISSED)
                .param("merchantId", merchantId).param("since", Timestamp.from(since))
                .param("now", Timestamp.from(now)).update();
    }

    /** The event most recently tried at this URL, which need not be the newest one. */
    public Optional<WebhookDelivery> latestAttempted(UUID merchantId, String url) {
        return jdbc.sql("""
                        select * from webhook_outbox
                        where merchant_id = :merchantId and target_url = :url and attempts > 0
                        order by coalesce(last_attempt_at, delivered_at, created_at) desc limit 1
                        """)
                .param("merchantId", merchantId).param("url", url).query(WebhookOutbox::map).optional();
    }

    public Optional<Instant> lastDelivered(UUID merchantId, String url) {
        return jdbc.sql("""
                        select delivered_at from webhook_outbox
                        where merchant_id = :merchantId and target_url = :url and status = 'DELIVERED'
                        order by delivered_at desc limit 1
                        """)
                .param("merchantId", merchantId).param("url", url)
                .query((rs, n) -> instant(rs, "delivered_at")).optional();
    }

    public void markDelivered(UUID id, int responseCode, Instant now) {
        jdbc.sql("""
                        update webhook_outbox
                        set status = 'DELIVERED', attempts = attempts + 1, last_response_code = :code,
                            last_error = null, delivered_at = :now, last_attempt_at = :now
                        where id = :id
                        """)
                .param("id", id)
                .param("code", responseCode)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Records a failed attempt; {@code nextAttemptAt == null} means give up (DEAD). */
    public void markFailed(UUID id, Integer responseCode, String error, Instant nextAttemptAt, Instant now) {
        jdbc.sql("""
                        update webhook_outbox
                        set attempts = attempts + 1, last_response_code = :code, last_error = :error,
                            status = :status, next_attempt_at = :next, last_attempt_at = :now
                        where id = :id
                        """)
                .param("id", id)
                .param("code", responseCode)
                .param("error", error == null ? null : truncate(error, 1024))
                .param("status", nextAttemptAt == null ? Status.DEAD.name() : Status.PENDING.name())
                .param("next", Timestamp.from(nextAttemptAt == null ? now : nextAttemptAt))
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Re-queues a delivery (any status) with a fresh retry schedule. */
    public boolean replay(UUID id, Instant now) {
        return jdbc.sql("""
                        update webhook_outbox
                        set status = 'PENDING', attempts = 0, next_attempt_at = :now, delivered_at = null
                        where id = :id
                        """)
                .param("id", id)
                .param("now", Timestamp.from(now))
                .update() == 1;
    }

    public Optional<WebhookDelivery> find(UUID id) {
        return jdbc.sql("select * from webhook_outbox where id = :id")
                .param("id", id)
                .query(WebhookOutbox::map)
                .optional();
    }

    public record Filter(Status status, UUID merchantId, UUID paymentId) {}

    public List<WebhookDelivery> list(Filter f, int limit, int offset) {
        return jdbc.sql("""
                        select * from webhook_outbox
                        where (cast(:status as varchar) is null or status = :status)
                          and (cast(:merchantId as uuid) is null or merchant_id = :merchantId)
                          and (cast(:paymentId as uuid) is null or payment_id = :paymentId)
                        order by created_at desc
                        limit :limit offset :offset
                        """)
                .param("status", f.status() == null ? null : f.status().name())
                .param("merchantId", f.merchantId())
                .param("paymentId", f.paymentId())
                .param("limit", limit)
                .param("offset", offset)
                .query(WebhookOutbox::map)
                .list();
    }

    private static WebhookDelivery map(ResultSet rs, int row) throws SQLException {
        return new WebhookDelivery(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getString("event_type"),
                rs.getString("target_url"),
                rs.getString("payload"),
                Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                instant(rs, "next_attempt_at"),
                (Integer) rs.getObject("last_response_code"),
                rs.getString("last_error"),
                instant(rs, "created_at"),
                instant(rs, "delivered_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
