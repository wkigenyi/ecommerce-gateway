package com.mobilemoney.gateway.provider.card;

import java.util.Optional;

import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;

/**
 * Adapter for one card processor's hosted checkout. It is the other way round from
 * {@link com.mobilemoney.gateway.provider.PaymentProvider}: the gateway asks for a page, sends the payer there,
 * and the processor says later how it went. The gateway never sees the card.
 *
 * <ol>
 *   <li>{@link #createHostedPayment}: a page for an amount and our reference.</li>
 *   <li>The payer pays (or doesn't) on that page and is sent back to the return URL.</li>
 *   <li>The processor notifies the gateway: {@link #readNotification}, then {@link #isAuthentic}.</li>
 *   <li>Neither the return nor the notification is believed: {@link #checkStatus} decides.</li>
 * </ol>
 *
 * <p>Implementations must be safe to call outside a DB transaction, must not log or keep request or response
 * bodies (they can carry card details), and must hand on nothing about a card except {@link CardDetails}.
 */
public interface CardProcessor {

    /** Which processor this is. Stored as the payment's {@code provider}. */
    ProviderCode code();

    /**
     * The gateway's own account with the processor, used for every card payment: card money is always aggregated
     * and no merchant brings its own account (docs/accounting-design.md 10.2). Empty when it is not configured.
     */
    default Optional<ProviderCredentials> platformCredentials() {
        return Optional.empty();
    }

    /** As {@link #platformCredentials()}, for payments of one environment (test and live keys differ). */
    default Optional<ProviderCredentials> platformCredentials(ApiEnvironment environment) {
        return platformCredentials();
    }

    /**
     * Gives money back to the payer, all or part of a successful charge ({@code processorTransactionId}). Returns
     * the processor's id for the refund. Processors without a refund API throw {@link UnsupportedOperationException}.
     *
     * @throws ProviderException when the processor refused or could not be asked; then nothing was refunded, or it
     *         is unknown (a timeout), and the processor's dashboard says which
     */
    default Refund refund(String processorTransactionId, long amount, String comment, ProviderCredentials credentials) {
        throw new UnsupportedOperationException(code() + " cannot refund through the gateway");
    }

    /** A refund the processor accepted. */
    record Refund(String refundId, String status) {}

    /**
     * Asks the processor for a hosted payment page.
     *
     * @throws ProviderException when there is no page to send the payer to, whatever the reason. Without a page
     *         nobody can pay, so either kind fails the payment at once
     */
    HostedPayment createHostedPayment(HostedPaymentRequest request, ProviderCredentials credentials);

    /**
     * The payment's current state at the processor, by the reference we created it with. May be called
     * repeatedly, long after the payment, and before the payer has done anything.
     *
     * @throws ProviderException when the processor could not be asked
     */
    CardPaymentStatus checkStatus(String reference, ProviderCredentials credentials);

    /**
     * Reads a notification just far enough to find the payment it is about. Nothing is believed yet. Empty when
     * it is not a payment notification this adapter understands.
     */
    Optional<CardNotification> readNotification(InboundNotification inbound);

    /**
     * Whether the notification really came from the processor, given the credentials of the account the payment
     * was made through (which are only known once {@link #readNotification} has named the payment). A processor
     * may sign the body or, like Flutterwave, echo a shared secret in a header. Compare in constant time.
     */
    boolean isAuthentic(InboundNotification inbound, ProviderCredentials credentials);
}
