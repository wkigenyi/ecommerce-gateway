package com.mobilemoney.gateway.merchant;

import java.time.LocalDate;

import org.springframework.stereotype.Service;

import com.mobilemoney.gateway.messaging.MessagingChannel;
import com.mobilemoney.gateway.messaging.Notifications;

/**
 * Tells a merchant, by email and SMS to its contact details, about its account, API keys and failing webhooks. Every message names
 * the environment (TEST or LIVE). It never holds a key, only the prefix the portal shows. Queued in the caller's
 * transaction, so a change that is rolled back sends nothing.
 */
@Service
public class MerchantNotices {

    private static final String UNEXPECTED = "If you did not expect this, revoke the key in your merchant portal and "
            + "contact us straight away.";

    private final Notifications notifications;

    MerchantNotices(Notifications notifications) {
        this.notifications = notifications;
    }

    void welcome(Merchant m, MerchantApiKey testKey) {
        send(m, "MERCHANT_WELCOME", "merchant-welcome:" + m.getId(),
                "Your merchant account is open in TEST mode",
                "Your merchant account (" + m.getCode() + ") is open in TEST mode. Payments are simulated and no real "
                        + "money moves.\n\nYour first API key is a TEST key. It starts with " + testKey.getKeyPrefix()
                        + ". For your security we never send a full key by email or SMS: get it from the person who "
                        + "opened your account, or create another TEST key in your merchant portal.\n\nLIVE keys, for "
                        + "real payments, become available once your account is approved for live payments. We will "
                        + "tell you when it is.",
                "Your merchant account " + m.getCode() + " is open in TEST mode: no real money moves. "
                        + "We will tell you when it is approved for LIVE payments.");
    }

    void approvedForLive(Merchant m) {
        send(m, "MERCHANT_LIVE", "merchant-live:" + m.getId(),
                "Your merchant account is approved for LIVE payments",
                "Your merchant account (" + m.getCode() + ") is approved for LIVE payments.\n\nTo take real payments, "
                        + "create a LIVE key in your merchant portal and use it in place of your TEST key. Payments "
                        + "made with a LIVE key move real money. Your TEST keys keep working, for test payments only.",
                "Your merchant account " + m.getCode() + " is approved for LIVE payments. Create a LIVE key in your "
                        + "merchant portal to take real money.");
    }

    void keyCreated(Merchant m, MerchantApiKey key) {
        String env = key.getEnvironment().name();
        send(m, "API_KEY_CREATED", "api-key-created:" + key.getId(),
                "A " + env + " API key was created",
                "A " + env + " API key was created for your merchant account (" + m.getCode() + "). It starts with "
                        + key.getKeyPrefix() + ".\n\n" + meaning(key) + "\n\n" + UNEXPECTED,
                env + " API key " + key.getKeyPrefix() + "... was created for " + m.getCode() + ". "
                        + (key.getEnvironment() == ApiEnvironment.LIVE ? "It takes real payments." : "No real money moves.")
                        + " Not expected? Revoke it in your portal and contact us.");
    }

    void keyRevoked(Merchant m, MerchantApiKey key) {
        String env = key.getEnvironment().name();
        send(m, "API_KEY_REVOKED", "api-key-revoked:" + key.getId(),
                "A " + env + " API key was revoked",
                "A " + env + " API key of your merchant account (" + m.getCode() + ") was revoked. It started with "
                        + key.getKeyPrefix() + ". Requests that use it are now refused.\n\nIf you did not expect this, "
                        + "contact us straight away.",
                env + " API key " + key.getKeyPrefix() + "... of " + m.getCode() + " was revoked and no longer works. "
                        + "Not expected? Contact us.");
    }

    /** A payment's webhook was given up on. At most once a day for each environment, however many failed. */
    public void webhooksFailing(Merchant m, ApiEnvironment environment, LocalDate day) {
        send(m, "WEBHOOK_FAILING", "webhook-failing:" + m.getId() + ":" + environment + ":" + day,
                "Your " + environment + " webhooks are failing",
                "We could not deliver a " + environment + " payment webhook for your merchant account (" + m.getCode()
                        + ") after several tries over many hours, so we have stopped trying. The payment itself is "
                        + "not affected, but your system may not know its result.\n\nThe Webhooks page of your merchant "
                        + "portal shows what went wrong. Once it is fixed, send a test webhook, then resend the missed "
                        + "ones from the same page.\n\nWe send this at most once a day, so others may have failed too.",
                environment + " webhooks for " + m.getCode() + " are failing. Your system may be missing payment "
                        + "results. See Webhooks in your merchant portal.");
    }

    private static String meaning(MerchantApiKey key) {
        return key.getEnvironment() == ApiEnvironment.LIVE ? "It takes real payments."
                : "It is for test payments: no real money moves.";
    }

    private void send(Merchant m, String purpose, String dedupeKey, String subject, String body, String sms) {
        notifications.queue(new Notifications.NewMessage(MessagingChannel.EMAIL, purpose, dedupeKey + ":EMAIL",
                m.getId(), null, m.getContactEmail(), subject, "Dear " + m.getName() + ",\n\n" + body + "\n"));
        notifications.queue(new Notifications.NewMessage(MessagingChannel.SMS, purpose, dedupeKey + ":SMS",
                m.getId(), null, m.getContactPhone(), null, sms));
    }
}
