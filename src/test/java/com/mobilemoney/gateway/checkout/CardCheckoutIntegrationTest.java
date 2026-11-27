package com.mobilemoney.gateway.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.reconciliation.ReconciliationService;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/**
 * Card payments on checkout sessions, end to end against the mock card processor: the payer chooses card, gets
 * the address of the processor's page, and what they do there is scripted by posting an outcome to that page
 * (APPROVE, DECLINE, INSUFFICIENT_FUNDS, FAIL_3DS, WRONG_AMOUNT, ABANDON). The processor's notification follows
 * separately; the gateway believes neither it nor the payer's return, only the status it then reads back.
 */
@ExtendWith(OutputCaptureExtension.class)
class CardCheckoutIntegrationTest extends IntegrationTest {

    private static final String MOCK_PAGE = "http://localhost:8080/mock/cards/pay/";
    private static final String SECRET_HEADER = "X-Mock-Card-Secret";
    private static final String SECRET = "mock-card-notification-secret";
    private static final String UI_TOKEN = "Bearer test-ui-token";

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ReconciliationService reconciliation;

    @Autowired
    UserService users;

    /** A merchant with cards enabled, and a TEST key. */
    TestMerchant merchant;

    /** The public API is limited per client address; each test is its own payer. */
    String payerIp;

    @BeforeEach
    void setUp() throws Exception {
        merchant = newMerchant("AGGREGATOR", "TEST", "http://localhost:9/hook");
        enableCards(merchant);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        payerIp = "10." + r.nextInt(1, 255) + "." + r.nextInt(1, 255) + "." + r.nextInt(1, 255);
    }

    // --- which methods a session offers ---

