package com.mobilemoney.gateway.payment;

import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settings.PlatformSettings;
import com.mobilemoney.gateway.common.crypto.Hashing;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.metrics.GatewayMetrics;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.WebhookTargets;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.card.HostedPayment;
import com.mobilemoney.gateway.provider.card.HostedPaymentRequest;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * Creates card payments. A card needs a page for the payer, so they are started from a checkout session only,
 * never from {@code POST /api/v1/payments}: the session calls {@link #prepare} inside its transaction and
 * {@link #initiate} once that has committed, as it does for mobile money with {@link PaymentService}.
 *
 * <p>Once created, a card payment is an ordinary payment: {@link PaymentStatusService} applies the processor's
 * results, reconciliation re-checks and expires it, and its webhooks and lookups are the same.
 *
 * <p><b>LIVE card payments</b> need a real card processor with LIVE keys (Flutterwave, its live secret key and
 * webhook hash); without one {@link #requireAvailable} refuses them with {@code CARD_PAYMENTS_TEST_ONLY}. TEST card
 * payments use the mock when it is on, else the processor's test keys.
 */
@Service
public class CardPaymentService {

    private static final Logger log = LoggerFactory.getLogger(CardPaymentService.class);

    /** What the payer and the merchant are told when the processor gave us no page. The cause is logged. */
    static final String COULD_NOT_START = "The card payment could not be started";

    /** @param returnUrl where the processor sends the payer's browser afterwards: the session's own page */
    public record Command(long amount, String currency, String merchantReference, String description,
                          String callbackUrl, UUID checkoutSessionId, String returnUrl) {}

    /** A card payment saved as CREATED, for which no hosted page has been asked for yet. */
    public record Prepared(Payment payment, CardProcessorSelector.Selection selection, String merchantName,
                           String returnUrl) {}

    private final PaymentRepository payments;
    private final MerchantService merchants;
    private final CardProcessorSelector selector;
    private final PaymentStatusService status;
    private final PaymentEventRecorder events;
    private final TransactionTemplate tx;
    private final GatewayProperties props;
    private final Clock clock;
    private final GatewayMetrics metrics;
    private final PlatformSettings settings;

    private final WebhookTargets webhookTargets;

    public CardPaymentService(PaymentRepository payments, MerchantService merchants, CardProcessorSelector selector,
                              PaymentStatusService status, PaymentEventRecorder events, TransactionTemplate tx,
                              GatewayProperties props, Clock clock, GatewayMetrics metrics,
                              PlatformSettings settings,
                              WebhookTargets webhookTargets) {
        this.webhookTargets = webhookTargets;
        this.settings = settings;
        this.payments = payments;
        this.merchants = merchants;
        this.selector = selector;
        this.status = status;
        this.events = events;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * Whether a card payment could be started for this merchant with a key of this environment, and with which
     * processor. Throws the reason when it could not.
     */
    public CardProcessorSelector.Selection requireAvailable(Merchant merchant, ApiEnvironment environment) {
        CardProcessorSelector.Selection live = null;
        if (environment == ApiEnvironment.LIVE) {
            try {
                live = selector.select(environment);
            } catch (ApiException e) {
                if (e.code() == ErrorCode.PROVIDER_UNAVAILABLE || e.code() == ErrorCode.PROVIDER_NOT_CONFIGURED) {
                    // No card processor with LIVE keys on this gateway (yet).
                    throw new ApiException(ErrorCode.CARD_PAYMENTS_TEST_ONLY,
                            "Card payments are only available with TEST keys on this gateway");
                }
                throw e;
            }
        }
        if (!merchant.isCardsEnabled()) {
            throw new ApiException(ErrorCode.PAYMENT_METHOD_NOT_ENABLED,
                    "Card payments are not enabled for this account");
        }
        return live != null ? live : selector.select(environment);
    }

    /** As {@link #requireAvailable}, for callers that only want to know. */
    public boolean available(Merchant merchant, ApiEnvironment environment) {
        try {
            requireAvailable(merchant, environment);
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    /** The currency and the card amount limits, which are separate from the mobile money ones. */
    public void validateAmountAndCurrency(long amount, String currency, Merchant merchant) {
        if (!props.payments().currency().equals(currency)) {
            throw new ApiException(ErrorCode.UNSUPPORTED_CURRENCY,
                    "Only " + props.payments().currency() + " is supported");
        }
        AmountLimits limits = limits(merchant);
        if (!limits.allows(amount)) {
            throw new ApiException(ErrorCode.AMOUNT_LIMIT_EXCEEDED,
                    "A card payment must be between " + limits.min() + " and " + limits.max() + " " + currency);
        }
    }

    public AmountLimits limits(Merchant merchant) {
        return AmountLimits.of(settings.cardMinAmount(), settings.cardMaxAmount(), merchant.getCardMaxAmount());
    }

    /**
     * Validates and saves the payment as CREATED. Joins the caller's transaction; the processor must only be
     * asked for a page ({@link #initiate}) once that has committed. The caller's idempotency key and reference
     * never repeat (a session numbers its attempts), so there is no replay to look for.
     */
    public Prepared prepare(MerchantPrincipal principal, String idempotencyKey, Command cmd) {
        String key = PaymentService.validateIdempotencyKey(idempotencyKey);
        Merchant merchant = merchants.get(principal.merchantId());
        var selection = requireAvailable(merchant, principal.environment());
        String currency = cmd.currency() == null ? props.payments().currency() : cmd.currency().trim().toUpperCase();
        validateAmountAndCurrency(cmd.amount(), currency, merchant);
        String reference = cmd.merchantReference().trim();
        if (payments.findByMerchantIdAndMerchantReference(merchant.getId(), reference).isPresent()) {
            throw PaymentService.duplicateReference(reference);
        }
        String callbackUrl = webhookTargets.normalize("callbackUrl", cmd.callbackUrl(),
                principal.environment() == ApiEnvironment.LIVE);
        String description = cmd.description() == null ? null : cmd.description().trim();
        String requestHash = Hashing.sha256Hex(String.join("|", PaymentMethod.CARD.name(),
                String.valueOf(cmd.amount()), currency, reference, Objects.toString(description, ""),
                Objects.toString(callbackUrl, "")));

        Payment payment;
        try {
            payment = tx.execute(s -> {
                // Flush now: the audit event below is inserted via JDBC and references this row.
                Payment p = payments.saveAndFlush(Payment.createCard(new Payment.NewCardPayment(merchant.getId(),
                        // Every card payment is aggregated, whatever the merchant's mode (accounting design 10.2).
                        principal.environment(), AccountMode.AGGREGATOR, selection.adapter().code(),
                        selection.simulated(), cmd.amount(), currency, reference, key, requestHash, description,
                        callbackUrl, cmd.checkoutSessionId()), clock.instant()));
                events.stateChange(p.getId(), null, PaymentStatus.CREATED, Map.of("method",
                        PaymentMethod.CARD.name(), "processor", p.getProvider().name(), "simulated",
                        selection.simulated()));
                return p;
            });
        } catch (DataIntegrityViolationException race) {
            // A payment with this reference committed after the check above. The caller's transaction is
            // doomed by the failed insert, so refuse rather than look anything up in it.
            log.info("Card payment insert conflicted for merchant {}: {}", merchant.getCode(),
                    race.getMostSpecificCause().getMessage());
            throw PaymentService.duplicateReference(reference);
        }
        return new Prepared(payment, selection, merchant.getName(), cmd.returnUrl());
    }

    /**
     * Asks the processor for the hosted page (no transaction held) and records the result: PENDING with the
     * page's address, or FAILED when there is no page, since without one nobody can pay.
     */
    public Payment initiate(Prepared prepared) {
        Payment payment = prepared.payment();
        // Counted here, not in prepare: by now the payment's row has committed.
        metrics.paymentCreated(payment.getProvider(), payment.getEnvironment(), prepared.selection().simulated());
        HostedPaymentRequest request = new HostedPaymentRequest(payment.getId(), payment.getProviderRef(),
                payment.getAmount(), payment.getCurrency(), payment.getDescription(), prepared.merchantName(),
                prepared.returnUrl(), notificationUrl(payment));
        try {
            HostedPayment page = prepared.selection().adapter()
                    .createHostedPayment(request, prepared.selection().credentials());
            if (page == null || !isWebUrl(page.redirectUrl())) {
                throw ProviderException.rejected("NO_PAGE", "The processor returned no usable page address");
            }
            recordCall(payment.getId(), "accepted", page.rawStatus(), null);
            return status.applyHostedPage(payment.getId(), page);
        } catch (ProviderException e) {
            log.warn("Card processor {} gave no hosted page for payment {}: {}", payment.getProvider(),
                    payment.getId(), e.getMessage());
            recordCall(payment.getId(), e.kind().name().toLowerCase(), e.rawStatus(), e.getMessage());
            return status.applyNoHostedPage(payment.getId(), e.rawStatus(), COULD_NOT_START);
        } catch (RuntimeException e) {
            log.error("Unexpected error asking {} for a hosted page for payment {}", payment.getProvider(),
                    payment.getId(), e);
            recordCall(payment.getId(), "error", null, e.getClass().getSimpleName());
            return status.applyNoHostedPage(payment.getId(), "ERROR", COULD_NOT_START);
        }
    }

    private String notificationUrl(Payment payment) {
        String base = props.publicBaseUrl() == null ? "" : props.publicBaseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/callbacks/cards/" + payment.getProvider().name().toLowerCase();
    }

    private static boolean isWebUrl(String url) {
        if (url == null || url.length() > 2048) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void recordCall(UUID paymentId, String result, String rawStatus, String error) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("operation", "createHostedPayment");
        detail.put("result", result);
        if (rawStatus != null) detail.put("rawStatus", rawStatus);
        if (error != null) detail.put("error", error);
        events.record(paymentId, PaymentEventRecorder.Type.PROVIDER_CALL, detail);
    }
}
