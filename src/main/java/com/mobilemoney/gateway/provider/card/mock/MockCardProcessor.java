package com.mobilemoney.gateway.provider.card.mock;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.card.CardDetails;
import com.mobilemoney.gateway.provider.card.CardNotification;
import com.mobilemoney.gateway.provider.card.CardPaymentStatus;
import com.mobilemoney.gateway.provider.card.CardProcessor;
import com.mobilemoney.gateway.provider.card.HostedPayment;
import com.mobilemoney.gateway.provider.card.HostedPaymentRequest;
import com.mobilemoney.gateway.provider.card.InboundCardNotification;
import com.mobilemoney.gateway.provider.card.InboundNotification;

/**
 * In-memory simulator of a card processor's hosted checkout, for TEST-environment card payments. Enabled with
 * the mock mobile money provider ({@code gateway.providers.mock.enabled}); never in production.
 *
 * <p>It behaves like a real processor where it matters. {@link #createHostedPayment} returns a page of its own
 * ({@link MockCardPageController}); what the payer chooses there is final at once and answered by
 * {@link #checkStatus}; the payer's browser is sent back to the return URL; and the notification follows
 * separately, {@code providers.mock.completion-delay} later, once, twice or never. There are no card fields
 * anywhere: the tester picks an outcome, and the simulator reports one of two made-up cards.
 *
 * <p>State is lost on restart; unknown references report NOT_FOUND, which leaves a card payment waiting until
 * it expires.
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.mock.enabled", havingValue = "true")
public class MockCardProcessor implements CardProcessor {

    private static final Logger log = LoggerFactory.getLogger(MockCardProcessor.class);

    /** The header carrying the shared secret, as Flutterwave's {@code verif-hash} does. */
    public static final String SECRET_HEADER = "X-Mock-Card-Secret";

    /** What the payer does on the hosted page. */
    public enum Outcome {
        /** The card is charged: SUCCESSFUL. */
        APPROVE("successful"),
        /** The issuer declines the card: FAILED. */
        DECLINE("failed"),
        /** FAILED. */
        INSUFFICIENT_FUNDS("failed"),
        /** The payer fails 3-D Secure: FAILED. */
        FAIL_3DS("failed"),
        /** The processor charges the card a different amount than was asked for. The gateway must not accept it. */
        WRONG_AMOUNT("successful"),
        /** The payer leaves without paying. Nothing is recorded, so the page can still be paid on later. */
        ABANDON("cancelled");

        private final String redirectStatus;

        Outcome(String redirectStatus) {
            this.redirectStatus = redirectStatus;
        }
    }

    /** Which made-up card an approved or refused payment reports. */
    public enum TestCard {
        VISA("4242"),
        MASTERCARD("4444");

        private final CardDetails details;

        TestCard(String last4) {
            this.details = new CardDetails(name(), last4);
        }
    }

    /** How the notification is sent after the payer has chosen. */
    public enum Notify { ONCE, TWICE, NEVER }

    /** A hosted payment. {@code outcome} is null until the payer has chosen (ABANDON never sets it). */
    record Txn(String pageId, HostedPaymentRequest request, Outcome outcome, TestCard card) {
        Txn completed(Outcome o, TestCard c) {
            return new Txn(pageId, request, o, c);
        }
    }

    private final Map<String, Txn> byPage = new ConcurrentHashMap<>();
    private final Map<String, String> pageByReference = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("mock-card-processor").factory());
    private final ApplicationEventPublisher events;
    private final JsonMapper json;
    private final String pageBaseUrl;
    private final String secret;
    private final Duration delay;

    public MockCardProcessor(GatewayProperties props, ApplicationEventPublisher events, JsonMapper json) {
        this.events = events;
        this.json = json;
        String base = props.publicBaseUrl() == null ? "http://localhost:8080" : props.publicBaseUrl();
        this.pageBaseUrl = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base)
                + MockCardPageController.PATH + "/";
        this.secret = props.cardSettings().mockNotificationSecret();
        this.delay = props.providers().mock().completionDelay();
    }

    @Override
    public ProviderCode code() {
        return ProviderCode.MOCK;
    }

    @Override
    public HostedPayment createHostedPayment(HostedPaymentRequest request, ProviderCredentials credentials) {
        String pageId = Ids.randomToken(16);
        byPage.put(pageId, new Txn(pageId, request, null, null));
        pageByReference.put(request.reference(), pageId);
        log.info("[mock-card] hosted payment {} for {} {}", request.reference(), request.amount(),
                request.currency());
        return new HostedPayment(pageBaseUrl + pageId, "AWAITING_PAYER");
    }

    @Override
    public CardPaymentStatus checkStatus(String reference, ProviderCredentials credentials) {
        String pageId = pageByReference.get(reference);
        Txn txn = pageId == null ? null : byPage.get(pageId);
        if (txn == null) {
            return CardPaymentStatus.notFound();
        }
        if (txn.outcome() == null) {
            return CardPaymentStatus.pending("AWAITING_PAYER");
        }
        HostedPaymentRequest r = txn.request();
        CardDetails card = txn.card().details;
        return switch (txn.outcome()) {
            case APPROVE -> CardPaymentStatus.successful("SUCCESSFUL", transactionId(txn), r.amount(), r.currency(),
                    card);
            case WRONG_AMOUNT -> CardPaymentStatus.successful("SUCCESSFUL", transactionId(txn), r.amount() - 1,
                    r.currency(), card);
            case DECLINE -> CardPaymentStatus.failed("DECLINED", "The card was declined", card);
            case INSUFFICIENT_FUNDS -> CardPaymentStatus.failed("INSUFFICIENT_FUNDS",
                    "The card has insufficient funds", card);
            case FAIL_3DS -> CardPaymentStatus.failed("3DS_FAILED", "3-D Secure authentication failed", card);
            case ABANDON -> CardPaymentStatus.pending("AWAITING_PAYER");
        };
    }

    @Override
    public Optional<CardNotification> readNotification(InboundNotification inbound) {
        try {
            JsonNode node = inbound.body() == null || inbound.body().isBlank() ? null : json.readTree(inbound.body());
            String reference = node == null ? null : node.path("reference").asString(null);
            if (reference == null || reference.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new CardNotification(reference.trim(), node.path("status").asString(null),
                    node.path("id").asString(null)));
        } catch (JacksonException e) {
            return Optional.empty();
        }
    }

    @Override
    public boolean isAuthentic(InboundNotification inbound, ProviderCredentials credentials) {
        String given = inbound.header(SECRET_HEADER);
        return given != null && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8));
    }

    // --- the hosted page ---

    Optional<Txn> page(String pageId) {
        return Optional.ofNullable(byPage.get(pageId));
    }

    /**
     * The payer chooses on the hosted page. Returns where their browser goes next, or empty when the payment
     * was already completed (a hosted payment is paid or refused once).
     */
    Optional<String> complete(String pageId, Outcome outcome, TestCard card, Notify notify) {
        Txn before = byPage.get(pageId);
        if (before == null) {
            throw new IllegalArgumentException("No such hosted payment");
        }
        if (outcome != Outcome.ABANDON) {
            boolean[] completed = {false};
            byPage.computeIfPresent(pageId, (id, t) -> {
                if (t.outcome() != null) {
                    return t;
                }
                completed[0] = true;
                return t.completed(outcome, card);
            });
            if (!completed[0]) {
                return Optional.empty();
            }
            log.info("[mock-card] hosted payment {}: payer chose {} (notification {})", before.request().reference(),
                    outcome, notify);
            if (notify != Notify.NEVER) {
                scheduleNotification(pageId, delay);
            }
            if (notify == Notify.TWICE) {
                scheduleNotification(pageId, delay.multipliedBy(2));
            }
        }
        return Optional.of(returnUrl(before.request(), outcome));
    }

    /** Sends the payment's notification again, now: a duplicate, or a late one after {@link Notify#NEVER}. */
    boolean notifyNow(String pageId) {
        Txn txn = byPage.get(pageId);
        if (txn == null || txn.outcome() == null) {
            return false;
        }
        sendNotification(pageId);
        return true;
    }

    /** Back to the return URL with what a processor appends to it; none of it is proof of anything. */
    private static String returnUrl(HostedPaymentRequest r, Outcome outcome) {
        return r.returnUrl() + (r.returnUrl().contains("?") ? "&" : "?") + "status=" + outcome.redirectStatus
                + "&tx_ref=" + r.reference();
    }

    private void scheduleNotification(String pageId, Duration after) {
        scheduler.schedule(() -> sendNotification(pageId), after.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void sendNotification(String pageId) {
        Txn txn = byPage.get(pageId);
        if (txn == null || txn.outcome() == null) {
            return;
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("event", "payment.completed");
            body.put("reference", txn.request().reference());
            body.put("status", txn.outcome().redirectStatus);
            body.put("id", transactionId(txn));
            events.publishEvent(new InboundCardNotification(ProviderCode.MOCK,
                    new InboundNotification(Map.of(SECRET_HEADER.toLowerCase(), secret),
                            json.writeValueAsString(body))));
        } catch (RuntimeException e) {
            log.warn("[mock-card] notification for {} failed", txn.request().reference(), e);
        }
    }

    private static String transactionId(Txn txn) {
        return "MOCKCARD-" + txn.request().reference().substring(0, 8).toUpperCase();
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }
}