    @Test
    void aSessionOffersEveryMethodTheMerchantHas() throws Exception {
        // No paymentMethods: everything the merchant has enabled.
        JsonNode both = parse(createSession(merchant, "both", body(15000, "both"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.paymentMethods.length()").value(2))
                .andExpect(jsonPath("$.paymentMethods[0]").value("MOBILE_MONEY"))
                .andExpect(jsonPath("$.paymentMethods[1]").value("CARD"))
                .andReturn().getResponse().getContentAsString());
        mvc.perform(get("/api/v1/checkout-sessions/{id}", idOf(both)).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.paymentMethods[1]").value("CARD"));
        mvc.perform(get("/api/public/checkout/{token}", tokenOf(both)).with(payer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentMethods.length()").value(2))
                .andExpect(jsonPath("$.paymentMethods[0]").value("MOBILE_MONEY"))
                .andExpect(jsonPath("$.paymentMethods[1]").value("CARD"))
                .andExpect(jsonPath("$.redirectUrl").doesNotExist());

        // Named methods are what the session offers, in a fixed order, and no others.
        JsonNode cardOnly = newSession(merchant, body(1000, "card-only", "\"CARD\""));
        assertThat(methodsOf(cardOnly)).containsExactly("CARD");
        pay(tokenOf(cardOnly), "{\"msisdn\":\"0772123456\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CHECKOUT_METHOD_NOT_OFFERED"));

        JsonNode momoOnly = newSession(merchant, body(1000, "momo-only", "\"MOBILE_MONEY\""));
        assertThat(methodsOf(momoOnly)).containsExactly("MOBILE_MONEY");
        pay(tokenOf(momoOnly), "{\"method\":\"CARD\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CHECKOUT_METHOD_NOT_OFFERED"));
        assertThat(paymentCount(idOf(momoOnly))).isZero();

        assertThat(methodsOf(newSession(merchant, body(1000, "reversed", "\"CARD\", \"MOBILE_MONEY\", \"CARD\""))))
                .containsExactly("MOBILE_MONEY", "CARD");

        createSession(merchant, "none", body(1000, "none", ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.paymentMethods").exists());
        createSession(merchant, "cash", body(1000, "cash", "\"CASH\""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // The methods are part of the request: the same key with other methods is a different request.
        createSession(merchant, "both", body(15000, "both"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        createSession(merchant, "both", body(15000, "both", "\"CARD\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
    }

    // --- paying by card ---

    @Test
    void thePayerPaysByCard() throws Exception {
        JsonNode session = newSession(merchant, body(15000, "SO-CARD"));
        String id = idOf(session);
        String token = tokenOf(session);

        // Choosing card sends nothing about a card: the answer is where to send the payer.
        JsonNode started = parse(pay(token, "{\"method\":\"CARD\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.attemptsRemaining").value(4))
                .andExpect(jsonPath("$.attempt.status").value("PENDING"))
                .andExpect(jsonPath("$.attempt.method").value("CARD"))
                .andExpect(jsonPath("$.attempt.msisdn").doesNotExist())
                .andExpect(jsonPath("$.attempt.provider").doesNotExist())
                .andExpect(jsonPath("$.attempt.card").doesNotExist())
                .andReturn().getResponse().getContentAsString());
        String redirectUrl = started.at("/redirectUrl").asString();
        assertThat(redirectUrl).startsWith(MOCK_PAGE);

        // A payer who closed the tab gets the page's address again, and the merchant sees a pending card payment.
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.redirectUrl").value(redirectUrl));
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.payment.status").value("PENDING"))
                .andExpect(jsonPath("$.payment.method").value("CARD"))
                .andExpect(jsonPath("$.payment.provider").value("MOCK"))
                .andExpect(jsonPath("$.payment.msisdn").doesNotExist())
                .andExpect(jsonPath("$.payment.card").doesNotExist())
                .andExpect(jsonPath("$.payment.redirectUrl").doesNotExist());

        // The processor's page: the simulator's, with outcomes to pick and nowhere to type a card.
        String page = mvc.perform(get(pathOf(redirectUrl)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Approve", "Decline", "Insufficient funds", "3-D Secure", "Walk away")
                .contains("15,000").doesNotContain("<input");

        // The payer approves there and is sent back to the session's own page.
        String back = choose(redirectUrl, "APPROVE")
                .andExpect(status().isSeeOther())
                .andReturn().getResponse().getHeader("Location");
        assertThat(back).startsWith(session.at("/url").asString() + "?status=successful&tx_ref=");

        // The notification arrives separately; the gateway then asks the processor, and the session is PAID.
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        JsonNode payment = paid.at("/payment");
        String paymentId = payment.at("/id").asString();
        assertThat(payment.at("/status").asString()).isEqualTo("SUCCESSFUL");
        assertThat(payment.at("/method").asString()).isEqualTo("CARD");
        assertThat(payment.at("/card/brand").asString()).isEqualTo("VISA");
        assertThat(payment.at("/card/last4").asString()).isEqualTo("4242");
        assertThat(payment.at("/card").propertyNames()).containsExactlyInAnyOrder("brand", "last4");
        assertThat(payment.at("/msisdn").isMissingNode()).isTrue();
        assertThat(payment.at("/provider").asString()).isEqualTo("MOCK");
        assertThat(payment.at("/providerTransactionId").asString()).startsWith("MOCKCARD-");
        assertThat(payment.at("/merchantReference").asString()).isEqualTo("SO-CARD-1");
        assertThat(payment.at("/checkoutSessionId").asString()).isEqualTo(id);
        assertThat(payment.at("/amount").asLong()).isEqualTo(15000);
        assertThat(payment.at("/environment").asString()).isEqualTo("TEST");

        // It is an ordinary payment in lookups.
        mvc.perform(get("/api/v1/payments/{id}", paymentId).header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.method").value("CARD"))
                .andExpect(jsonPath("$.card.brand").value("VISA"))
                .andExpect(jsonPath("$.card.last4").value("4242"));
        mvc.perform(get("/api/v1/payments").param("merchantReference", "SO-CARD-1")
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(paymentId));

        // And in its webhook.
        JsonNode event = parse(jdbc.queryForObject(
                "select payload from webhook_outbox where payment_id = ?::uuid", String.class, paymentId));
        assertThat(event.at("/type").asString()).isEqualTo("payment.succeeded");
        assertThat(event.at("/data/method").asString()).isEqualTo("CARD");
        assertThat(event.at("/data/card/brand").asString()).isEqualTo("VISA");
        assertThat(event.at("/data/card/last4").asString()).isEqualTo("4242");
        assertThat(event.at("/data/msisdn").isMissingNode()).isTrue();
        assertThat(event.at("/data/checkoutSessionId").asString()).isEqualTo(id);

        // Notification first, then the status check that decided it.
        List<String> events = jdbc.queryForList(
                "select type from payment_events where payment_id = ?::uuid order by id", String.class, paymentId);
        assertThat(events).contains("CALLBACK_RECEIVED", "STATUS_CHECK");
        assertThat(events.indexOf("CALLBACK_RECEIVED")).isLessThan(events.lastIndexOf("STATUS_CHECK"));

        // The payer sees the card they paid with instead of a number, and cannot pay twice.
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.redirectUrl").doesNotExist())
                .andExpect(jsonPath("$.attempt.status").value("SUCCESSFUL"))
                .andExpect(jsonPath("$.attempt.method").value("CARD"))
                .andExpect(jsonPath("$.attempt.card.brand").value("VISA"))
                .andExpect(jsonPath("$.attempt.card.last4").value("4242"))
                .andExpect(jsonPath("$.attempt.msisdn").doesNotExist());
        pay(token, "{\"method\":\"CARD\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKOUT_ALREADY_PAID"));

        // The hosted page is spent.
        choose(redirectUrl, "APPROVE").andExpect(status().isConflict());
        assertThat(mvc.perform(get(pathOf(redirectUrl))).andReturn().getResponse().getContentAsString())
                .contains("already been completed");
    }

    @Test
    void aCardPaymentIsATestPaymentKeptOutOfTheBooks() throws Exception {
        JsonNode session = newSession(merchant, body(20000, "books"));
        String redirectUrl = startCard(tokenOf(session));
        choose(redirectUrl, "APPROVE").andExpect(status().isSeeOther());
        String paymentId = awaitSessionStatus(merchant, idOf(session), "PAID").at("/payment/id").asString();

        // Simulated and TEST, with the card fee fixed on it as it would be charged (5.5% of 20,000; no VAT yet),
        // but not booked: card money reaches the books in a later phase.
        assertThat(jdbc.queryForMap("select environment, simulated, method, provider, fee_amount, vat_amount, msisdn "
                + "from payments where id = ?::uuid", paymentId))
                .containsEntry("environment", "TEST").containsEntry("simulated", true)
                .containsEntry("method", "CARD").containsEntry("provider", "MOCK")
                .containsEntry("fee_amount", 1100L).containsEntry("vat_amount", 0L).containsEntry("msisdn", null);
        assertThat(jdbc.queryForObject("select count(*) from accounting_entries where payment_id = ?::uuid",
                Integer.class, paymentId)).isZero();
    }

    @Test
    void aDirectMerchantsCardPaymentsAreAggregated() throws Exception {
        // Card money is always aggregated, whatever the merchant's mode: the payment is AGGREGATOR, and the card
        // and settlement accounts are queued for it.
        TestMerchant direct = newMerchant("DIRECT", "TEST");
        enableCards(direct);
        JsonNode session = newSession(direct, body(1000, "direct-card"));
        assertThat(methodsOf(session)).containsExactly("MOBILE_MONEY", "CARD");
        choose(startCard(tokenOf(session)), "APPROVE").andExpect(status().isSeeOther());
        JsonNode paid = awaitSessionStatus(direct, idOf(session), "PAID");
        assertThat(paid.at("/payment/method").asString()).isEqualTo("CARD");
        assertThat(jdbc.queryForObject("select account_mode from payments where id = ?::uuid", String.class,
                paid.at("/payment/id").asString())).isEqualTo("AGGREGATOR");
        assertThat(jdbc.queryForList("select product from fineract_merchant_accounts where merchant_id = ?::uuid",
                String.class, direct.id()))
                .containsExactlyInAnyOrder("MERCHANT_BILLING", "MERCHANT_CARD", "MERCHANT_SETTLEMENT");
    }

    @Test
    void aMastercardIsReportedAsOne() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "mc"));
        String redirectUrl = startCard(tokenOf(session));
        mvc.perform(post(pathOf(redirectUrl)).param("outcome", "APPROVE").param("card", "MASTERCARD"))
                .andExpect(status().isSeeOther());
        JsonNode paid = awaitSessionStatus(merchant, idOf(session), "PAID");
        assertThat(paid.at("/payment/card/brand").asString()).isEqualTo("MASTERCARD");
        assertThat(paid.at("/payment/card/last4").asString()).isEqualTo("4444");
    }

    // --- refusals on the processor's page ---

    @Test
    void aDeclinedCardLetsThePayerPayByMobileMoney() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "declined"));
        String id = idOf(session);
        String token = tokenOf(session);

        String back = choose(startCard(token), "DECLINE")
                .andExpect(status().isSeeOther())
                .andReturn().getResponse().getHeader("Location");
        assertThat(back).contains("status=failed");
        JsonNode open = awaitSessionStatus(merchant, id, "OPEN");
        assertThat(open.at("/payment/status").asString()).isEqualTo("FAILED");
        assertThat(open.at("/payment/method").asString()).isEqualTo("CARD");
        assertThat(open.at("/payment/failureReason").asString()).isEqualTo("The card was declined");
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.attemptsRemaining").value(4))
                .andExpect(jsonPath("$.redirectUrl").doesNotExist())
                .andExpect(jsonPath("$.attempt.status").value("FAILED"))
                .andExpect(jsonPath("$.attempt.method").value("CARD"))
                .andExpect(jsonPath("$.attempt.card.last4").value("4242"))
                .andExpect(jsonPath("$.attempt.failureReason").value("The card was declined"));

        // The other method, from the same link. A body with no method is mobile money, as it always was.
        pay(token, "{\"msisdn\":\"0772123456\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.redirectUrl").doesNotExist())
                .andExpect(jsonPath("$.attempt.method").value("MOBILE_MONEY"))
                .andExpect(jsonPath("$.attempt.provider").value("MTN"))
                .andExpect(jsonPath("$.attempt.msisdn").value("256772***456"));
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        assertThat(paid.at("/attempts").asInt()).isEqualTo(2);
        assertThat(paid.at("/payment/method").asString()).isEqualTo("MOBILE_MONEY");
        assertThat(paid.at("/payment/merchantReference").asString()).isEqualTo("declined-2");
        assertThat(paid.at("/payment/msisdn").asString()).isEqualTo("256772123456");
        assertThat(paid.at("/payment/card").isMissingNode()).isTrue();

        // The declined card payment is still there as an ordinary payment, with its own webhook.
        mvc.perform(get("/api/v1/payments").param("merchantReference", "declined-1")
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.method").value("CARD"));
        assertThat(jdbc.queryForObject("select count(*) from webhook_outbox w join payments p on p.id = w.payment_id "
                + "where p.checkout_session_id = ?::uuid and w.event_type = 'payment.failed'", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    void aMobileMoneyFailureLetsThePayerPayByCard() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "momo-then-card"));
        String token = tokenOf(session);

        // Ends in 3: refused by the network at once.
        pay(token, "{\"method\":\"MOBILE_MONEY\",\"msisdn\":\"0772000003\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.attempt.method").value("MOBILE_MONEY"))
                .andExpect(jsonPath("$.attempt.status").value("FAILED"));
        choose(startCard(token), "APPROVE").andExpect(status().isSeeOther());
        JsonNode paid = awaitSessionStatus(merchant, idOf(session), "PAID");
        assertThat(paid.at("/payment/method").asString()).isEqualTo("CARD");
        assertThat(paid.at("/payment/merchantReference").asString()).isEqualTo("momo-then-card-2");
    }

    @Test
    void insufficientFundsAndFailed3dsFailThePayment() throws Exception {
        String[][] cases = {
                {"INSUFFICIENT_FUNDS", "The card has insufficient funds"},
                {"FAIL_3DS", "3-D Secure authentication failed"}};
        for (String[] c : cases) {
            JsonNode session = newSession(merchant, body(1000, "refused-" + c[0]));
            choose(startCard(tokenOf(session)), c[0]).andExpect(status().isSeeOther());
            JsonNode open = awaitSessionStatus(merchant, idOf(session), "OPEN");
            assertThat(open.at("/payment/status").asString()).isEqualTo("FAILED");
            assertThat(open.at("/payment/failureReason").asString()).isEqualTo(c[1]);
        }
    }

    @Test
    void aSuccessForAnotherAmountIsNotAccepted() throws Exception {
        JsonNode session = newSession(merchant, body(5000, "short-paid"));
        choose(startCard(tokenOf(session)), "WRONG_AMOUNT").andExpect(status().isSeeOther());
        JsonNode open = awaitSessionStatus(merchant, idOf(session), "OPEN");
        assertThat(open.at("/payment/status").asString()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("select provider_status from payments where id = ?::uuid", String.class,
                open.at("/payment/id").asString())).isEqualTo("AMOUNT_MISMATCH");
    }

    // --- walking away ---

    @Test
    void anAbandonedCardPaymentExpiresAfterTheCardTimeout() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "abandoned"));
        String id = idOf(session);
        String token = tokenOf(session);
        String redirectUrl = startCard(token);

        // The payer walks away: sent back, but nothing was paid and the processor says nothing.
        String back = choose(redirectUrl, "ABANDON")
                .andExpect(status().isSeeOther())
                .andReturn().getResponse().getHeader("Location");
        assertThat(back).contains("status=cancelled");
        String paymentId = parse(mvc.perform(get("/api/v1/checkout-sessions/{id}", id)
                        .header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString()).at("/payment/id").asString();

        // One payment waits at a time, by whatever method.
        pay(token, "{\"msisdn\":\"0772123456\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKOUT_PAYMENT_PENDING"));

        // A phone prompt would have expired after 15 minutes. A card page is given 30.
        backdate(paymentId, "16 minutes");
        reconciliation.runOnce();
        assertThat(statusOf(paymentId)).isEqualTo("PENDING");
        backdate(paymentId, "15 minutes");
        reconciliation.runOnce();
        assertThat(statusOf(paymentId)).isEqualTo("EXPIRED");

        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.redirectUrl").doesNotExist())
                .andExpect(jsonPath("$.attempt.status").value("EXPIRED"))
                .andExpect(jsonPath("$.attempt.method").value("CARD"));
        assertThat(jdbc.queryForObject("select event_type from webhook_outbox where payment_id = ?::uuid",
                String.class, paymentId)).isEqualTo("payment.expired");

        // A late notification: the payer goes back to the page after all and pays. EXPIRED is not the end.
        choose(redirectUrl, "APPROVE").andExpect(status().isSeeOther());
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        assertThat(paid.at("/payment/id").asString()).isEqualTo(paymentId);
        assertThat(paid.at("/payment/card/last4").asString()).isEqualTo("4242");
        assertThat(jdbc.queryForList("select event_type from webhook_outbox where payment_id = ?::uuid "
                + "order by created_at", String.class, paymentId))
                .containsExactly("payment.expired", "payment.succeeded");
    }

    @Test
    void thePayerGivesUpACardPaymentToPayAnotherWay() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "gave-up"));
        String id = idOf(session);
        String token = tokenOf(session);

