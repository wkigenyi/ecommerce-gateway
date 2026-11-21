package com.mobilemoney.gateway.callback;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderNotification;

/**
 * Turns a provider callback into a {@link ProviderNotification}, off the request thread: the provider gets its
 * 200 immediately while we re-query the payment's status from the provider (callbacks are never trusted as-is).
 */
@Component
public class CallbackProcessor {

    private static final Logger log = LoggerFactory.getLogger(CallbackProcessor.class);

    private final PaymentRepository payments;
    private final ApplicationEventPublisher publisher;
    private final ExecutorService executor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("provider-callback-", 0).factory());

    public CallbackProcessor(PaymentRepository payments, ApplicationEventPublisher publisher) {
        this.payments = payments;
        this.publisher = publisher;
    }

    /**
     * Finds the payment a callback refers to. It must be a real (not simulated) payment on the same provider;
     * anything else is ignored, so a forged callback can at most trigger a harmless status re-check.
     */
    public Optional<Payment> find(ProviderCode provider, UUID paymentId, String providerRef) {
        Optional<Payment> p = paymentId != null
                ? payments.findById(paymentId)
                : providerRef != null ? payments.findByProviderAndProviderRef(provider, providerRef) : Optional.empty();
        return p.filter(x -> x.getProvider() == provider && !x.isSimulated());
    }

    /** Queues a status re-check for the payment. */
    public void submit(Payment payment, Map<String, Object> detail) {
        if (payment.getStatus().isTerminal()) {
            log.debug("Ignoring callback for payment {}: already {}", payment.getId(), payment.getStatus());
            return;
        }
        UUID id = payment.getId();
        executor.execute(() -> {
            try {
                publisher.publishEvent(new ProviderNotification(id, detail));
            } catch (RuntimeException e) {
                // Reconciliation will pick the payment up later.
                log.warn("Processing callback for payment {} failed: {}", id, e.getMessage());
            }
        });
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }
}
