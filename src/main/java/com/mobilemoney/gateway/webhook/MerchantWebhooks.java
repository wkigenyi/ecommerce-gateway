package com.mobilemoney.gateway.webhook;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.WebhookTargets;

/** A merchant's webhooks as a whole: whether they work, and sending again what was missed. */
@Service
public class MerchantWebhooks {

    /** How far back {@link #resendMissed} goes. */
    static final Duration RESEND_WINDOW = Duration.ofDays(7);

    /** UNTESTED: nothing has been sent to the current URL yet. FAILING: the latest event sent there failed. */
    public enum State { NOT_SET, UNTESTED, WORKING, FAILING }

    /**
     * @param liveProblem     why LIVE events cannot go to this URL (it is not https, or is internal), or null
     * @param lastDeliveredAt when the current URL last accepted an event
     * @param lastError       what went wrong, when FAILING
     * @param missed          payment events of the last 7 days that were given up on or had no URL
     */
    public record Check(String webhookUrl, State state, String liveProblem, Instant lastDeliveredAt, String lastError,
                        long missed) {}

    private final MerchantService merchants;
    private final WebhookOutbox outbox;
    private final WebhookTargets targets;
    private final Clock clock;

    public MerchantWebhooks(MerchantService merchants, WebhookOutbox outbox, WebhookTargets targets, Clock clock) {
        this.merchants = merchants;
        this.outbox = outbox;
        this.targets = targets;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Check check(UUID merchantId) {
        String url = merchants.get(merchantId).getWebhookUrl();
        long missed = outbox.countMissed(merchantId, since());
        if (url == null) {
            return new Check(null, State.NOT_SET, null, null, null, missed);
        }
        Optional<WebhookDelivery> latest = outbox.latestAttempted(merchantId, url);
        State state = latest.map(d -> d.status() == WebhookDelivery.Status.DELIVERED ? State.WORKING : State.FAILING)
                .orElse(State.UNTESTED);
        return new Check(url, state, targets.problem(url, true), outbox.lastDelivered(merchantId, url).orElse(null),
                state == State.FAILING ? latest.get().lastError() : null, missed);
    }

    /** Queues the missed payment events of the last 7 days again; returns how many. They go out within seconds. */
    @Transactional
    public int resendMissed(UUID merchantId) {
        Merchant m = merchants.get(merchantId);
        if (m.getWebhookUrl() == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Set a webhook URL first");
        }
        return outbox.requeueMissed(merchantId, since(), clock.instant());
    }

    private Instant since() {
        return clock.instant().minus(RESEND_WINDOW);
    }
}
