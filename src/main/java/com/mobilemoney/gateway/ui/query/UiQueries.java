package com.mobilemoney.gateway.ui.query;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.webhook.WebhookDelivery;

/**
 * Read-only queries behind the web UI lists and overviews. Every query takes an optional merchant id;
 * portal endpoints always pass the signed-in merchant's id, so merchants only ever see their own rows.
 */
@Component
public class UiQueries {

    public record PaymentFilter(UUID merchantId, PaymentStatus status, ProviderCode provider, ApiEnvironment environment,
                         String q, LocalDate from, LocalDate to) {
        static PaymentFilter none() {
            return new PaymentFilter(null, null, null, null, null, null, null);
        }

        PaymentFilter forMerchant(UUID id) {
            return new PaymentFilter(id, status, provider, environment, q, from, to);
        }
    }

    /** {@code msisdn} is null for a card payment; {@code cardBrand} and {@code cardLast4} are for one. */
    public record PaymentRow(UUID id, UUID merchantId, String merchantCode, String merchantReference,
                      PaymentMethod method, ProviderCode provider, boolean simulated, ApiEnvironment environment,
                      PaymentStatus status, long amount, String currency, String msisdn, String cardBrand,
                      String cardLast4, Instant createdAt, Instant completedAt) {}

    public record EventRow(long id, String type, String fromStatus, String toStatus, String detail, Instant createdAt) {
        public boolean stateChange() {
            return "STATE_CHANGE".equals(type);
        }
    }

    public record WebhookFilter(UUID merchantId, WebhookDelivery.Status status, UUID paymentId) {}

    public record WebhookRow(WebhookDelivery delivery, String merchantCode) {}

    public record StatusTotal(PaymentStatus status, long count, long amount) {}

    public record MerchantOption(UUID id, String code, String name) {}

    private final JdbcClient jdbc;

    UiQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- payments ---

    public PageView<PaymentRow> payments(PaymentFilter f, ZoneId zone, int page, int size) {
        List<String> where = new ArrayList<>();
        Map<String, Object> params = new HashMap<>();
        if (f.merchantId() != null) {
            where.add("p.merchant_id = :merchantId");
            params.put("merchantId", f.merchantId());
        }
        if (f.status() != null) {
            where.add("p.status = :status");
            params.put("status", f.status().name());
        }
        if (f.provider() != null) {
            where.add("p.provider = :provider");
            params.put("provider", f.provider().name());
        }
        if (f.environment() != null) {
            where.add("p.environment = :environment");
            params.put("environment", f.environment().name());
        }
        if (f.from() != null) {
            where.add("p.created_at >= :from");
            params.put("from", Timestamp.from(f.from().atStartOfDay(zone).toInstant()));
        }
        if (f.to() != null) {
            where.add("p.created_at < :to");
            params.put("to", Timestamp.from(f.to().plusDays(1).atStartOfDay(zone).toInstant()));
        }
        String q = f.q() == null ? "" : f.q().strip();
        if (!q.isEmpty()) {
            where.add(searchClause(q, params));
        }
        String whereSql = where.isEmpty() ? "" : " where " + String.join(" and ", where);

        long total = jdbc.sql("select count(*) from payments p" + whereSql).params(params)
                .query(Long.class).single();
        params.put("limit", size);
        params.put("offset", page * size);
        List<PaymentRow> rows = jdbc.sql("""
                        select p.id, p.merchant_id, m.code as merchant_code, p.merchant_reference, p.method,
                               p.provider, p.simulated, p.environment, p.status, p.amount, p.currency, p.msisdn,
                               p.card_brand, p.card_last4, p.created_at, p.completed_at
                        from payments p join merchants m on m.id = p.merchant_id
                        """ + whereSql + " order by p.created_at desc limit :limit offset :offset")
                .params(params)
                .query(UiQueries::paymentRow)
                .list();
        return new PageView<>(rows, page, size, total);
    }

