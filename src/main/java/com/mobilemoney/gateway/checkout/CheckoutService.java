package com.mobilemoney.gateway.checkout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.billing.MerchantBilling;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.settings.PlatformSettings;
import com.mobilemoney.gateway.common.crypto.Hashing;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.WebhookTargets;
import com.mobilemoney.gateway.merchant.WebhookUrls;
import com.mobilemoney.gateway.payment.CardPaymentService;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentMethod;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentService;
import com.mobilemoney.gateway.payment.PaymentStatusService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * Checkout sessions. The merchant creates one with its API key and gets a public link; whoever holds the link
 * can start the session's payments, by entering a phone number or by choosing to pay by card. Those are ordinary
 * payments made through {@link PaymentService} and {@link CardPaymentService}, so webhooks, lookups and
 * reconciliation treat them like any other.
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    /** How many taken attempt numbers one attempt will step past before giving up. */
    private static final int MAX_SKIPPED_REFERENCES = 20;

    /**
     * {@code paymentMethods} null: every method the merchant can take this amount by. {@code returnUrl} null:
     * the payer page offers no way back to the shop.
     */
    public record CreateCommand(long amount, String currency, String merchantReference, String description,
                                Integer expiresInSeconds, String callbackUrl, List<PaymentMethod> paymentMethods,
                                String returnUrl) {}

    /**
     * What the payer chose. {@code method} null means mobile money, which needs {@code msisdn};
     * {@code provider} is the optional network for it. A card takes neither.
     */
    public record PayCommand(PaymentMethod method, String msisdn, ProviderCode provider) {}

    /**
     * A session as it stands now.
     *
     * @param payment           the payment that paid it, else its latest payment; null before the first attempt
     * @param attemptsRemaining payments the payer may still start; 0 once the session takes no more
     */
    public record View(CheckoutSession session, CheckoutStatus status, Payment payment, String url,
                       int attemptsRemaining) {}

    /** {@code replayed} is true when an earlier request with the same Idempotency-Key is returned. */
    public record Created(View view, boolean replayed) {}

    /** What the payer may see: the session and the name of the merchant asking for the money. */
    public record PayerView(View view, String merchantName) {}

    private final CheckoutSessionRepository sessions;
    private final PaymentRepository payments;
    private final PaymentService paymentService;
    private final CardPaymentService cardPayments;
    private final PaymentStatusService paymentStatus;
    private final MerchantService merchants;
    private final MerchantBilling billing;
    private final TransactionTemplate tx;
    private final GatewayProperties props;
    private final GatewayProperties.Checkout config;
    private final Clock clock;
    /** Session expiry, attempts and the card status check: admins may change them while the gateway runs. */
    private final PlatformSettings settings;

    private final WebhookTargets webhookTargets;

    private final BookedPayments booked;

    private final PromptLimit promptLimit;

    public CheckoutService(CheckoutSessionRepository sessions, PaymentRepository payments,
                           PaymentService paymentService, CardPaymentService cardPayments,
                           PaymentStatusService paymentStatus, MerchantService merchants, MerchantBilling billing,
                           TransactionTemplate tx, GatewayProperties props, Clock clock, PlatformSettings settings,
                           WebhookTargets webhookTargets, BookedPayments booked, PromptLimit promptLimit) {
        this.promptLimit = promptLimit;
        this.booked = booked;
        this.webhookTargets = webhookTargets;
        this.settings = settings;
        this.sessions = sessions;
        this.payments = payments;
        this.paymentService = paymentService;
        this.cardPayments = cardPayments;
        this.paymentStatus = paymentStatus;
        this.merchants = merchants;
        this.billing = billing;
        this.tx = tx;
        this.props = props;
        // Defaults live in application.yml (gateway.checkout); there is no second copy here.
        this.config = Objects.requireNonNull(props.checkout(), "gateway.checkout is not configured");
        Objects.requireNonNull(config.publicBaseUrl(), "gateway.checkout.public-base-url is not configured");
        this.clock = clock;
    }

    // --- merchant side ---

    public Created create(MerchantPrincipal principal, String idempotencyKey, CreateCommand cmd) {
        String key = PaymentService.validateIdempotencyKey(idempotencyKey);
        Merchant merchant = merchants.get(principal.merchantId());
        String currency = cmd.currency() == null ? props.payments().currency() : cmd.currency().trim().toUpperCase();
        String reference = cmd.merchantReference().trim();
        String description = cmd.description() == null ? null : cmd.description().trim();
        String callbackUrl = webhookTargets.normalize("callbackUrl", cmd.callbackUrl(),
                principal.environment() == ApiEnvironment.LIVE);
        String returnUrl = normalizeReturnUrl(cmd.returnUrl());
        Duration expiry = cmd.expiresInSeconds() == null ? settings.checkoutDefaultExpiry()
                : Duration.ofSeconds(cmd.expiresInSeconds());
        List<PaymentMethod> asked = cmd.paymentMethods() == null ? null
                : cmd.paymentMethods().stream().distinct().sorted().toList();
        // A request without methods or a return URL hashes as it did before sessions had them.
        String requestHash = Hashing.sha256Hex(String.join("|", String.valueOf(cmd.amount()), currency, reference,
                Objects.toString(description, ""), Objects.toString(callbackUrl, ""),
                Objects.toString(cmd.expiresInSeconds(), ""))
                + (asked == null ? "" : "|methods=" + names(asked))
                + (returnUrl == null ? "" : "|return=" + returnUrl));

        // Same order as a payment: replay first, so a retry still answers when new sessions would be refused.
        Optional<CheckoutSession> existing = sessions.findByMerchantIdAndIdempotencyKey(merchant.getId(), key);
        if (existing.isPresent()) {
            return replay(existing.get(), requestHash);
        }
        // Refuse now what could never be paid, rather than at the payer's first attempt.
        if (booked.billingApplies(principal.environment())) {
            billing.blockedReason(merchant.getId()).ifPresent(reason -> {
                throw new ApiException(ErrorCode.BILLING_BLOCKED, "New " + principal.environment()
                        + " payments are blocked: " + reason
                        + ". Pay the amount due to lift the block.");
            });
        }
        List<PaymentMethod> offered = methodsFor(merchant, principal.environment(), asked, cmd.amount(), currency);
        Optional<CheckoutSession> sameReference =
                sessions.findByMerchantIdAndMerchantReference(merchant.getId(), reference);
        if (sameReference.isPresent()) {
            if (sameReference.get().getIdempotencyKey().equals(key)) {
                return replay(sameReference.get(), requestHash);
            }
            throw duplicateReference(reference);
        }

        Instant now = clock.instant();
        CheckoutSession session;
        try {
            session = tx.execute(s -> sessions.saveAndFlush(CheckoutSession.create(
                    new CheckoutSession.NewSession(merchant.getId(), principal.environment(), cmd.amount(), currency,
                            reference, key, requestHash, description, callbackUrl, now.plus(expiry), offered,
                            returnUrl), now)));
        } catch (DataIntegrityViolationException race) {
            // A concurrent request with the same key or reference won.
            log.info("Checkout session insert conflicted for merchant {}: {}", merchant.getCode(),
                    race.getMostSpecificCause().getMessage());
            return sessions.findByMerchantIdAndIdempotencyKey(merchant.getId(), key)
                    .map(s -> replay(s, requestHash))
                    .orElseThrow(() -> duplicateReference(reference));
        }
        log.info("Checkout session {} created for merchant {} ({}, {})", session.getId(), merchant.getCode(),
                principal.environment(), names(offered));
        return new Created(view(session), false);
    }

    /**
     * The methods a new session offers. Named methods must each be possible for this merchant, key and amount,
     * or the session is refused. With none named, the session offers every method that is; mobile money is
     * always one the merchant has, so with cards off this is the check it always was.
     */
    private List<PaymentMethod> methodsFor(Merchant merchant, ApiEnvironment environment, List<PaymentMethod> asked,
                                           long amount, String currency) {
        if (asked != null) {
            for (PaymentMethod method : asked) {
                try {
                    if (method == PaymentMethod.CARD) {
                        cardPayments.requireAvailable(merchant, environment);
                        cardPayments.validateAmountAndCurrency(amount, currency, merchant);
                    } else {
                        paymentService.validateAmountAndCurrency(amount, currency, merchant);
                    }
                } catch (ApiException e) {
                    throw e.code() == ErrorCode.PAYMENT_METHOD_NOT_ENABLED
                            || e.code() == ErrorCode.CARD_PAYMENTS_TEST_ONLY
                            ? ApiException.forField(e.code(), "paymentMethods", e.getMessage()) : e;
                }
            }
            return asked;
        }
        List<PaymentMethod> offered = new ArrayList<>();
        ApiException outOfRange = null;
        try {
            paymentService.validateAmountAndCurrency(amount, currency, merchant);
            offered.add(PaymentMethod.MOBILE_MONEY);
        } catch (ApiException e) {
            if (e.code() != ErrorCode.AMOUNT_LIMIT_EXCEEDED) {
                throw e;
            }
            outOfRange = e;
        }
        if (cardPayments.available(merchant, environment)) {
            try {
                cardPayments.validateAmountAndCurrency(amount, currency, merchant);
                offered.add(PaymentMethod.CARD);
            } catch (ApiException e) {
                if (e.code() != ErrorCode.AMOUNT_LIMIT_EXCEEDED) {
                    throw e;
                }
            }
        }
        if (offered.isEmpty()) {
            throw outOfRange;
        }
        return offered;
    }

    public View get(MerchantPrincipal principal, UUID id) {
        return view(sessions.findByIdAndMerchantIdAndEnvironment(id, principal.merchantId(),
                principal.environment()).orElseThrow(() -> ApiException.notFound("Checkout session")));
    }

    public View getByReference(MerchantPrincipal principal, String merchantReference) {
        return view(sessions.findByMerchantIdAndEnvironmentAndMerchantReference(principal.merchantId(),
                principal.environment(), merchantReference)
                .orElseThrow(() -> ApiException.notFound("Checkout session")));
    }

    /**
     * Closes the session to new attempts. A payment already waiting cannot be recalled from the payer's phone or
     * from the card page: it still finishes, and turns the session PAID if it succeeds. Cancelling again, or
     * cancelling an expired session, changes nothing; a PAID session is refused.
     */
    public View cancel(MerchantPrincipal principal, UUID id) {
        tx.executeWithoutResult(s -> {
            CheckoutSession session = sessions.findForUpdate(id, principal.merchantId(), principal.environment())
                    .orElseThrow(() -> ApiException.notFound("Checkout session"));
            Instant now = clock.instant();
            switch (session.status(latestPayment(session), now)) {
                case PAID -> throw new ApiException(ErrorCode.CHECKOUT_ALREADY_PAID,
                        "The checkout session is already paid and cannot be cancelled");
                case OPEN, PENDING -> {
                    session.cancel(now);
                    log.info("Checkout session {} cancelled", session.getId());
                }
                case CANCELLED, EXPIRED -> { }
            }
        });
        return get(principal, id);
    }

    // --- payer side: the token is the credential ---

    /**
     * What the payer page shows and polls. While a card payment waits, the payer is away on the processor's
     * page and nobody polls; once they are back the page does, and each poll (at most one per
     * {@code cards.return-check-interval}) has the processor asked how the payment went, so the result shows
     * even if the processor's notification is late or lost.
     */
    public PayerView payerView(String token) {
        CheckoutSession session = byToken(token).orElseThrow(CheckoutService::linkNotFound);
        if (checkCardPaymentOnReturn(session)) {
            // A result may have turned the session PAID: read it again.
            session = byToken(token).orElseThrow(CheckoutService::linkNotFound);
        }
        return new PayerView(view(session), merchants.get(session.getMerchantId()).getName());
    }

    /** Returns whether the processor was asked. */
    private boolean checkCardPaymentOnReturn(CheckoutSession session) {
        Payment latest = latestPayment(session);
        if (latest == null || latest.getMethod() != PaymentMethod.CARD || !CheckoutSession.inFlight(latest)) {
            return false;
        }
        Instant last = latest.getLastCheckedAt() != null ? latest.getLastCheckedAt() : latest.getCreatedAt();
        if (last.plus(settings.cardReturnCheckInterval()).isAfter(clock.instant())) {
            return false;
        }
        try {
            paymentStatus.refresh(latest.getId());
        } catch (RuntimeException e) {
            // The page still gets its answer; reconciliation re-checks the payment.
            log.warn("Checkout session {}: status check on the payer's return failed: {}", session.getId(),
                    e.toString());
        }
        return true;
    }

    /**
     * Starts the session's next payment: a prompt to the number the payer entered, or a card payment whose
     * hosted page the payer is then sent to. Refusals carry only what the payer may know: anything about the
     * merchant's account becomes CHECKOUT_UNAVAILABLE.
     */
    public PayerView pay(String token, PayCommand cmd) {
        if (!plausible(token)) {
            throw linkNotFound();
        }
        PaymentMethod method = cmd.method() == null ? PaymentMethod.MOBILE_MONEY : cmd.method();
        if (method == PaymentMethod.MOBILE_MONEY && (cmd.msisdn() == null || cmd.msisdn().isBlank())) {
            throw ApiException.invalidField("msisdn", "must not be blank");
        }
        // The payment is saved in the transaction that holds the session's row lock and counts the attempt, so
        // two requests can never both start one. The provider is called after it commits.
        Supplier<Payment> start = tx.execute(s -> {
            CheckoutSession session = sessions.findByTokenForUpdate(token).orElseThrow(CheckoutService::linkNotFound);
            Payment latest = latestPayment(session);
            switch (session.status(latest, clock.instant())) {
                case PAID -> throw new ApiException(ErrorCode.CHECKOUT_ALREADY_PAID,
                        "This payment has already been made.");
                case CANCELLED -> throw new ApiException(ErrorCode.CHECKOUT_CLOSED,
                        "This payment link was closed by the shop.");
                case EXPIRED -> throw new ApiException(ErrorCode.CHECKOUT_CLOSED, "This payment link has expired.");
                case PENDING -> throw pending(latest);
                case OPEN -> { }
            }
            if (!session.offers(method)) {
                throw new ApiException(ErrorCode.CHECKOUT_METHOD_NOT_OFFERED, method == PaymentMethod.CARD
                        ? "This payment link doesn't take cards." : "This payment link doesn't take mobile money.");
            }
            if (session.getAttempts() >= settings.checkoutMaxAttempts()) {
                throw new ApiException(ErrorCode.CHECKOUT_ATTEMPTS_EXCEEDED,
                        "Too many attempts on this payment link. Ask the shop for a new one.");
            }
            Merchant merchant = merchants.get(session.getMerchantId());
            if (!merchant.isActive()) {
                log.warn("Checkout session {}: attempt refused, merchant {} is suspended", session.getId(),
                        merchant.getCode());
                throw unavailable(method);
            }
            MerchantPrincipal principal = new MerchantPrincipal(merchant.getId(), merchant.getCode(),
                    merchant.getAccountMode(), session.getEnvironment(), null);
            String reference = nextPaymentReference(session);
            Payment payment;
            Supplier<Payment> initiate;
            try {
                if (method == PaymentMethod.CARD) {
                    CardPaymentService.Prepared p = cardPayments.prepare(principal,
                            session.nextPaymentIdempotencyKey(), new CardPaymentService.Command(session.getAmount(),
                                    session.getCurrency(), reference, session.getDescription(),
                                    session.getCallbackUrl(), session.getId(), url(session)));
                    payment = p.payment();
                    initiate = () -> cardPayments.initiate(p);
                } else {
                    PaymentService.Prepared p = paymentService.prepare(principal,
                            session.nextPaymentIdempotencyKey(), new PaymentService.CreateCommand(
                                    session.getAmount(), session.getCurrency(), cmd.msisdn(), cmd.provider(),
                                    reference, session.getDescription(),
                                    session.getCallbackUrl(), session.getId()));
                    payment = p.payment();
                    promptLimit.check(payment);
                    initiate = () -> paymentService.initiate(p);
                }
            } catch (ApiException e) {
                throw forPayer(e, session, method);
            }
            session.recordAttempt(payment.getId(), clock.instant());
            return initiate;
        });
        start.get();
        return payerView(token);
    }

    /**
     * The payer gives up a card payment that is still waiting, to pay another way. The processor is asked first,
     * in case they did pay; otherwise the gateway stops waiting for the payment (EXPIRED) and the session takes
     * another attempt. The processor's page cannot be taken back: if the payer pays on it after all, that late
     * result still counts, as for any EXPIRED payment. A prompt on a phone cannot be given up this way.
     */
    public PayerView abandon(String token) {
        CheckoutSession session = byToken(token).orElseThrow(CheckoutService::linkNotFound);
        Payment latest = latestPayment(session);
        if (latest != null && CheckoutSession.inFlight(latest)) {
            if (latest.getMethod() != PaymentMethod.CARD) {
                throw pending(latest);
            }
            // Not under the session's lock: a payment's result takes the payment's lock and then the session's.
            Payment checked = paymentStatus.refresh(latest.getId());
            if (CheckoutSession.inFlight(checked)) {
                paymentStatus.expire(latest.getId(), "The payer gave up the card payment");
                log.info("Checkout session {}: the payer gave up card payment {}", session.getId(), latest.getId());
            }
            session = byToken(token).orElseThrow(CheckoutService::linkNotFound);
        }
        return new PayerView(view(session), merchants.get(session.getMerchantId()).getName());
    }

    /**
     * The next attempt's reference: the session's reference plus the attempt number, skipping any number whose
     * reference is already taken (by one of the merchant's direct payments, or by this session's own earlier
     * attempts once a number has been skipped). Without the skip, one direct payment named like an attempt would
     * leave the session unpayable. If every number in reach is taken, the last one is returned and refused.
     */
    private String nextPaymentReference(CheckoutSession session) {
        int first = session.getAttempts() + 1;
        int last = first + MAX_SKIPPED_REFERENCES;
        for (int n = first; n < last; n++) {
            String reference = session.paymentReference(n);
            if (payments.findByMerchantIdAndMerchantReference(session.getMerchantId(), reference).isEmpty()) {
                return reference;
            }
            log.info("Checkout session {}: payment reference {} is taken, skipping it", session.getId(), reference);
        }
        return session.paymentReference(last);
    }

    private static ApiException pending(Payment latest) {
        return new ApiException(ErrorCode.CHECKOUT_PAYMENT_PENDING,
                latest != null && latest.getMethod() == PaymentMethod.CARD
                        ? "A card payment is in progress. Finish it on the card page, or give it up to pay another "
                                + "way."
                        : "A payment is waiting for approval on the phone. Approve or decline it first.");
    }

    /** The payer's own mistakes pass through; the merchant's circumstances do not. */
    private static ApiException forPayer(ApiException e, CheckoutSession session, PaymentMethod method) {
        return switch (e.code()) {
            case INVALID_MSISDN, PROVIDER_NOT_DETECTED, VALIDATION_FAILED, CHECKOUT_NUMBER_LIMITED -> e;
            case PROVIDER_UNAVAILABLE, PROVIDER_NOT_CONFIGURED -> {
                log.warn("Checkout session {}: attempt refused: {} {}", session.getId(), e.code(), e.getMessage());
                yield method == PaymentMethod.CARD ? unavailable(method)
                        : new ApiException(ErrorCode.CHECKOUT_UNAVAILABLE,
                                "This shop can't take payments from this network right now. Try a number on "
                                        + "another network.");
            }
            default -> {
                log.warn("Checkout session {}: attempt refused: {} {}", session.getId(), e.code(), e.getMessage());
                yield unavailable(method);
            }
        };
    }

    private static ApiException unavailable(PaymentMethod method) {
        return new ApiException(ErrorCode.CHECKOUT_UNAVAILABLE, method == PaymentMethod.CARD
                ? "This shop can't take card payments right now."
                : "This shop can't take mobile money payments right now.");
    }

    private static ApiException linkNotFound() {
        return ApiException.notFound("Payment link");
    }

    /**
     * The payer page shows it as a link, so it must be a web page the browser can open: absolute http(s), no
     * credentials. Anything else (javascript:, data:, a relative path) is refused under the field.
     */
    private static String normalizeReturnUrl(String url) {
        try {
            return WebhookUrls.normalize(url);
        } catch (ApiException e) {
            throw ApiException.invalidField("returnUrl", "must be an absolute http(s) URL");
        }
    }

    private static ApiException duplicateReference(String reference) {
        return new ApiException(ErrorCode.DUPLICATE_REFERENCE,
                "A checkout session with merchantReference '" + reference + "' already exists");
    }

    private Created replay(CheckoutSession session, String requestHash) {
        if (!session.getRequestHash().equals(requestHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "Idempotency-Key was already used with a different request");
        }
        return new Created(view(session), true);
    }

    private Optional<CheckoutSession> byToken(String token) {
        return plausible(token) ? sessions.findByToken(token) : Optional.empty();
    }

    /** Anything longer than the column was never issued; don't ask the database. */
    private static boolean plausible(String token) {
        return token != null && !token.isBlank() && token.length() <= 64;
    }

    private Payment latestPayment(CheckoutSession session) {
        return session.getLatestPaymentId() == null ? null
                : payments.findById(session.getLatestPaymentId()).orElse(null);
    }

    private View view(CheckoutSession session) {
        Payment latest = latestPayment(session);
        CheckoutStatus status = session.status(latest, clock.instant());
        Payment shown = latest;
        if (session.getPaidPaymentId() != null && !session.getPaidPaymentId().equals(session.getLatestPaymentId())) {
            shown = payments.findById(session.getPaidPaymentId()).orElse(latest);
        }
        int remaining = status == CheckoutStatus.OPEN || status == CheckoutStatus.PENDING
                ? Math.max(0, settings.checkoutMaxAttempts() - session.getAttempts()) : 0;
        return new View(session, status, shown, url(session), remaining);
    }

    private String url(CheckoutSession session) {
        String base = config.publicBaseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/" + session.getToken();
    }

    private static String names(List<PaymentMethod> methods) {
        return methods.stream().map(PaymentMethod::name).collect(Collectors.joining(","));
    }
}
