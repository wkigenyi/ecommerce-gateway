package com.mobilemoney.gateway.settings;

import java.util.List;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The settings that stay in the environment, as the console may show them: read-only, and a secret only as set
 * or not set. A curated list rather than the whole environment, so nothing unexpected is ever shown.
 */
@Component
public class EnvironmentSettings {

    public enum Group { GATEWAY, PAYMENTS, PROVIDERS, ACCOUNTING, BILLING, PAYOUTS, SECURITY }

    /**
     * @param value  the value in force; always null for a secret
     * @param set    whether it has a value at all (for a secret, the only thing shown)
     * @param reason why it can't be changed from the console
     */
    public record Entry(Group group, String label, String envVar, boolean secret, String value, boolean set,
                        String reason) {}

    private record Item(Group group, String label, String envVar, String property, boolean secret, String reason) {}

    private static final String SECRET = "A secret: kept out of the database and the console.";
    private static final String CONNECTION = "Where the gateway connects or is reached; a wrong value takes it down.";
    private static final String ADMIN_CHECK = "A check on admins, so admins can't switch it off.";
    private static final String START_UP = "Read once at start-up; change it in the environment and restart.";

    private static final List<Item> ITEMS = List.of(
            new Item(Group.GATEWAY, "Gateway address", "PUBLIC_BASE_URL", "gateway.public-base-url", false,
                    CONNECTION),
            new Item(Group.GATEWAY, "Payer page address", "CHECKOUT_PUBLIC_BASE_URL",
                    "gateway.checkout.public-base-url", false, CONNECTION),
            new Item(Group.GATEWAY, "Database", "DB_URL", "spring.datasource.url", true, CONNECTION),
            new Item(Group.GATEWAY, "Database password", "DB_PASSWORD", "spring.datasource.password", true, SECRET),
            new Item(Group.GATEWAY, "Encryption key", "ENCRYPTION_KEY", "gateway.encryption-key", true, SECRET),
            new Item(Group.GATEWAY, "Reporting time zone", "DASHBOARD_ZONE", "gateway.dashboard.zone", false,
                    START_UP),

            new Item(Group.PAYMENTS, "Currency", null, "gateway.payments.currency", false, START_UP),
            new Item(Group.PAYMENTS, "Phone prompt timeout", "PAYMENT_PENDING_TIMEOUT",
                    "gateway.payments.pending-timeout", false, START_UP),
            new Item(Group.PAYMENTS, "First status re-check after", "PAYMENT_RECHECK_AFTER",
                    "gateway.payments.recheck-after", false, START_UP),
            new Item(Group.PAYMENTS, "Late results picked up for", "RECONCILIATION_LATE_RESULT_WINDOW",
                    "gateway.reconciliation.late-result-window", false, START_UP),

            new Item(Group.PROVIDERS, "Mock provider (TEST)", "MOCK_PROVIDER_ENABLED",
                    "gateway.providers.mock.enabled", false, START_UP),
            new Item(Group.PROVIDERS, "TEST cards through Flutterwave", "FLUTTERWAVE_FOR_TEST_PAYMENTS",
                    "gateway.providers.flutterwave.for-test-payments", false, START_UP),
            new Item(Group.PROVIDERS, "TEST payments through MTN's sandbox", "MTN_FOR_TEST_PAYMENTS",
                    "gateway.providers.mtn.for-test-payments", false, START_UP),
            new Item(Group.PROVIDERS, "TEST payments through Airtel's sandbox", "AIRTEL_FOR_TEST_PAYMENTS",
                    "gateway.providers.airtel.for-test-payments", false, START_UP),
            new Item(Group.PROVIDERS, "MTN", "MTN_ENABLED", "gateway.providers.mtn.enabled", false, START_UP),
            new Item(Group.PROVIDERS, "MTN address", "MTN_BASE_URL", "gateway.providers.mtn.base-url", false,
                    CONNECTION),
            new Item(Group.PROVIDERS, "MTN environment", "MTN_TARGET_ENVIRONMENT",
                    "gateway.providers.mtn.target-environment", false, START_UP),
            new Item(Group.PROVIDERS, "MTN subscription key", "MTN_SUBSCRIPTION_KEY",
                    "gateway.providers.mtn.subscription-key", true, SECRET),
            new Item(Group.PROVIDERS, "MTN API user", "MTN_API_USER", "gateway.providers.mtn.api-user", true, SECRET),
            new Item(Group.PROVIDERS, "MTN API key", "MTN_API_KEY", "gateway.providers.mtn.api-key", true, SECRET),
            new Item(Group.PROVIDERS, "Airtel", "AIRTEL_ENABLED", "gateway.providers.airtel.enabled", false,
                    START_UP),
            new Item(Group.PROVIDERS, "Airtel address", "AIRTEL_BASE_URL", "gateway.providers.airtel.base-url",
                    false, CONNECTION),
            new Item(Group.PROVIDERS, "Airtel client id", "AIRTEL_CLIENT_ID", "gateway.providers.airtel.client-id",
                    true, SECRET),
            new Item(Group.PROVIDERS, "Airtel client secret", "AIRTEL_CLIENT_SECRET",
                    "gateway.providers.airtel.client-secret", true, SECRET),
            new Item(Group.PROVIDERS, "Airtel callback key", "AIRTEL_CALLBACK_HASH_KEY",
                    "gateway.providers.airtel.callback-hash-key", true, SECRET),
            new Item(Group.PROVIDERS, "Mock card processor secret", "MOCK_CARD_NOTIFICATION_SECRET",
                    "gateway.cards.mock-notification-secret", true, SECRET),

            // The connection itself (address, tenant, user, password, timeouts) is under Settings > Fineract.
            new Item(Group.ACCOUNTING, "Fineract", "FINERACT_ENABLED", "gateway.fineract.enabled", false,
                    "Turning the books on or off decides what is booked from then on; payments made while off "
                            + "are never booked. Change it in the environment and restart."),
            new Item(Group.ACCOUNTING, "Fineract tenant time zone", "FINERACT_TENANT_ZONE",
                    "gateway.fineract.tenant-zone", false, "Must match the Fineract tenant's zone: bookings are "
                            + "dated in it, and changing it moves them across days. Change it with the tenant."),

            new Item(Group.BILLING, "VAT on fees (basis points)", "VAT_RATE_BPS", "gateway.billing.vat-rate-bps",
                    false, START_UP),
            new Item(Group.BILLING, "Invoice due after (days)", "INVOICE_DUE_DAYS", "gateway.billing.invoice-due-days",
                    false, START_UP),
            new Item(Group.BILLING, "Grace after due date (days)", "INVOICE_GRACE_DAYS",
                    "gateway.billing.grace-days", false, START_UP),
            new Item(Group.BILLING, "Default credit limit (UGX)", "BILLING_CREDIT_LIMIT",
                    "gateway.billing.credit-limit", false, START_UP),

            new Item(Group.PAYOUTS, "Default minimum payout (UGX)", "PAYOUT_MINIMUM",
                    "gateway.settlement.minimum-payout", false, START_UP),
            new Item(Group.PAYOUTS, "Default payout schedule", "PAYOUT_SCHEDULE",
                    "gateway.settlement.default-schedule", false, START_UP),
            new Item(Group.PAYOUTS, "Second admin approves payouts", "PAYOUT_SECOND_APPROVER",
                    "gateway.settlement.require-second-approver", false, ADMIN_CHECK),

            new Item(Group.SECURITY, "Rate limits", "RATE_LIMITS_ENABLED", "gateway.rate-limits.enabled", false,
                    ADMIN_CHECK),
            new Item(Group.SECURITY, "Trusted proxies", "TRUSTED_PROXIES", "server.tomcat.remoteip.internal-proxies",
                    false, CONNECTION),
            new Item(Group.SECURITY, "Payer API requests per minute per address", "RATE_LIMIT_PUBLIC_PER_MINUTE",
                    "gateway.rate-limits.public-per-minute", false, START_UP),
            new Item(Group.SECURITY, "Payments started per minute per address", "RATE_LIMIT_PUBLIC_PAY_PER_MINUTE",
                    "gateway.rate-limits.public-pay-per-minute", false, START_UP),
            new Item(Group.SECURITY, "Provider callbacks per minute per address", "RATE_LIMIT_CALLBACKS_PER_MINUTE",
                    "gateway.rate-limits.callbacks-per-minute", false, START_UP),
            new Item(Group.SECURITY, "Failed sign-ins before lock-out", "MAX_FAILED_LOGINS",
                    "gateway.security.max-failed-logins", false, ADMIN_CHECK),
            new Item(Group.SECURITY, "Lock-out lasts", "LOGIN_LOCKOUT_DURATION", "gateway.security.lockout-duration",
                    false, ADMIN_CHECK),
            new Item(Group.SECURITY, "First admin password", "ADMIN_PASSWORD", "gateway.bootstrap-admin.password",
                    true, SECRET),
            new Item(Group.SECURITY, "Web UI client token", "UI_CLIENT_TOKEN", "gateway.security.ui-client-token",
                    true, SECRET),
            new Item(Group.SECURITY, "Metrics scrape token", "METRICS_SCRAPE_TOKEN",
                    "gateway.security.metrics-scrape-token", true, SECRET));

    private final Environment environment;

    public EnvironmentSettings(Environment environment) {
        this.environment = environment;
    }

    public List<Entry> all() {
        return ITEMS.stream().map(this::entry).toList();
    }

    private Entry entry(Item item) {
        String raw;
        try {
            raw = environment.getProperty(item.property());
        } catch (RuntimeException e) {
            raw = null;
        }
        boolean set = raw != null && !raw.isBlank();
        return new Entry(item.group(), item.label(), item.envVar(), item.secret(),
                item.secret() || !set ? null : raw, set, item.reason());
    }
}
