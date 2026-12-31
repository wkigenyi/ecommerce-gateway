package com.mobilemoney.gateway.common.config;

import java.time.Duration;
import java.time.ZoneId;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(
        String publicBaseUrl,
        String encryptionKey,
        BootstrapAdmin bootstrapAdmin,
        Payments payments,
        Webhooks webhooks,
        Reconciliation reconciliation,
        Providers providers,
        Dashboard dashboard,
        RateLimits rateLimits,
        Security security,
        Fineract fineract,
        Billing billing,
        Settlement settlement,
        Checkout checkout,
        Cards cards) {

    /**
     * Card payments, started from a checkout session and paid on a card processor's hosted page.
     *
     * @param pendingTimeout         how long a card payment waits for the payer on the hosted page before it is
     *                               EXPIRED (mobile money uses {@code payments.pending-timeout})
     * @param minAmount              per-payment limits in UGX, separate from mobile money's; a merchant's
     *                               cardMaxAmount can only lower the max
     * @param returnCheckInterval    while a card payment waits, the payer page's polling makes the gateway ask the
     *                               processor for its status at most this often
     * @param mockNotificationSecret the shared secret the mock card processor puts on its notifications
     * @param holdbackDays           card money of the last this many days (today included) stays in the card
     *                               account; at least 1 (docs/accounting-design.md 10.7). Admins can set it per merchant
     * @param reserveBps             of the card money of the last {@code reserveDays}, this share (basis points) stays
     *                               as a reserve against chargebacks
     * @param reserveDays            how long the reserve is kept
     * @param chargebackFee          default chargeback fee (UGX) passed on to the merchant when a dispute is opened;
     *                               a placeholder for Flutterwave's, which is not published. Set per dispute
     */
    public record Cards(
            @DefaultValue("30m") Duration pendingTimeout,
            @DefaultValue("500") long minAmount,
            @DefaultValue("5000000") long maxAmount,
            @DefaultValue("10s") Duration returnCheckInterval,
            @DefaultValue("mock-card-notification-secret") String mockNotificationSecret,
            @DefaultValue("2") int holdbackDays,
            @DefaultValue("1000") int reserveBps,
            @DefaultValue("120") int reserveDays,
            @DefaultValue("0") long chargebackFee) {

        static final Cards DEFAULTS = new Cards(Duration.ofMinutes(30), 500, 5_000_000, Duration.ofSeconds(10),
                "mock-card-notification-secret", 2, 1000, 120, 0);
    }

    /** Card settings, with the defaults when none are configured. */
    public Cards cardSettings() {
        return cards != null ? cards : Cards.DEFAULTS;
    }

    /**
     * Checkout sessions: payments the payer finishes from a public link.
     *
     * @param publicBaseUrl where the payer page is served; a session's link is this plus {@code /<token>}. Its
     *                      only default is in application.yml ({@code CHECKOUT_PUBLIC_BASE_URL})
     * @param defaultExpiry how long a session takes new attempts when the merchant doesn't say
     * @param maxAttempts   payments one session may start
     * @param promptsPerNumber prompts that all sessions together may send to one phone number within
     *                      {@code promptsWindow}, not counting those that were approved
     */
    public record Checkout(
            String publicBaseUrl,
            @DefaultValue("15m") Duration defaultExpiry,
            @DefaultValue("5") int maxAttempts,
            @DefaultValue("5") int promptsPerNumber,
            @DefaultValue("1h") Duration promptsWindow) {}

    /** Reporting zone for the web UI: date filters and "today" totals use it. Timestamps are stored in UTC. */
    public record Dashboard(@DefaultValue("Africa/Kampala") ZoneId zone) {}

    /**
     * Request limits, per gateway instance (token buckets in memory): with N instances behind a load balancer
     * the effective limit is up to N times higher.
     */
    public record RateLimits(
            @DefaultValue("true") boolean enabled,
            /* Merchant API requests per minute per merchant (all of its keys together), unless the merchant has
               its own limit. */
            @DefaultValue("600") int merchantApiPerMinute,
            /* Provider callbacks per minute per client IP. Each callback triggers a status query to the provider. */
            @DefaultValue("300") int callbacksPerMinute,
            /* Public payer API (/api/public/**) requests per minute per client IP. The payer page polls it. */
            @DefaultValue("120") int publicPerMinute,
            /* Of those, payments started per minute per client IP. Each one sends a PIN prompt to a phone. */
            @DefaultValue("10") int publicPayPerMinute) {}

    public record Security(
            /* Failed logins (admin API or web UI) before a username is locked. */
            @DefaultValue("5") int maxFailedLogins,
            @DefaultValue("15m") Duration lockoutDuration,
            /* Optional bearer token for Prometheus to scrape /actuator/prometheus without admin credentials. */
            String metricsScrapeToken,
            /* Bearer token the web UI server (mobile-money-ui) sends on /api/ui/**. Unset keeps that API closed. */
            String uiClientToken) {}


    /**
     * Apache Fineract, the accounting source of record. Disabled by default; when enabled the gateway sets up its
     * chart of accounts, payment types, charges and savings products there (idempotently) at start-up.
     */
    public record Fineract(
            @DefaultValue("false") boolean enabled,
            /* API base, e.g. http://localhost:8090/fineract-provider/api/v1 */
            String baseUrl,
            @DefaultValue("default") String tenant,
            String username,
            String password,
            /* Must match the Fineract tenant time zone: transaction and activation dates are days in this zone. */
            @DefaultValue("Africa/Kampala") ZoneId tenantZone,
            @DefaultValue("5s") Duration connectTimeout,
            @DefaultValue("30s") Duration readTimeout,
            /* How often to retry the set-up while Fineract is unreachable or the set-up failed. */
            @DefaultValue("60s") Duration setupRetryInterval,
            /* How often queued merchant accounts are opened in Fineract. */
            @DefaultValue("15s") Duration accountPollInterval,
            /* How often queued accounting postings are sent to Fineract. */
            @DefaultValue("5s") Duration postingPollInterval,
            /* Create missing GL accounts: local development only. Elsewhere the accountant creates them. */
            @DefaultValue("false") boolean createGlAccounts) {}

    /**
     * Fees and tax. Each fee is {@code percentBps} of the gross amount (50 = 0.50%), rounded half up to whole
     * shillings, then raised to {@code minFee} and capped at {@code maxFee} (null = no cap), and never more than
     * the amount itself. Admins can override the plan per merchant. VAT is charged on the fee at
     * {@code vatRateBps} (0 = not VAT-registered, 1800 = 18%).
     */
    /**
     * @param card           the card fee, for every card payment whatever the merchant's mode (card money is always
     *                       aggregated, docs/accounting-design.md 10.2): deducted from the card money
     * @param invoiceDueDays days from issue (the 1st) to the due date
     * @param graceDays      days after the due date before an unpaid invoice blocks new LIVE payments
     * @param creditLimit    default for how much a DIRECT merchant may owe in fees (UGX) before new LIVE payments
     *                       are blocked; admins can set it per merchant, 0 = prepaid
     */
    public record Billing(
            @DefaultValue("0") int vatRateBps,
            FeeDefaults aggregator,
            FeeDefaults direct,
            FeeDefaults card,
            @DefaultValue("14") int invoiceDueDays,
            @DefaultValue("7") int graceDays,
            @DefaultValue("500000") long creditLimit) {}

    /**
     * Payouts to AGGREGATOR merchants.
     *
     * @param minimumPayout         default smallest payout (UGX); a merchant with less available waits
     * @param defaultSchedule       DAILY, WEEKLY or MONTHLY: how often a merchant is due a payout by default
     * @param requireSecondApprover a batch must be approved by another admin than the one who created it
     * @param requireStatement      a mobile money payment is paid out only once the provider's statement shows it
     *                              reached our wallet (docs/accounting-design.md section 6). Off until statements are
     *                              imported routinely, else payouts would wait for them
     * @param payoutFees            the fee per payout, by method, passed on to the merchant (deducted from what is sent);
     *                              placeholders until the bank's and the providers' charges are known
     */
    public record Settlement(
            @DefaultValue("50000") long minimumPayout,
            @DefaultValue("WEEKLY") String defaultSchedule,
            @DefaultValue("true") boolean requireSecondApprover,
            @DefaultValue("false") boolean requireStatement,
            PayoutFees payoutFees) {

        public long payoutFee(String method) {
            if (payoutFees == null) {
                return 0;
            }
            return switch (method) {
                case "BANK" -> payoutFees.bank();
                case "MTN_WALLET" -> payoutFees.mtnWallet();
                case "AIRTEL_WALLET" -> payoutFees.airtelWallet();
                default -> 0;
            };
        }
    }

    public record PayoutFees(@DefaultValue("0") long bank, @DefaultValue("0") long mtnWallet,
                             @DefaultValue("0") long airtelWallet) {}

    public record FeeDefaults(int percentBps, long minFee, Long maxFee) {}
    public record BootstrapAdmin(@DefaultValue("admin") String username, String password) {}

    public record Payments(
            @DefaultValue("15m") Duration pendingTimeout,
            @DefaultValue("2m") Duration recheckAfter,
            @DefaultValue("UGX") String currency,
            /* Per-transaction limits in UGX; merchant maxAmount can only lower the max. */
            @DefaultValue("500") long minAmount,
            @DefaultValue("5000000") long maxAmount) {}

    public record Webhooks(
            @DefaultValue("5s") Duration connectTimeout,
            @DefaultValue("10s") Duration readTimeout,
            /* Delay before each retry; after the last one the delivery is DEAD. */
            @DefaultValue({"1m", "5m", "30m", "2h", "6h", "12h"}) List<Duration> retrySchedule,
            /* How long a claimed delivery is reserved for one worker before another may retry it. */
            @DefaultValue("2m") Duration lease,
            @DefaultValue("5s") Duration pollInterval,
            @DefaultValue("50") int batchSize,
            /* Development only: lets webhooks go to internal addresses, and LIVE ones over plain http. */
            @DefaultValue("false") boolean allowLocalUrls) {}

    public record Reconciliation(
            /* How often the job looks for payments to re-check. */
            @DefaultValue("60s") Duration interval,
            @DefaultValue("100") int batchSize,
            /* Re-checks back off from payments.recheck-after, doubling up to this. */
            @DefaultValue("30m") Duration maxCheckInterval,
            /* EXPIRED payments keep being re-checked this long after creation, to catch late results. */
            @DefaultValue("48h") Duration lateResultWindow,
            /* Parallel provider status calls per run. */
            @DefaultValue("8") int concurrency) {}

    public record Providers(Mock mock, Mtn mtn, Airtel airtel, Flutterwave flutterwave,
                            MtnDisbursement mtnDisbursement) {}

    /**
     * MTN MoMo Disbursements, for payouts to MTN wallets sent by the gateway. A product of its own at MTN, with its
     * own subscription key and API user; the address, target environment and currency are MTN's
     * ({@code gateway.providers.mtn}). Off: MTN wallet payouts are paid by hand, as bank ones are.
     */
    public record MtnDisbursement(
            @DefaultValue("false") boolean enabled,
            String subscriptionKey,
            String apiUser,
            String apiKey) {}

    /**
     * Flutterwave's hosted checkout (v3 Standard) for card payments, with the platform's own Flutterwave account:
     * card money is always aggregated, so merchants bring no keys. TEST payments use the test keys and LIVE ones the
     * live keys, so one deployment can take both; a payment of an environment without keys is refused.
     *
     * @param testWebhookHash the secret hash set on the Flutterwave dashboard (Settings > Webhooks) for the test
     *                        account; Flutterwave sends it in {@code verif-hash}
     * @param customerEmail   Flutterwave requires a customer email; the checkout page does not ask the payer for one,
     *                        so the platform's is sent (a go-live input)
     * @param settlementSync  fetch settlements and chargebacks from Flutterwave every night (LIVE account)
     * @param forTestPayments send TEST card payments to Flutterwave's test account even when the mock is on, so that
     *                        only mobile money is simulated (for demonstrations)
     */
    public record Flutterwave(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("https://api.flutterwave.com") String baseUrl,
            String testSecretKey,
            String testWebhookHash,
            String liveSecretKey,
            String liveWebhookHash,
            String customerEmail,
            @DefaultValue("true") boolean settlementSync,
            @DefaultValue("false") boolean forTestPayments,
            @DefaultValue("5s") Duration connectTimeout,
            @DefaultValue("30s") Duration readTimeout) {}

    /** Simulator used for TEST-environment payments when enabled. See MockProvider for scripted numbers. */
    public record Mock(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("3s") Duration completionDelay) {}

    /**
     * @param forTestPayments send TEST payments to MTN's sandbox even when the mock is on; the gateway then starts only
     *                        with the sandbox's address and keys, and refuses LIVE MTN payments
     */
    public record Mtn(
            @DefaultValue("false") boolean enabled,
            String baseUrl,
            @DefaultValue("sandbox") String targetEnvironment,
            @DefaultValue("EUR") String currency,
            String subscriptionKey,
            String apiUser,
            String apiKey,
            @DefaultValue("false") boolean forTestPayments,
            @DefaultValue("5s") Duration connectTimeout,
            /* Generous: MTN can be slow, and a timeout on request-to-pay leaves the payment uncertain. */
            @DefaultValue("30s") Duration readTimeout) {}

    /** @param forTestPayments as for {@link Mtn}, with Airtel's UAT environment */
    public record Airtel(
            @DefaultValue("false") boolean enabled,
            String baseUrl,
            @DefaultValue("UG") String country,
            @DefaultValue("UGX") String currency,
            String clientId,
            String clientSecret,
            String callbackHashKey,
            @DefaultValue("false") boolean forTestPayments,
            @DefaultValue("5s") Duration connectTimeout,
            @DefaultValue("30s") Duration readTimeout) {}
}