        // Nothing to give up yet.
        abandon(token).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OPEN"));

        String redirectUrl = startCard(token);
        abandon(token)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.attemptsRemaining").value(4))
                .andExpect(jsonPath("$.redirectUrl").doesNotExist())
                .andExpect(jsonPath("$.attempt.method").value("CARD"))
                .andExpect(jsonPath("$.attempt.status").value("EXPIRED"));
        // Safe to repeat.
        abandon(token).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OPEN"));

        // Now mobile money. A prompt on a phone cannot be given up.
        pay(token, "{\"msisdn\":\"0772000002\"}").andExpect(status().isOk());
        abandon(token)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKOUT_PAYMENT_PENDING"));
        assertThat(paymentCount(id)).isEqualTo(2);

        // The card page was not taken back. Giving up a payment the payer did make finds it paid instead.
        JsonNode second = newSession(merchant, body(1000, "gave-up-paid"));
        String paidPage = startCard(tokenOf(second));
        mvc.perform(post(pathOf(paidPage)).param("outcome", "APPROVE").param("notify", "NEVER"))
                .andExpect(status().isSeeOther());
        abandon(tokenOf(second))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.attempt.status").value("SUCCESSFUL"));
        assertThat(redirectUrl).isNotEqualTo(paidPage);
    }

    @Test
    void givingUpDoesNotUseThePayersAllowanceForStartingPayments() throws Exception {
        String token = "AAAAAAAAAAAAAAAAAAAAAA";
        // Far more than the 10 payment starts a minute: none of these starts one.
        for (int i = 0; i < 15; i++) {
            abandon(token).andExpect(status().isNotFound());
        }
        pay(token, "{\"msisdn\":\"0772123456\"}")
                .andExpect(status().isNotFound())
                .andExpect(header().string("RateLimit-Limit", "10"));
    }

    // --- notifications ---

    @Test
    void aDuplicatedNotificationChangesNothing() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "twice"));
        String id = idOf(session);
        String redirectUrl = startCard(tokenOf(session));

        mvc.perform(post(pathOf(redirectUrl)).param("outcome", "APPROVE").param("notify", "TWICE"))
                .andExpect(status().isSeeOther());
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        String paymentId = paid.at("/payment/id").asString();
        String reference = referenceOf(paymentId);

        // The second one of the pair, a third on request, and a fourth over HTTP as a processor would send it.
        Thread.sleep(700);
        mvc.perform(post(pathOf(redirectUrl) + "/notify")).andExpect(status().isAccepted());
        notification(reference, "successful", SECRET).andExpect(status().isOk());
        Thread.sleep(300);

        assertThat(jdbc.queryForObject("select count(*) from payment_events where payment_id = ?::uuid "
                + "and type = 'STATE_CHANGE' and to_status = 'SUCCESSFUL'", Integer.class, paymentId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from webhook_outbox where payment_id = ?::uuid",
                Integer.class, paymentId)).isEqualTo(1);
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.attempts").value(1))
                .andExpect(jsonPath("$.payment.id").value(paymentId));
    }

    @Test
    void aLostNotificationIsMadeUpForWhenThePayerComesBack() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "lost"));
        String id = idOf(session);
        String token = tokenOf(session);
        String redirectUrl = startCard(token);

        // The payer pays, and the processor never tells the gateway.
        mvc.perform(post(pathOf(redirectUrl)).param("outcome", "APPROVE").param("notify", "NEVER"))
                .andExpect(status().isSeeOther());
        Thread.sleep(600);
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PENDING"));

        // Back on the payer page, its polling has the processor asked.
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                        .andExpect(jsonPath("$.status").value("PAID"))
                        .andExpect(jsonPath("$.attempt.card.last4").value("4242")));
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PAID"));
    }

    @Test
    void aNotificationIsOnlyAHintAndAForgedOneIsNotEvenThat() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "forged"));
        String id = idOf(session);
        String redirectUrl = startCard(tokenOf(session));
        String paymentId = paymentIdOf(merchant, id, redirectUrl);
        String reference = referenceOf(paymentId);

        // The payer has paid nothing. Someone who learnt the reference says they have.
        notification(reference, "successful", "not-the-secret").andExpect(status().isUnauthorized());
        mvc.perform(post("/callbacks/cards/mock").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reference\":\"" + reference + "\",\"status\":\"successful\"}"))
                .andExpect(status().isUnauthorized());
        Thread.sleep(300);
        assertThat(statusOf(paymentId)).isEqualTo("PENDING");
        assertThat(eventCount(paymentId, "CALLBACK_RECEIVED")).isZero();
        assertThat(eventCount(paymentId, "STATUS_CHECK")).isZero();

        // Even with the processor's secret, a notification that lies changes nothing: the processor is asked,
        // and it says the payer has not paid.
        notification(reference, "successful", SECRET).andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(eventCount(paymentId, "STATUS_CHECK")).isEqualTo(1));
        assertThat(statusOf(paymentId)).isEqualTo("PENDING");
        assertThat(eventCount(paymentId, "CALLBACK_RECEIVED")).isEqualTo(1);

        // Now the payer does pay, the processor's own notification is lost, and a genuine one says "failed".
        // What the processor answers decides, not what the notification claims.
        mvc.perform(post(pathOf(redirectUrl)).param("outcome", "APPROVE").param("notify", "NEVER"))
                .andExpect(status().isSeeOther());
        notification(reference, "successful", "not-the-secret").andExpect(status().isUnauthorized());
        Thread.sleep(300);
        assertThat(statusOf(paymentId)).isEqualTo("PENDING");
        notification(reference, "failed", SECRET).andExpect(status().isOk());
        assertThat(awaitSessionStatus(merchant, id, "PAID").at("/payment/status").asString())
                .isEqualTo("SUCCESSFUL");

        // What isn't a notification about a card payment of this processor is turned away or ignored.
        notification(UUID.randomUUID().toString(), "successful", SECRET).andExpect(status().isOk());
        mvc.perform(post("/callbacks/cards/mock").header(SECRET_HEADER, SECRET)
                        .contentType(MediaType.APPLICATION_JSON).content("not json"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/callbacks/cards/flutterwave").header(SECRET_HEADER, SECRET)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reference\":\"" + reference + "\"}"))
                .andExpect(status().isNotFound());
        // A mobile money payment is not a card payment, whatever names it.
        String momoRef = referenceOf(directPayment("0772000002"));
        notification(momoRef, "successful", SECRET).andExpect(status().isOk());
        Thread.sleep(200);
        assertThat(jdbc.queryForObject("select count(*) from payment_events e join payments p on p.id = e.payment_id "
                + "where p.provider_ref = ? and e.type = 'CALLBACK_RECEIVED'", Integer.class, momoRef)).isZero();
    }

    // --- who may take cards ---

    @Test
    void cardsAreRefusedForAMerchantWithoutThem() throws Exception {
        TestMerchant plain = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(get("/api/admin/merchants/{id}", plain.id()).with(admin()))
                .andExpect(jsonPath("$.cardsEnabled").value(false))
                .andExpect(jsonPath("$.cardMaxAmount").doesNotExist());

        // Asking for a method the merchant doesn't have is refused; not asking offers what it has.
        createSession(plain, "c1", body(1000, "c1", "\"MOBILE_MONEY\", \"CARD\""))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("PAYMENT_METHOD_NOT_ENABLED"))
                .andExpect(jsonPath("$.fields.paymentMethods").exists());
        JsonNode session = newSession(plain, body(1000, "c2"));
        assertThat(methodsOf(session)).containsExactly("MOBILE_MONEY");
        mvc.perform(get("/api/public/checkout/{token}", tokenOf(session)).with(payer()))
                .andExpect(jsonPath("$.paymentMethods.length()").value(1))
                .andExpect(jsonPath("$.paymentMethods[0]").value("MOBILE_MONEY"));
        pay(tokenOf(session), "{\"method\":\"CARD\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CHECKOUT_METHOD_NOT_OFFERED"));
        assertThat(paymentCount(idOf(session))).isZero();

        // Cards switched off after the session was made: the payer is only told the shop can't take cards now.
        JsonNode offered = newSession(merchant, body(1000, "switched-off"));
        assertThat(methodsOf(offered)).containsExactly("MOBILE_MONEY", "CARD");
        mvc.perform(patch("/api/admin/merchants/{id}", merchant.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cardsEnabled").value(false));
        pay(tokenOf(offered), "{\"method\":\"CARD\"}")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CHECKOUT_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value("This shop can't take card payments right now."));
        assertThat(paymentCount(idOf(offered))).isZero();
        // Mobile money still works there.
        pay(tokenOf(offered), "{\"msisdn\":\"0772123456\"}").andExpect(status().isOk());
    }

    @Test
    void cardsAreRefusedOnLiveKeys() throws Exception {
        String live = "Bearer " + issueApiKey(merchant.id(), "LIVE");

        // Asked for: refused. Not asked for: simply not offered, cards enabled or not.
        createSession(live, "l1", body(1000, "l1", "\"CARD\""))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("CARD_PAYMENTS_TEST_ONLY"))
                .andExpect(jsonPath("$.fields.paymentMethods").exists());
        JsonNode session = parse(createSession(live, "l2", body(1000, "l2"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.environment").value("LIVE"))
                .andReturn().getResponse().getContentAsString());
        assertThat(methodsOf(session)).containsExactly("MOBILE_MONEY");
        pay(tokenOf(session), "{\"method\":\"CARD\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CHECKOUT_METHOD_NOT_OFFERED"));

        // Should a LIVE session ever claim to offer cards, starting the payment is refused all the same...
        jdbc.update("update checkout_sessions set payment_methods = 'MOBILE_MONEY,CARD' where id = ?::uuid",
                idOf(session));
        pay(tokenOf(session), "{\"method\":\"CARD\"}")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CHECKOUT_UNAVAILABLE"));
        assertThat(paymentCount(idOf(session))).isZero();

        // ...the payment cannot be built...
        assertThatThrownBy(() -> Payment.createCard(new Payment.NewCardPayment(UUID.fromString(merchant.id()),
                ApiEnvironment.LIVE, AccountMode.AGGREGATOR, ProviderCode.MOCK, false, 1000, "UGX", "ref", "key",
                "hash", null, null, null), Instant.now())).isInstanceOf(IllegalStateException.class);

        // ...and the table would not hold it.
        JsonNode test = newSession(merchant, body(1000, "l3"));
        String paymentId = paymentIdOf(merchant, idOf(test), startCard(tokenOf(test)));
        assertThatThrownBy(() -> jdbc.update("update payments set environment = 'LIVE' where id = ?::uuid",
                paymentId)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_payments_card_test_only");
        assertThat(jdbc.queryForObject("select count(*) from payments where method = 'CARD' "
                + "and environment <> 'TEST'", Integer.class)).isZero();
    }

    @Test
    void paymentsRequestedDirectlyAreMobileMoneyOnly() throws Exception {
        // A card needs a page for the payer: there is no way to ask for one here.
        mvc.perform(post("/api/v1/payments").header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", "direct-card-1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"method\":\"CARD\",\"merchantReference\":\"direct-card-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.msisdn").exists());
        mvc.perform(post("/api/v1/payments").header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", "direct-card-2").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"method\":\"CARD\",\"msisdn\":\"0772123456\","
                                + "\"merchantReference\":\"direct-card-2\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.method").value("MOBILE_MONEY"))
                .andExpect(jsonPath("$.msisdn").value("256772123456"))
                .andExpect(jsonPath("$.provider").value("MTN"))
                .andExpect(jsonPath("$.card").doesNotExist());
        assertThat(jdbc.queryForObject("select count(*) from payments where merchant_id = ?::uuid "
                + "and method = 'CARD'", Integer.class, merchant.id())).isZero();
    }

    @Test
    void cardLimitsAreSeparateFromMobileMoneyLimits() throws Exception {
        mvc.perform(patch("/api/admin/merchants/{id}", merchant.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardMaxAmount\":10000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cardsEnabled").value(true))
                .andExpect(jsonPath("$.cardMaxAmount").value(10000))
                .andExpect(jsonPath("$.maxAmount").doesNotExist());

        // Over the card limit: the session takes mobile money only, and asking for card is refused.
        assertThat(methodsOf(newSession(merchant, body(15000, "over-card")))).containsExactly("MOBILE_MONEY");
        createSession(merchant, "oc", body(15000, "over-card-asked", "\"CARD\""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));
        assertThat(methodsOf(newSession(merchant, body(10000, "at-card-limit"))))
                .containsExactly("MOBILE_MONEY", "CARD");

        // Over the mobile money limit only: card is what is left.
        mvc.perform(patch("/api/admin/merchants/{id}", merchant.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"maxAmount\":5000}"))
                .andExpect(status().isOk());
        assertThat(methodsOf(newSession(merchant, body(8000, "over-momo")))).containsExactly("CARD");
        // Over both: refused, as a session that could never be paid always was.
        createSession(merchant, "ob", body(20000, "over-both"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));

        // 0 clears the card limit, as it does the mobile money one.
        mvc.perform(patch("/api/admin/merchants/{id}", merchant.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardMaxAmount\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cardMaxAmount").doesNotExist());
        assertThat(methodsOf(newSession(merchant, body(15000, "card-cleared")))).containsExactly("CARD");
    }

    @Test
    void theConsoleIsToldThePlatformsCardLimits() throws Exception {
        String adminUser = users.create("uid-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.ADMIN, null).getId().toString();
        mvc.perform(asUi(adminUser, get("/api/ui/admin/platform")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.maxAmount").value(5000000))
                .andExpect(jsonPath("$.cardMinAmount").value(500))
                .andExpect(jsonPath("$.cardMaxAmount").value(5000000))
                .andExpect(jsonPath("$.cardsAvailable").value(true));
        // The merchant's card settings are on the console's merchant API as on the admin API.
        mvc.perform(asUi(adminUser, patch("/api/ui/admin/merchants/{id}", merchant.id()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardMaxAmount\":200000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cardsEnabled").value(true))
                .andExpect(jsonPath("$.cardMaxAmount").value(200000));
        mvc.perform(asUi(adminUser, patch("/api/ui/admin/merchants/{id}", merchant.id()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardMaxAmount\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.cardMaxAmount").exists());
    }

    // --- what is kept and shown about a card ---

    @Test
    void nothingAboutACardButItsBrandAndLastFourIsKeptShownOrLogged(CapturedOutput output) throws Exception {
        String pan = "4111111111111111";
        String expiry = "11/39";
        List<String> seen = new ArrayList<>();

        JsonNode session = newSession(merchant, body(1000, "sensitive"));
        String id = idOf(session);
        String token = tokenOf(session);

        // A page that wrongly sends card details with the choice: they go nowhere.
        String started = pay(token, "{\"method\":\"CARD\",\"cardNumber\":\"" + pan + "\",\"cvv\":\"987\","
                + "\"expiry\":\"" + expiry + "\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        seen.add(started);
        String redirectUrl = parse(started).at("/redirectUrl").asString();
        String paymentId = paymentIdOf(merchant, id, redirectUrl);
        String reference = referenceOf(paymentId);

        // A real processor's notification carries card details. Ours is told to keep none of them.
        mvc.perform(post(pathOf(redirectUrl)).param("outcome", "APPROVE").param("notify", "NEVER"))
                .andExpect(status().isSeeOther());
        mvc.perform(post("/callbacks/cards/mock").header(SECRET_HEADER, SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reference\":\"" + reference + "\",\"status\":\"successful\",\"card\":{\"number\":\""
                                + pan + "\",\"cvv\":\"987\",\"expiry\":\"" + expiry + "\",\"last_4digits\":\"1111\"}}"))
                .andExpect(status().isOk());
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        // A forged one with the same contents is refused without a trace either.
        mvc.perform(post("/callbacks/cards/mock").header(SECRET_HEADER, "wrong")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reference\":\"" + reference + "\",\"card\":{\"number\":\"" + pan + "\"}}"))
                .andExpect(status().isUnauthorized());

        seen.add(paid.toString());
        seen.add(mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andReturn().getResponse().getContentAsString());
        seen.add(mvc.perform(get("/api/v1/payments/{id}", paymentId).header("Authorization", merchant.bearer()))
                .andReturn().getResponse().getContentAsString());
        seen.add(jdbc.queryForObject("select row_to_json(p)::text from payments p where id = ?::uuid", String.class,
                paymentId));
        seen.addAll(jdbc.queryForList("select coalesce(detail::text, '') from payment_events "
                + "where payment_id = ?::uuid", String.class, paymentId));
        seen.addAll(jdbc.queryForList("select payload from webhook_outbox where payment_id = ?::uuid", String.class,
                paymentId));
        seen.add(jdbc.queryForObject("select row_to_json(s)::text from checkout_sessions s where id = ?::uuid",
                String.class, id));

        // The console sees the brand and the last four digits too, and no phone number.
        String adminUser = users.create("uid-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.ADMIN, null).getId().toString();
        seen.add(mvc.perform(asUi(adminUser, get("/api/ui/admin/payments/{id}", paymentId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.method").value("CARD"))
                .andExpect(jsonPath("$.provider").value("MOCK"))
                .andExpect(jsonPath("$.card.brand").value("VISA"))
                .andExpect(jsonPath("$.card.last4").value("4242"))
                .andExpect(jsonPath("$.msisdn").doesNotExist())
                .andExpect(jsonPath("$.feeAmount").isNumber())
                .andExpect(jsonPath("$.accounting").doesNotExist())
                .andReturn().getResponse().getContentAsString());
        seen.add(mvc.perform(asUi(adminUser, get("/api/ui/admin/payments").param("q", paymentId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].method").value("CARD"))
                .andExpect(jsonPath("$.items[0].card.brand").value("VISA"))
                .andExpect(jsonPath("$.items[0].card.last4").value("4242"))
                .andExpect(jsonPath("$.items[0].msisdn").doesNotExist())
                .andReturn().getResponse().getContentAsString());

        assertThat(seen).hasSizeGreaterThan(8).allSatisfy(text ->
                assertThat(text).doesNotContain(pan).doesNotContain(expiry).doesNotContain("\"cvv\"")
                        .doesNotContain("cardNumber").doesNotContain("last_4digits"));
        assertThat(output.getAll()).doesNotContain(pan).doesNotContain(expiry).doesNotContain("cvv");
        // The card the processor reported, and only that.
        assertThat(jdbc.queryForMap("select card_brand, card_last4 from payments where id = ?::uuid", paymentId))
                .containsEntry("card_brand", "VISA").containsEntry("card_last4", "4242");
        // The column itself takes four digits and no more.
        assertThatThrownBy(() -> jdbc.update("update payments set card_last4 = '42424' where id = ?::uuid",
                paymentId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void publicCardAnswersShowOnlyWhatThePayerNeeds() throws Exception {
        JsonNode session = newSession(merchant, body(15000, "SECRET-CARD-REF"));
        String id = idOf(session);
        String token = tokenOf(session);
        String afterPay = pay(token, "{\"method\":\"CARD\"}").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String paymentId = paymentIdOf(merchant, id, parse(afterPay).at("/redirectUrl").asString());
        String reference = referenceOf(paymentId);

        JsonNode pending = parse(afterPay);
        assertThat(pending.propertyNames()).containsExactlyInAnyOrder("merchantName", "amount", "currency",
                "description", "status", "environment", "paymentMethods", "expiresAt", "attemptsRemaining",
                "redirectUrl", "attempt");
        assertThat(pending.at("/attempt").propertyNames()).containsExactlyInAnyOrder("status", "method");
        assertThat(afterPay).doesNotContain("SECRET-CARD-REF").doesNotContain(id).doesNotContain(paymentId)
                .doesNotContain(merchant.id()).doesNotContain(reference).doesNotContain("MOCK\"")
                .doesNotContain("mk_test");
    }

    // --- helpers ---

    private RequestPostProcessor payer() {
        return request -> {
            request.setRemoteAddr(payerIp);
            return request;
        };
    }

    private static MockHttpServletRequestBuilder asUi(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", UI_TOKEN).header("X-UI-User", userId);
    }

    private void enableCards(TestMerchant m) throws Exception {
        mvc.perform(patch("/api/admin/merchants/{id}", m.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cardsEnabled").value(true));
    }

    private ResultActions createSession(TestMerchant m, String idempotencyKey, String body) throws Exception {
        return createSession(m.bearer(), idempotencyKey, body);
    }

    private ResultActions createSession(String bearer, String idempotencyKey, String body) throws Exception {
        return mvc.perform(post("/api/v1/checkout-sessions")
                .header("Authorization", bearer)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private JsonNode newSession(TestMerchant m, String body) throws Exception {
        return parse(createSession(m, UUID.randomUUID().toString(), body)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions pay(String token, String body) throws Exception {
        return mvc.perform(post("/api/public/checkout/{token}/pay", token).with(payer())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions abandon(String token) throws Exception {
        return mvc.perform(post("/api/public/checkout/{token}/abandon", token).with(payer()));
    }

    /** The payer chooses card. Returns the address of the processor's page. */
    private String startCard(String token) throws Exception {
        String url = parse(pay(token, "{\"method\":\"CARD\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString()).at("/redirectUrl").asString();
        assertThat(url).startsWith(MOCK_PAGE);
        return url;
    }

    /** What the payer does on the processor's page. */
    private ResultActions choose(String redirectUrl, String outcome) throws Exception {
        return mvc.perform(post(pathOf(redirectUrl)).param("outcome", outcome));
    }

    /** A notification as the mock card processor would send it over HTTP. */
    private ResultActions notification(String reference, String claimedStatus, String secret) throws Exception {
        return mvc.perform(post("/callbacks/cards/mock").header(SECRET_HEADER, secret)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"event\":\"payment.completed\",\"reference\":\"" + reference + "\",\"status\":\""
                        + claimedStatus + "\"}"));
    }

    private static String pathOf(String redirectUrl) {
        return redirectUrl.substring("http://localhost:8080".length());
    }

    /** The session's latest payment. {@code redirectUrl} only says the payment has been started. */
    private String paymentIdOf(TestMerchant m, String sessionId, String redirectUrl) throws Exception {
        assertThat(redirectUrl).isNotBlank();
        return parse(mvc.perform(get("/api/v1/checkout-sessions/{id}", sessionId)
                        .header("Authorization", m.bearer()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).at("/payment/id").asString();
    }

    private String directPayment(String msisdn) throws Exception {
        return parse(mvc.perform(post("/api/v1/payments").header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"msisdn\":\"" + msisdn + "\",\"merchantReference\":\""
                                + uniqueCode("direct") + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
    }

    private String referenceOf(String paymentId) {
        return jdbc.queryForObject("select provider_ref from payments where id = ?::uuid", String.class, paymentId);
    }

    private String statusOf(String paymentId) {
        return jdbc.queryForObject("select status from payments where id = ?::uuid", String.class, paymentId);
    }

    private int eventCount(String paymentId, String type) {
        return jdbc.queryForObject("select count(*) from payment_events where payment_id = ?::uuid and type = ?",
                Integer.class, paymentId, type);
    }

    private void backdate(String paymentId, String by) {
        jdbc.update("update payments set created_at = created_at - cast(? as interval) where id = ?::uuid", by,
                paymentId);
    }

    private JsonNode awaitSessionStatus(TestMerchant m, String id, String expected) {
        JsonNode[] last = new JsonNode[1];
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            last[0] = parse(mvc.perform(get("/api/v1/checkout-sessions/{id}", id)
                            .header("Authorization", m.bearer()))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            assertThat(last[0].at("/status").asString()).isEqualTo(expected);
        });
        return last[0];
    }

    private int paymentCount(String sessionId) {
        return jdbc.queryForObject("select count(*) from payments where checkout_session_id = ?::uuid",
                Integer.class, sessionId);
    }

    private List<String> methodsOf(JsonNode session) {
        List<String> methods = new ArrayList<>();
        session.at("/paymentMethods").forEach(m -> methods.add(m.asString()));
        return methods;
    }

    private static String idOf(JsonNode session) {
        return session.at("/id").asString();
    }

    private static String tokenOf(JsonNode session) {
        String url = session.at("/url").asString();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private static String body(long amount, String reference) {
        return """
                {"amount": %d, "merchantReference": "%s", "description": "Order SO-0042"}
                """.formatted(amount, reference);
    }

    /** {@code methods} as the inside of a JSON array, e.g. {@code "CARD"}. */
    private static String body(long amount, String reference, String methods) {
        return """
                {"amount": %d, "merchantReference": "%s", "description": "Order SO-0042", "paymentMethods": [%s]}
                """.formatted(amount, reference, methods);
    }
}
