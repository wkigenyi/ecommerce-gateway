package com.mobilemoney.gateway.common.metrics;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.PaymentFinalized;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Business metrics (Prometheus at {@code /actuator/prometheus}). HTTP server and provider HTTP client timings
 * come from Spring's own {@code http.server.requests} / {@code http.client.requests}.
 *
 * <ul>
 *   <li>{@code gateway.payments.requested} - accepted payment requests (provider, environment, simulated)</li>
 *   <li>{@code gateway.payments.completed} - final statuses (status, provider, environment, late)</li>
 *   <li>{@code gateway.payments.time.to.final} - creation to final status</li>
 *   <li>{@code gateway.payments.unresolved} - CREATED / PENDING payments right now</li>
 *   <li>{@code gateway.webhooks.attempts} - delivery attempts (outcome: delivered | retry | dead)</li>
 *   <li>{@code gateway.webhooks.backlog} - outbox rows (status: PENDING | DEAD)</li>
 *   <li>{@code gateway.reconciliation.payments} - per run (outcome: checked | resolved | expired | error)</li>
 *   <li>{@code gateway.ratelimit.rejected} - requests refused with 429 (limiter)</li>
 *   <li>{@code gateway.auth.login.failures} - failed logins (dashboard and admin API)</li>
 * </ul>
 *
 * Tags never contain merchant ids, references or phone numbers, so cardinality stays small.
 */
@Component
public class GatewayMetrics {

    /** Gauges query the database, so their values are cached between scrapes. */
    private static final Duration GAUGE_CACHE = Duration.ofSeconds(15);

    private final MeterRegistry registry;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final AtomicReference<Backlog> backlog = new AtomicReference<>();

    private record Backlog(long unresolvedPayments, long pendingWebhooks, long deadWebhooks, Instant at) {}

    public GatewayMetrics(MeterRegistry registry, JdbcClient jdbc, Clock clock) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.clock = clock;
        Gauge.builder("gateway.payments.unresolved", this, m -> m.backlog().unresolvedPayments())
                .description("Payments still CREATED or PENDING").register(registry);
        Gauge.builder("gateway.webhooks.backlog", this, m -> m.backlog().pendingWebhooks())
                .tag("status", "PENDING").description("Webhook deliveries waiting to be (re)sent").register(registry);
        Gauge.builder("gateway.webhooks.backlog", this, m -> m.backlog().deadWebhooks())
                .tag("status", "DEAD").description("Webhook deliveries that used up every retry").register(registry);
    }

    public void paymentCreated(ProviderCode provider, ApiEnvironment environment, boolean simulated) {
        Counter.builder("gateway.payments.requested")
                .description("Payment requests accepted and sent to a provider")
                .tag("provider", provider.name())
                .tag("environment", environment.name())
                .tag("simulated", String.valueOf(simulated))
                .register(registry).increment();
    }

    /** After commit, so rolled-back transitions are not counted. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onPaymentFinalized(PaymentFinalized e) {
        boolean late = e.previousStatus() == PaymentStatus.EXPIRED;
        Counter.builder("gateway.payments.completed")
                .description("Payments reaching a final status")
                .tag("status", e.status().name())
                .tag("provider", e.provider().name())
                .tag("environment", e.environment().name())
                .tag("late", String.valueOf(late))
                .register(registry).increment();
        if (!late && e.createdAt() != null && e.finalizedAt() != null) {
            Timer.builder("gateway.payments.time.to.final")
                    .description("Time from payment creation to its final status")
                    .tag("status", e.status().name())
                    .tag("provider", e.provider().name())
                    .publishPercentileHistogram()
                    .register(registry)
                    .record(Duration.between(e.createdAt(), e.finalizedAt()));
        }
    }

    public void webhookAttempt(String outcome, Duration took) {
        Timer.builder("gateway.webhooks.attempts")
                .description("Webhook delivery attempts")
                .tag("outcome", outcome)
                .register(registry).record(took);
    }

    public void reconciliationRun(int checked, int resolved, int expired, int errors) {
        count("checked", checked);
        count("resolved", resolved);
        count("expired", expired);
        count("error", errors);
    }

    private void count(String outcome, int n) {
        Counter.builder("gateway.reconciliation.payments")
                .description("Payments handled by reconciliation runs")
                .tag("outcome", outcome)
                .register(registry).increment(n);
    }

    public void rateLimited(String limiter) {
        Counter.builder("gateway.ratelimit.rejected")
                .description("Requests rejected with 429 Too Many Requests")
                .tag("limiter", limiter)
                .register(registry).increment();
    }

    public void loginFailed(boolean locked) {
        Counter.builder("gateway.auth.login.failures")
                .description("Failed dashboard / admin API logins")
                .tag("locked", String.valueOf(locked))
                .register(registry).increment();
    }

    private Backlog backlog() {
        Instant now = clock.instant();
        Backlog current = backlog.get();
        if (current != null && current.at().plus(GAUGE_CACHE).isAfter(now)) {
            return current;
        }
        try {
            Backlog fresh = jdbc.sql("""
                            select (select count(*) from payments where status in ('CREATED', 'PENDING')) as unresolved,
                                   (select count(*) from webhook_outbox where status = 'PENDING') as pending,
                                   (select count(*) from webhook_outbox where status = 'DEAD') as dead
                            """)
                    .query((rs, i) -> new Backlog(rs.getLong("unresolved"), rs.getLong("pending"),
                            rs.getLong("dead"), now))
                    .single();
            backlog.set(fresh);
            return fresh;
        } catch (RuntimeException e) {
            // Database unavailable: keep reporting the last known values rather than failing the scrape.
            return current != null ? current : new Backlog(0, 0, 0, now);
        }
    }
}
