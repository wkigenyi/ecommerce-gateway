package com.mobilemoney.gateway.payment;

import java.time.Clock;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/** Appends to the payment_events audit trail. Detail must never contain secrets or full MSISDNs. */
@Component
public class PaymentEventRecorder {

    public enum Type { STATE_CHANGE, PROVIDER_CALL, CALLBACK_RECEIVED, STATUS_CHECK }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public PaymentEventRecorder(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public void stateChange(UUID paymentId, PaymentStatus from, PaymentStatus to, Map<String, ?> detail) {
        insert(paymentId, Type.STATE_CHANGE, from, to, detail);
    }

    public void record(UUID paymentId, Type type, Map<String, ?> detail) {
        insert(paymentId, type, null, null, detail);
    }

    private void insert(UUID paymentId, Type type, PaymentStatus from, PaymentStatus to, Map<String, ?> detail) {
        jdbc.sql("""
                        insert into payment_events (payment_id, type, from_status, to_status, detail, created_at)
                        values (:paymentId, :type, :from, :to, cast(:detail as jsonb), :createdAt)
                        """)
                .param("paymentId", paymentId)
                .param("type", type.name())
                .param("from", from == null ? null : from.name())
                .param("to", to == null ? null : to.name())
                .param("detail", detail == null ? null : json.writeValueAsString(detail))
                .param("createdAt", Timestamp.from(clock.instant()))
                .update();
    }
}
