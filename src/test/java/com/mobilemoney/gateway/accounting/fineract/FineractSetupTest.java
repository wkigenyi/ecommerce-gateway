package com.mobilemoney.gateway.accounting.fineract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

class FineractSetupTest {

    private final AtomicInteger runs = new AtomicInteger();

    private FineractSetup setup(FineractException failure) {
        return new FineractSetup(new FineractBootstrap(null, false) {
            @Override
            public FineractCatalog run() {
                runs.incrementAndGet();
                throw failure;
            }
        }, new SimpleMeterRegistry());
    }

    /** Every try would give the approver another request, so it does not try again each minute. */
    @Test
    void waitsWhenFineractHoldsTheSetUpForASecondApprover() {
        FineractSetup setup = setup(FineractException.held("held for a second approver", 200, ""));

        setup.ensureSetUp();
        setup.ensureSetUp();

        assertThat(runs).hasValue(1);
        assertThat(setup.lastError()).contains("second approver").contains("within the hour");
        // A changed connection starts afresh.
        setup.reset();
        await().untilAsserted(() -> assertThat(runs).hasValue(2));
    }

    @Test
    void keepsTryingAfterOtherFailures() {
        FineractSetup setup = setup(new FineractException("down", 503, ""));

        setup.ensureSetUp();
        setup.ensureSetUp();

        assertThat(runs).hasValue(2);
    }
}
