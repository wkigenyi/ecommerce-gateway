package com.mobilemoney.gateway.webhook;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.metrics.GatewayMetrics;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantNotices;
import com.mobilemoney.gateway.merchant.MerchantRepository;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.WebhookTargets;

/**
 * Delivers queued webhooks: immediately after the enqueuing transaction commits, and from a poller that
 * picks up retries and anything missed (e.g. after a crash). Retries follow
 * {@code gateway.webhooks.retry-schedule}; after the last one the delivery is DEAD and can be replayed by an
 * admin or the merchant, who is told of it by email and SMS (once a day). Each attempt goes to the current URL.
 */
@Component
public class WebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);

    /** Whose days count for "once a day". */
    private static final ZoneId NOTICE_ZONE = ZoneId.of("Africa/Kampala");

    private final WebhookOutbox outbox;
    private final WebhookSender sender;
    private final MerchantRepository merchants;
    private final MerchantService merchantService;
    private final GatewayProperties.Webhooks config;
    private final Clock clock;
    private final GatewayMetrics metrics;
    private final WebhookTargets targets;
    private final MerchantNotices notices;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    public WebhookDispatcher(WebhookOutbox outbox, WebhookSender sender, MerchantRepository merchants,
                             MerchantService merchantService, GatewayProperties props, Clock clock,
                             GatewayMetrics metrics, WebhookTargets targets, MerchantNotices notices) {
        this.targets = targets;
        this.notices = notices;
        this.metrics = metrics;
        this.outbox = outbox;
        this.sender = sender;
        this.merchants = merchants;
        this.merchantService = merchantService;
        this.config = props.webhooks();
        this.clock = clock;
    }

    /** First attempt right after commit, so merchants hear about results within milliseconds. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onEnqueued(WebhookEnqueued event) {
        workers.execute(() -> {
            Instant now = clock.instant();
            if (outbox.claim(event.deliveryId(), now, now.plus(config.lease()))) {
                deliver(event.deliveryId());
            }
        });
    }

    /** Retries and recovery. Safe to run on every instance concurrently (rows are claimed with SKIP LOCKED). */
    @Scheduled(fixedDelayString = "${gateway.webhooks.poll-interval:5s}", initialDelayString = "10s")
    public void pollScheduled() {
        dispatchDue();
    }

    /** Claims and delivers all due webhooks; returns how many were attempted. */
    public int dispatchDue() {
        Instant now = clock.instant();
        List<UUID> claimed = outbox.claimDue(now, now.plus(config.lease()), config.batchSize());
        List<Future<?>> running = new ArrayList<>(claimed.size());
        for (UUID id : claimed) {
            running.add(workers.submit(() -> deliver(id)));
        }
        for (Future<?> f : running) {
            try {
                f.get();
            } catch (Exception e) {
                log.warn("Webhook worker failed", e);
            }
        }
        return claimed.size();
    }

    /** Refuses a replay that has nowhere to go. */
    public void requireTarget(UUID id) {
        if (outbox.target(id).url() == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Set a webhook URL first");
        }
    }

    /** Delivers a delivery this worker has already claimed. */
    void deliver(UUID id) {
        WebhookDelivery queued = outbox.find(id).orElse(null);
        if (queued == null || queued.status() != WebhookDelivery.Status.PENDING) {
            return;
        }
        WebhookOutbox.Target target = outbox.target(id);
        if (target.url() == null) {
            outbox.markSkipped(id);
            return;
        }
        if (!target.url().equals(queued.targetUrl())) {
            outbox.setTarget(id, target.url());
        }
        WebhookDelivery d = queued.to(target.url());
        Merchant merchant = merchants.findById(d.merchantId()).orElseThrow();
        String secret = merchantService.webhookSecret(merchant);
        String refused = targets.problem(d.targetUrl(), target.environment() == ApiEnvironment.LIVE);
        long started = System.nanoTime();
        WebhookSender.Result result = secret == null
                ? new WebhookSender.Result(false, null, "Merchant has no webhook secret")
                : refused != null ? new WebhookSender.Result(false, null, refused)
                : sender.send(d, secret);
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        Instant now = clock.instant();
        if (result.delivered()) {
            metrics.webhookAttempt("delivered", took);
            outbox.markDelivered(id, result.statusCode(), now);
            log.info("Webhook {} {} delivered to {} (HTTP {})", d.eventType(), id, d.targetUrl(), result.statusCode());
            return;
        }
        int attemptNumber = d.attempts() + 1;
        List<Duration> schedule = config.retrySchedule();
        Instant next = attemptNumber <= schedule.size() ? now.plus(schedule.get(attemptNumber - 1)) : null;
        outbox.markFailed(id, result.statusCode(), result.error(), next, now);
        metrics.webhookAttempt(next == null ? "dead" : "retry", took);
        if (next == null) {
            log.warn("Webhook {} {} to {} is DEAD after {} attempts: {}", d.eventType(), id, d.targetUrl(),
                    attemptNumber, result.error());
            if (d.paymentId() != null) { // a test event's result is on the sender's screen
                notices.webhooksFailing(merchant, target.environment(), LocalDate.ofInstant(now, NOTICE_ZONE));
            }
        } else {
            log.info("Webhook {} {} attempt {} failed ({}); retrying at {}", d.eventType(), id, attemptNumber,
                    result.error(), next);
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdown();
    }
}