    /** Matches a payment id, an exact phone number, a provider reference, or part of the merchant reference. */
    private static String searchClause(String q, Map<String, Object> params) {
        try {
            params.put("qId", UUID.fromString(q));
            return "p.id = :qId";
        } catch (IllegalArgumentException notUuid) {
            // fall through
        }
        params.put("q", q);
        params.put("qLike", "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        String clause = "p.merchant_reference ilike :qLike or p.provider_ref = :q or p.provider_transaction_id = :q";
        try {
            params.put("qMsisdn", Msisdn.parse(q).value());
            clause += " or p.msisdn = :qMsisdn";
        } catch (ApiException notAPhoneNumber) {
            // reference search only
        }
        return "(" + clause + ")";
    }

    public List<EventRow> events(UUID paymentId) {
        return jdbc.sql("""
                        select id, type, from_status, to_status, detail::text as detail, created_at
                        from payment_events where payment_id = :id order by id
                        """)
                .param("id", paymentId)
                .query((rs, i) -> new EventRow(rs.getLong("id"), rs.getString("type"), rs.getString("from_status"),
                        rs.getString("to_status"), rs.getString("detail"), instant(rs, "created_at")))
                .list();
    }

    public List<StatusTotal> statusTotals(UUID merchantId, ApiEnvironment environment, Instant since) {
        return jdbc.sql("""
                        select status, count(*) as n, coalesce(sum(amount), 0) as amount
                        from payments
                        where created_at >= :since and (cast(:merchantId as uuid) is null or merchant_id = :merchantId)
                          and (cast(:environment as varchar) is null or environment = :environment)
                        group by status
                        """)
                .param("since", Timestamp.from(since))
                .param("merchantId", merchantId)
                .param("environment", environment == null ? null : environment.name())
                .query((rs, i) -> new StatusTotal(PaymentStatus.valueOf(rs.getString("status")), rs.getLong("n"),
                        rs.getLong("amount")))
                .list();
    }

    // --- webhooks ---

    public PageView<WebhookRow> webhooks(WebhookFilter f, int page, int size) {
        String where = """
                 where (cast(:status as varchar) is null or w.status = :status)
                   and (cast(:merchantId as uuid) is null or w.merchant_id = :merchantId)
                   and (cast(:paymentId as uuid) is null or w.payment_id = :paymentId)
                """;
        Map<String, Object> params = new HashMap<>();
        params.put("status", f.status() == null ? null : f.status().name());
        params.put("merchantId", f.merchantId());
        params.put("paymentId", f.paymentId());
        long total = jdbc.sql("select count(*) from webhook_outbox w" + where).params(params)
                .query(Long.class).single();
        params.put("limit", size);
        params.put("offset", page * size);
        List<WebhookRow> rows = jdbc.sql("select w.*, m.code as merchant_code from webhook_outbox w "
                        + "join merchants m on m.id = w.merchant_id" + where
                        + " order by w.created_at desc limit :limit offset :offset")
                .params(params)
                .query((rs, i) -> new WebhookRow(delivery(rs), rs.getString("merchant_code")))
                .list();
        return new PageView<>(rows, page, size, total);
    }

    public long webhookCount(UUID merchantId, WebhookDelivery.Status status) {
        return jdbc.sql("""
                        select count(*) from webhook_outbox
                        where status = :status and (cast(:merchantId as uuid) is null or merchant_id = :merchantId)
                        """)
                .param("status", status.name())
                .param("merchantId", merchantId)
                .query(Long.class).single();
    }

    // --- merchants ---

    public List<MerchantOption> merchantOptions() {
        return jdbc.sql("select id, code, name from merchants order by code")
                .query((rs, i) -> new MerchantOption(rs.getObject("id", UUID.class), rs.getString("code"),
                        rs.getString("name")))
                .list();
    }

    public long merchantCount() {
        return jdbc.sql("select count(*) from merchants").query(Long.class).single();
    }

    private static PaymentRow paymentRow(ResultSet rs, int i) throws SQLException {
        return new PaymentRow(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                rs.getString("merchant_code"), rs.getString("merchant_reference"),
                PaymentMethod.valueOf(rs.getString("method")),
                ProviderCode.valueOf(rs.getString("provider")), rs.getBoolean("simulated"),
                ApiEnvironment.valueOf(rs.getString("environment")), PaymentStatus.valueOf(rs.getString("status")),
                rs.getLong("amount"), rs.getString("currency"), rs.getString("msisdn"), rs.getString("card_brand"),
                rs.getString("card_last4"), instant(rs, "created_at"), instant(rs, "completed_at"));
    }

    private static WebhookDelivery delivery(ResultSet rs) throws SQLException {
        return new WebhookDelivery(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                rs.getObject("payment_id", UUID.class), rs.getString("event_type"), rs.getString("target_url"),
                rs.getString("payload"), WebhookDelivery.Status.valueOf(rs.getString("status")), rs.getInt("attempts"),
                instant(rs, "next_attempt_at"), (Integer) rs.getObject("last_response_code"),
                rs.getString("last_error"), instant(rs, "created_at"), instant(rs, "delivered_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }
}
