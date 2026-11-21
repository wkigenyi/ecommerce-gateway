package com.mobilemoney.gateway.provider.mock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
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

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.provider.PaymentProvider;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderNotification;
import com.mobilemoney.gateway.provider.ProviderRequest;
import com.mobilemoney.gateway.provider.ProviderResult;

/**
 * In-memory simulator for TEST-environment payments. The outcome is scripted by the last digit of the MSISDN:
 *
 * <table>
 *   <tr><th>Last digit</th><th>Behaviour</th></tr>
 *   <tr><td>1</td><td>customer declines: FAILED after the delay</td></tr>
 *   <tr><td>2</td><td>customer never responds: stays PENDING (until the gateway expires it)</td></tr>
 *   <tr><td>3</td><td>rejected at initiation (unknown payer): FAILED immediately</td></tr>
 *   <tr><td>4</td><td>initiation times out but the payment really succeeds, and no callback arrives:
 *       only a status check (reconciliation) discovers the success</td></tr>
 *   <tr><td>5</td><td>insufficient funds: FAILED after the delay</td></tr>
 *   <tr><td>other</td><td>customer approves: SUCCESSFUL after the delay</td></tr>
 * </table>
 *
 * State is lost on restart; unknown references report NOT_FOUND.
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.mock.enabled", havingValue = "true")
public class MockProvider implements PaymentProvider {

    private static final Logger log = LoggerFactory.getLogger(MockProvider.class);

    private record SimulatedTxn(ProviderResult finalResult, Instant completesAt) {}

    private final Map<String, SimulatedTxn> txns = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("mock-provider").factory());
    private final ApplicationEventPublisher events;
    private final Duration delay;
    private final Clock clock;

    public MockProvider(GatewayProperties props, ApplicationEventPublisher events, Clock clock) {
        this.events = events;
        this.delay = props.providers().mock().completionDelay();
        this.clock = clock;
    }

    @Override
    public ProviderCode code() {
        return ProviderCode.MOCK;
    }

    @Override
    public ProviderResult requestToPay(ProviderRequest req, ProviderCredentials credentials) {
        char last = req.msisdn().value().charAt(req.msisdn().value().length() - 1);
        Instant completesAt = clock.instant().plus(delay);
        log.info("[mock] request-to-pay {} {} {} from {} (script '{}')", req.providerRef(), req.amount(),
                req.currency(), req.msisdn(), last);
        switch (last) {
            case '1' -> store(req, ProviderResult.failed("REJECTED", "Customer declined the payment"), completesAt);
            case '2' -> txns.put(req.providerRef(), new SimulatedTxn(null, Instant.MAX));
            case '3' -> throw ProviderException.rejected("PAYER_NOT_FOUND",
                    "Mobile money account not found for this number");
            case '4' -> {
                // The provider receives the request and the customer pays, but we never see the response
                // or a callback.
                txns.put(req.providerRef(), new SimulatedTxn(successFor(req), completesAt));
                throw ProviderException.unavailable("Simulated timeout calling provider", null);
            }
            case '5' -> store(req, ProviderResult.failed("NOT_ENOUGH_FUNDS", "Insufficient balance"), completesAt);
            default -> store(req, successFor(req), completesAt);
        }
        return ProviderResult.pending("PENDING");
    }

    @Override
    public ProviderResult checkStatus(String providerRef, ProviderCredentials credentials) {
        SimulatedTxn txn = txns.get(providerRef);
        if (txn == null) {
            return ProviderResult.notFound();
        }
        if (txn.finalResult() == null || clock.instant().isBefore(txn.completesAt())) {
            return ProviderResult.pending("PENDING");
        }
        return txn.finalResult();
    }

    private void store(ProviderRequest req, ProviderResult result, Instant completesAt) {
        txns.put(req.providerRef(), new SimulatedTxn(result, completesAt));
        // Simulate the provider's callback once the customer has acted.
        scheduler.schedule(() -> {
            try {
                events.publishEvent(new ProviderNotification(req.paymentId()));
            } catch (RuntimeException e) {
                log.warn("[mock] callback for {} failed", req.providerRef(), e);
            }
        }, delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static ProviderResult successFor(ProviderRequest req) {
        return ProviderResult.successful("SUCCESSFUL", "MOCK-" + req.providerRef().substring(0, 8).toUpperCase());
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }
}
