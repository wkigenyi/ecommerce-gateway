package com.mobilemoney.gateway.accounting.fineract;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link FineractBootstrap} shortly after start-up and again every {@code setup-retry-interval} until it
 * succeeds, then holds the resulting {@link FineractCatalog}. Payments never wait for this: until the catalog is
 * ready, accounting work simply stays queued.
 *
 * <p>Every instance runs it (no lock): it only creates what is missing, and Fineract's unique names and codes
 * turn a race between instances into a failed attempt that the next run resolves by finding the item.
 * Exported as {@code gateway.fineract.ready} (1 once set up).
 */
public class FineractSetup {

    private static final Logger log = LoggerFactory.getLogger(FineractSetup.class);
    private static final Duration WAIT_FOR_APPROVAL = Duration.ofHours(1);

    private final FineractBootstrap bootstrap;
    private final AtomicReference<FineractCatalog> catalog = new AtomicReference<>();
    private volatile String lastError;
    /** Set while Fineract holds a set-up request for a second approver: every new try would ask them again. */
    private volatile Instant heldUntil = Instant.MIN;

    public FineractSetup(FineractBootstrap bootstrap, MeterRegistry meters) {
        this.bootstrap = bootstrap;
        Gauge.builder("gateway.fineract.ready", catalog, c -> c.get() == null ? 0 : 1)
                .description("1 once the Fineract chart of accounts and products are set up")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${gateway.fineract.setup-retry-interval:60s}", initialDelayString = "2s")
    public void ensureSetUp() {
        if (catalog.get() != null || Instant.now().isBefore(heldUntil)) {
            return;
        }
        try {
            catalog.set(bootstrap.run());
            lastError = null;
            log.info("Fineract accounting set-up is ready");
        } catch (FineractBootstrap.ChartNotReady e) {
            // Waiting for a person, perhaps for days: log it when it changes, not on every retry.
            if (!e.getMessage().equals(lastError)) {
                log.warn("Fineract set-up is waiting for the chart of accounts: {}", e.getMessage());
            }
            lastError = e.getMessage();
        } catch (FineractBootstrap.SetupConflict e) {
            lastError = e.getMessage();
            log.error("Fineract set-up conflicts with existing configuration; fix it in Fineract: {}", e.getMessage());
        } catch (FineractException e) {
            if (e.held()) {
                heldUntil = Instant.now().plus(WAIT_FOR_APPROVAL);
            }
            lastError = e.getMessage() + (e.held() ? ". The gateway tries again within the hour" : "");
            log.warn("Fineract set-up failed, will retry: {}", lastError);
        } catch (RuntimeException e) {
            lastError = e.getMessage();
            log.warn("Fineract set-up failed, will retry: {}", e.getMessage());
        }
    }

    /**
     * Forgets the catalog after the connection changed, and runs set-up again at once in the background. Until
     * it succeeds, accounting work stays queued, as at start-up. Against the same books it only finds what is
     * already there.
     */
    public void reset() {
        catalog.set(null);
        lastError = null;
        heldUntil = Instant.MIN;
        Thread.ofVirtual().name("fineract-setup").start(this::ensureSetUp);
    }

    /** The catalog, once set-up has succeeded. */
    public Optional<FineractCatalog> catalog() {
        return Optional.ofNullable(catalog.get());
    }

    /** Why the last attempt failed, or null. */
    public String lastError() {
        return lastError;
    }
}
