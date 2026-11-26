package com.mobilemoney.gateway.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.payment.PaymentStatusService;

/**
 * Checkout sessions end to end against the mock provider, whose outcome is scripted by the last digit of the
 * number the payer enters: 1 declines, 2 never answers, 3 is refused at once, 4 succeeds but only a status check
 * finds out, anything else approves.
 */
class CheckoutSessionIntegrationTest extends IntegrationTest {

    @Autowired
    PaymentStatusService statusService;

    @Autowired
    JdbcTemplate jdbc;

    TestMerchant merchant;

    /** The public API is limited per client address; each test is its own payer. */
    String payerIp;

    @BeforeEach
    void setUp() throws Exception {
        merchant = newMerchant("AGGREGATOR", "TEST");
        ThreadLocalRandom r = ThreadLocalRandom.current();
        payerIp = "10." + r.nextInt(1, 255) + "." + r.nextInt(1, 255) + "." + r.nextInt(1, 255);
    }

    // --- merchant API ---

    @Test
    void createsASessionWithAPublicLink() throws Exception {
        JsonNode created = parse(createSession(merchant, "key-1", body(15000, "SO-0042-QR1"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.amount").value(15000))
                .andExpect(jsonPath("$.currency").value("UGX"))
                .andExpect(jsonPath("$.merchantReference").value("SO-0042-QR1"))
                .andExpect(jsonPath("$.description").value("Order SO-0042"))
                .andExpect(jsonPath("$.environment").value("TEST"))
                .andExpect(jsonPath("$.attempts").value(0))
                .andExpect(jsonPath("$.attemptsRemaining").value(5))
                .andExpect(jsonPath("$.expiresAt").exists())
                .andExpect(jsonPath("$.createdAt").exists())
                .andExpect(jsonPath("$.payment").doesNotExist())
                .andReturn().getResponse().getContentAsString());
        String id = created.at("/id").asString();
        String url = created.at("/url").asString();

        // The link is the configured base plus a token of 128 random bits, and never the session id.
        assertThat(url).startsWith("http://localhost:3100/pay/");
        String token = tokenOf(created);
        assertThat(token).hasSize(22).matches("[A-Za-z0-9_-]+");
        assertThat(url).doesNotContain(id);

        // Default expiry: 15 minutes from creation.
        assertThat(Duration.between(java.time.Instant.parse(created.at("/createdAt").asString()),
                java.time.Instant.parse(created.at("/expiresAt").asString()))).isEqualTo(Duration.ofMinutes(15));

        // Lookups by id and by reference return the same session.
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.url").value(url));
        mvc.perform(get("/api/v1/checkout-sessions").param("merchantReference", "SO-0042-QR1")
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void retryWithTheSameKeyReplaysAndAReusedReferenceIsRefused() throws Exception {
        String body = body(2500, "order-idem");
        String first = idOf(parse(createSession(merchant, "same-key", body)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()));

        createSession(merchant, "same-key", body)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(first));

        // Same key, different request.
        createSession(merchant, "same-key", body(9999, "order-idem"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // New key, reused merchant reference.
        createSession(merchant, "other-key", body)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_REFERENCE"));

        assertThat(jdbc.queryForObject("select count(*) from checkout_sessions where merchant_id = ?::uuid",
                Integer.class, merchant.id())).isEqualTo(1);
    }

    @Test
    void validatesTheRequest() throws Exception {
        // The amount is checked now, so a session that could never be paid is refused.
        createSession(merchant, "v1", body(100, "too-small"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_LIMIT_EXCEEDED"));
        createSession(merchant, "v2", "{\"amount\":1000,\"currency\":\"KES\",\"merchantReference\":\"kes\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_CURRENCY"));
        createSession(merchant, "v3", "{\"amount\":1000,\"merchantReference\":\"short\",\"expiresInSeconds\":10}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.expiresInSeconds").exists());
        createSession(merchant, "v4", "{\"description\":\"nothing else\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.amount").exists())
                .andExpect(jsonPath("$.fields.merchantReference").exists());
        // No Idempotency-Key.
        mvc.perform(post("/api/v1/checkout-sessions").header("Authorization", merchant.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(body(1000, "no-key")))
                .andExpect(status().isBadRequest());
        // No API key.
        mvc.perform(post("/api/v1/checkout-sessions").header("Idempotency-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(body(1000, "no-auth")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aReturnUrlIsShownToTheMerchantAndThePayer() throws Exception {
        String withReturn = """
                {"amount": 15000, "merchantReference": "SO-RET", "returnUrl": " https://shop.example/orders/SO-RET "}
                """;
        JsonNode session = parse(createSession(merchant, "ret-1", withReturn)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.returnUrl").value("https://shop.example/orders/SO-RET"))
                .andReturn().getResponse().getContentAsString());
        mvc.perform(get("/api/public/checkout/{token}", tokenOf(session)).with(payer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returnUrl").value("https://shop.example/orders/SO-RET"));

        // Part of the request: the same key with another return URL is a different request.
        createSession(merchant, "ret-1", withReturn).andExpect(header().string("Idempotent-Replayed", "true"));
        createSession(merchant, "ret-1", withReturn.replace("SO-RET \"", "other \""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Without one, neither side has the field.
        JsonNode plain = newSession(merchant, body(15000, "SO-NORET"));
        assertThat(plain.has("returnUrl")).isFalse();
        mvc.perform(get("/api/public/checkout/{token}", tokenOf(plain)).with(payer()))
                .andExpect(jsonPath("$.returnUrl").doesNotExist());
    }

    @Test
    void aReturnUrlMustBeAWebPage() throws Exception {
        String[] refused = {"javascript:alert(1)", "data:text/html,hi", "/orders/1", "ftp://shop.example/x",
                "https://user:pw@shop.example/", "https://shop.example/" + "x".repeat(1024)};
        for (int i = 0; i < refused.length; i++) {
            createSession(merchant, "bad-ret-" + i, """
                    {"amount": 1000, "merchantReference": "bad-ret-%d", "returnUrl": "%s"}
                    """.formatted(i, refused[i]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.fields.returnUrl").exists());
        }
        assertThat(jdbc.queryForObject("select count(*) from checkout_sessions where merchant_id = ?::uuid",
                Integer.class, merchant.id())).isZero();
    }

    @Test
    void sessionsAreScopedToMerchantAndEnvironment() throws Exception {
        String id = idOf(newSession(merchant, body(1000, "scoped")));

        TestMerchant other = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", other.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/checkout-sessions/{id}/cancel", id).header("Authorization", other.bearer()))
                .andExpect(status().isNotFound());

        String liveKey = issueApiKey(merchant.id(), "LIVE");
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", "Bearer " + liveKey))
                .andExpect(status().isNotFound());
    }

    // --- the payer ---

    @Test
    void payerEntersTheirNumberAndPays() throws Exception {
        JsonNode session = newSession(merchant, body(15000, "SO-1"));
        String id = idOf(session);
        String token = tokenOf(session);

        // No credentials: the token is all the payer has.
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantName").value("Merchant " + merchant.code()))
                .andExpect(jsonPath("$.amount").value(15000))
                .andExpect(jsonPath("$.currency").value("UGX"))
                .andExpect(jsonPath("$.description").value("Order SO-0042"))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.environment").value("TEST"))
                .andExpect(jsonPath("$.attemptsRemaining").value(5))
                .andExpect(jsonPath("$.attempt").doesNotExist());

        pay(token, "0772123456")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.attemptsRemaining").value(4))
                .andExpect(jsonPath("$.attempt.status").value("PENDING"))
                .andExpect(jsonPath("$.attempt.provider").value("MTN"))
                .andExpect(jsonPath("$.attempt.msisdn").value("256772***456"));

        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        assertThat(paid.at("/attempts").asInt()).isEqualTo(1);
        assertThat(paid.at("/attemptsRemaining").asInt()).isZero();
        assertThat(paid.at("/paidAt").isMissingNode()).isFalse();

        // The session's payment is an ordinary payment: reference <session reference>-1, linked to the session.
        JsonNode payment = paid.at("/payment");
        assertThat(payment.at("/status").asString()).isEqualTo("SUCCESSFUL");
        assertThat(payment.at("/merchantReference").asString()).isEqualTo("SO-1-1");
        assertThat(payment.at("/checkoutSessionId").asString()).isEqualTo(id);
        assertThat(payment.at("/msisdn").asString()).isEqualTo("256772123456");
        assertThat(payment.at("/amount").asLong()).isEqualTo(15000);
        mvc.perform(get("/api/v1/payments/{id}", payment.at("/id").asString())
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checkoutSessionId").value(id));
        mvc.perform(get("/api/v1/payments").param("merchantReference", "SO-1-1")
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(payment.at("/id").asString()));

        // The payer sees the result, and cannot pay twice.
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.attempt.status").value("SUCCESSFUL"));
        pay(token, "0772123456")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKOUT_ALREADY_PAID"));

        // Nor can the merchant cancel what is paid.
        mvc.perform(post("/api/v1/checkout-sessions/{id}/cancel", id).header("Authorization", merchant.bearer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKOUT_ALREADY_PAID"));
    }

    @Test
    void webhooksOfSessionPaymentsCarryTheSessionId() throws Exception {
        TestMerchant withWebhook = newMerchant("AGGREGATOR", "TEST", "http://localhost:9/hook");
        JsonNode session = newSession(withWebhook, body(1000, "hooked"));
        pay(tokenOf(session), "0772123456").andExpect(status().isOk());
        JsonNode paid = awaitSessionStatus(withWebhook, idOf(session), "PAID");

        String payload = jdbc.queryForObject("select payload from webhook_outbox where payment_id = ?::uuid",
                String.class, paid.at("/payment/id").asString());
        JsonNode event = parse(payload);
        assertThat(event.at("/type").asString()).isEqualTo("payment.succeeded");
        assertThat(event.at("/data/checkoutSessionId").asString()).isEqualTo(idOf(session));
        assertThat(event.at("/data/merchantReference").asString()).isEqualTo("hooked-1");
    }

    @Test
    void anAttemptSkipsAReferenceTheMerchantAlreadyUsed() throws Exception {
        // A direct payment named like the session's first attempt would otherwise block the session for good.
        mvc.perform(post("/api/v1/payments").header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", "taken-1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"msisdn\":\"0772123456\",\"merchantReference\":\"TAKEN-1\"}"))
                .andExpect(status().isAccepted());
        JsonNode session = newSession(merchant, body(1000, "TAKEN"));
        String id = idOf(session);

        pay(tokenOf(session), "0772123456")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.attemptsRemaining").value(4));
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        assertThat(paid.at("/payment/merchantReference").asString()).isEqualTo("TAKEN-2");
        assertThat(paid.at("/attempts").asInt()).isEqualTo(1);
    }

    @Test
    void paymentsMadeDirectlyHaveNoSession() throws Exception {
        mvc.perform(post("/api/v1/payments").header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", "direct-1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"msisdn\":\"0772123456\",\"merchantReference\":\"direct-1\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.checkoutSessionId").doesNotExist());
    }

    @Test
    void onlyOnePaymentWaitsForApprovalAtATime() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "one-pending"));
        String token = tokenOf(session);

        // Ends in 2: the payer never answers.
        pay(token, "0772000002")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
        pay(token, "0772123456")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKOUT_PAYMENT_PENDING"));

        mvc.perform(get("/api/v1/checkout-sessions/{id}", idOf(session)).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.attempts").value(1))
                .andExpect(jsonPath("$.payment.status").value("PENDING"));
        assertThat(paymentCount(idOf(session))).isEqualTo(1);
    }

    @Test
    void concurrentAttemptsStartOnePayment() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "race"));
        String token = tokenOf(session);
        int n = 6;
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(n)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return pay(token, "0772000002").andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> f : results) {
                statuses.add(f.get());
            }
        }
        assertThat(statuses).containsOnlyOnce(200);
        assertThat(statuses).filteredOn(s -> s == 409).hasSize(n - 1);
        assertThat(paymentCount(idOf(session))).isEqualTo(1);
    }

    @Test
    void payerCanTryAgainAfterAFailedAttempt() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "retry"));
        String id = idOf(session);
        String token = tokenOf(session);

        // Ends in 1: the payer declines.
        pay(token, "0772000001").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(150)).untilAsserted(() ->
                mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                        .andExpect(jsonPath("$.status").value("OPEN"))
                        .andExpect(jsonPath("$.attemptsRemaining").value(4))
                        .andExpect(jsonPath("$.attempt.status").value("FAILED"))
                        .andExpect(jsonPath("$.attempt.msisdn").value("256772***001"))
                        .andExpect(jsonPath("$.attempt.failureReason").value("Customer declined the payment")));

        // Another number, on the other network.
        pay(token, "0752123456")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.attempt.provider").value("AIRTEL"));
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        assertThat(paid.at("/attempts").asInt()).isEqualTo(2);
        assertThat(paid.at("/payment/merchantReference").asString()).isEqualTo("retry-2");
        assertThat(paid.at("/payment/status").asString()).isEqualTo("SUCCESSFUL");

        // The failed attempt is still there as an ordinary payment.
        mvc.perform(get("/api/v1/payments").param("merchantReference", "retry-1")
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.checkoutSessionId").value(id));
    }

    @Test
    void aBadNumberIsRefusedWithoutUsingAnAttempt() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "bad-number"));
        String token = tokenOf(session);

        pay(token, "12345")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_MSISDN"));
        // 071x is not in the prefix table (not MTN/Airtel).
        pay(token, "0712123456")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PROVIDER_NOT_DETECTED"));
        mvc.perform(post("/api/public/checkout/{token}/pay", token).with(payer())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.msisdn").exists());

        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.attemptsRemaining").value(5))
                .andExpect(jsonPath("$.attempt").doesNotExist());
        assertThat(paymentCount(idOf(session))).isZero();

        // The network can be named when the number alone doesn't say.
        mvc.perform(post("/api/public/checkout/{token}/pay", token).with(payer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"msisdn\":\"0712123456\",\"provider\":\"AIRTEL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attempt.provider").value("AIRTEL"));
    }

    @Test
    void attemptsAreCapped() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "capped"));
        String token = tokenOf(session);

        // Ends in 3: refused by the network at once, so each attempt is over when the request returns.
        for (int attempt = 1; attempt <= 5; attempt++) {
            pay(token, "0772000003")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("OPEN"))
                    .andExpect(jsonPath("$.attemptsRemaining").value(5 - attempt))
                    .andExpect(jsonPath("$.attempt.status").value("FAILED"));
        }
        pay(token, "0772123456")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("CHECKOUT_ATTEMPTS_EXCEEDED"));

        mvc.perform(get("/api/v1/checkout-sessions/{id}", idOf(session)).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.attempts").value(5))
                .andExpect(jsonPath("$.attemptsRemaining").value(0))
                .andExpect(jsonPath("$.payment.merchantReference").value("capped-5"));
        assertThat(paymentCount(idOf(session))).isEqualTo(5);
    }

    @Test
    void anExpiredSessionTakesNoNewAttempts() throws Exception {
        JsonNode session = parse(createSession(merchant, "exp", """
                {"amount": 1000, "merchantReference": "expiring", "expiresInSeconds": 60}
                """).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String id = idOf(session);
        String token = tokenOf(session);
        assertThat(Duration.between(java.time.Instant.parse(session.at("/createdAt").asString()),
                java.time.Instant.parse(session.at("/expiresAt").asString()))).isEqualTo(Duration.ofSeconds(60));

        letExpire(id);

        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.attemptsRemaining").value(0));
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"));
        pay(token, "0772123456")
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("CHECKOUT_CLOSED"));
        assertThat(paymentCount(id)).isZero();

        // Cancelling what has already expired changes nothing.
        mvc.perform(post("/api/v1/checkout-sessions/{id}/cancel", id).header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"));
    }

    @Test
    void merchantCancelsASession() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "cancelled"));
        String id = idOf(session);
        String token = tokenOf(session);

        mvc.perform(post("/api/v1/checkout-sessions/{id}/cancel", id).header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelledAt").exists())
                .andExpect(jsonPath("$.attemptsRemaining").value(0));
        // Safe to repeat.
        mvc.perform(post("/api/v1/checkout-sessions/{id}/cancel", id).header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        pay(token, "0772123456")
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("CHECKOUT_CLOSED"));
        assertThat(paymentCount(id)).isZero();
    }

    @Test
    void aLateSuccessTurnsACancelledSessionPaid() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "late-cancelled"));
        String id = idOf(session);
        String token = tokenOf(session);

        // Ends in 4: the payer does pay, but no callback arrives; only a status check finds out.
        pay(token, "0772000004").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));

        // The cashier gives up and takes cash. The prompt on the payer's phone cannot be recalled.
        JsonNode cancelled = parse(mvc.perform(post("/api/v1/checkout-sessions/{id}/cancel", id)
                        .header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.payment.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString());
        UUID paymentId = UUID.fromString(cancelled.at("/payment/id").asString());

        // The gateway stops waiting for the payment; the session stays cancelled.
        assertThat(statusService.expire(paymentId).getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.payment.status").value("EXPIRED"));

        // A late result (what reconciliation finds within 48 hours) makes it PAID all the same.
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(statusService.refresh(paymentId).getStatus()).isEqualTo(PaymentStatus.SUCCESSFUL));
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.paidAt").exists())
                .andExpect(jsonPath("$.cancelledAt").exists())
                .andExpect(jsonPath("$.payment.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.payment.status").value("SUCCESSFUL"));
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("PAID"));
    }

    @Test
    void aLateSuccessTurnsAnExpiredSessionPaid() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "late-expired"));
        String id = idOf(session);
        String token = tokenOf(session);

        pay(token, "0772000004").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        UUID paymentId = UUID.fromString(parse(mvc.perform(get("/api/v1/checkout-sessions/{id}", id)
                        .header("Authorization", merchant.bearer()))
                .andReturn().getResponse().getContentAsString()).at("/payment/id").asString());

        // The session's time runs out while the payment waits: it is still waited for, but nothing new starts.
        letExpire(id);
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PENDING"));
        pay(token, "0772123456")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKOUT_PAYMENT_PENDING"));

        // The payment itself expires: now the session is EXPIRED, and closed.
        assertThat(statusService.expire(paymentId).getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.payment.status").value("EXPIRED"));
        pay(token, "0772123456")
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("CHECKOUT_CLOSED"));

        // The late result still counts.
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(statusService.refresh(paymentId).getStatus()).isEqualTo(PaymentStatus.SUCCESSFUL));
        mvc.perform(get("/api/v1/checkout-sessions/{id}", id).header("Authorization", merchant.bearer()))
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.payment.id").value(paymentId.toString()));
    }

    @Test
    void anExpiredPaymentLetsThePayerTryAgainWhileTheSessionIsOpen() throws Exception {
        JsonNode session = newSession(merchant, body(1000, "payment-expired"));
        String id = idOf(session);
        String token = tokenOf(session);

        pay(token, "0772000002").andExpect(status().isOk());
        UUID first = UUID.fromString(parse(mvc.perform(get("/api/v1/checkout-sessions/{id}", id)
                        .header("Authorization", merchant.bearer()))
                .andReturn().getResponse().getContentAsString()).at("/payment/id").asString());
        assertThat(statusService.expire(first).getStatus()).isEqualTo(PaymentStatus.EXPIRED);

        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.attempt.status").value("EXPIRED"));
        pay(token, "0772123456").andExpect(status().isOk());
        JsonNode paid = awaitSessionStatus(merchant, id, "PAID");
        assertThat(paid.at("/payment/merchantReference").asString()).isEqualTo("payment-expired-2");
    }

    // --- what the public API gives away ---

    @Test
    void publicEndpointsShowOnlyWhatThePayerNeeds() throws Exception {
        JsonNode session = newSession(merchant, body(15000, "SECRET-REF-77"));
        String id = idOf(session);
        String token = tokenOf(session);

        String afterPay = pay(token, "0772000001").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode merchantView = awaitSessionStatus(merchant, id, "OPEN");
        String paymentId = merchantView.at("/payment/id").asString();
        assertThat(merchantView.at("/payment/status").asString()).isEqualTo("FAILED");
        String afterFailure = mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        for (String body : List.of(afterPay, afterFailure)) {
            assertThat(body)
                    .doesNotContain("SECRET-REF-77")    // the merchant's reference (and the payment's)
                    .doesNotContain(id)                 // the session id
                    .doesNotContain(paymentId)
                    .doesNotContain(merchant.id())
                    .doesNotContain("256772000001")     // the full number, in any form
                    .doesNotContain("0772000001")
                    .doesNotContain("772000001")
                    .doesNotContain(token)
                    .doesNotContain("mk_test")
                    .doesNotContain("callbackUrl")
                    .doesNotContain("providerTransactionId");
            JsonNode json = parse(body);
            assertThat(json.propertyNames()).containsExactlyInAnyOrder("merchantName", "amount", "currency",
                    "description", "status", "environment", "paymentMethods", "expiresAt", "attemptsRemaining",
                    "attempt");
            assertThat(json.at("/attempt").propertyNames()).isSubsetOf("status", "method", "provider", "msisdn",
                    "failureReason");
            assertThat(json.at("/attempt/msisdn").asString()).isEqualTo("256772***001");
        }
    }

    @Test
    void anUnknownLinkIsNotFound() throws Exception {
        mvc.perform(get("/api/public/checkout/{token}", "AAAAAAAAAAAAAAAAAAAAAA").with(payer()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/api/public/checkout/{token}/pay", "AAAAAAAAAAAAAAAAAAAAAA").with(payer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"msisdn\":\"0772123456\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        // The session id is not a way in.
        String id = idOf(newSession(merchant, body(1000, "by-id")));
        mvc.perform(get("/api/public/checkout/{token}", id).with(payer()))
                .andExpect(status().isNotFound());
    }

    @Test
    void theMerchantsTroublesReachThePayerAsUnavailable() throws Exception {
        // No real network is enabled in tests, so a LIVE session cannot start a payment.
        String liveKey = issueApiKey(merchant.id(), "LIVE");
        JsonNode live = parse(mvc.perform(post("/api/v1/checkout-sessions")
                        .header("Authorization", "Bearer " + liveKey).header("Idempotency-Key", "live-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body(1000, "live-1")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.environment").value("LIVE"))
                .andReturn().getResponse().getContentAsString());
        pay(tokenOf(live), "0772123456")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CHECKOUT_UNAVAILABLE"));
        assertThat(paymentCount(idOf(live))).isZero();

        // A suspended merchant: the payer learns nothing about why.
        JsonNode session = newSession(merchant, body(1000, "suspended"));
        mvc.perform(patch("/api/admin/merchants/{id}", merchant.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"SUSPENDED\"}"))
                .andExpect(status().isOk());
        String refused = pay(tokenOf(session), "0772123456")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CHECKOUT_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();
        assertThat(refused.toLowerCase()).doesNotContain("suspend");
        assertThat(paymentCount(idOf(session))).isZero();
    }

    @Test
    void publicEndpointsAreRateLimitedPerClientAddress() throws Exception {
        String token = "AAAAAAAAAAAAAAAAAAAAAA";
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer()))
                .andExpect(header().string("RateLimit-Limit", "120"));

        // Starting payments has its own, smaller allowance: 10 a minute.
        for (int i = 0; i < 10; i++) {
            mvc.perform(post("/api/public/checkout/{token}/pay", token).with(payer())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"msisdn\":\"0772123456\"}"))
                    .andExpect(status().isNotFound())
                    .andExpect(header().string("RateLimit-Limit", "10"));
        }
        mvc.perform(post("/api/public/checkout/{token}/pay", token).with(payer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"msisdn\":\"0772123456\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        // Reading is still allowed, another address is unaffected, and so is the merchant's own allowance.
        mvc.perform(get("/api/public/checkout/{token}", token).with(payer())).andExpect(status().isNotFound());
        mvc.perform(post("/api/public/checkout/{token}/pay", token).with(from("10.250.250.250"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"msisdn\":\"0772123456\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/me").header("Authorization", merchant.bearer()))
                .andExpect(status().isOk())
                .andExpect(header().string("RateLimit-Limit", "600"));
    }

    // --- helpers ---

    private RequestPostProcessor payer() {
        return from(payerIp);
    }

    private static RequestPostProcessor from(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }

    private ResultActions createSession(TestMerchant m, String idempotencyKey, String body) throws Exception {
        return mvc.perform(post("/api/v1/checkout-sessions")
                .header("Authorization", m.bearer())
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private JsonNode newSession(TestMerchant m, String body) throws Exception {
        return parse(createSession(m, UUID.randomUUID().toString(), body)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions pay(String token, String msisdn) throws Exception {
        return mvc.perform(post("/api/public/checkout/{token}/pay", token).with(payer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"msisdn\":\"" + msisdn + "\"}"));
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

    /** Moves the session's deadline into the past, as if its time had run out. */
    private void letExpire(String sessionId) {
        jdbc.update("update checkout_sessions set expires_at = now() - interval '1 second' where id = ?::uuid",
                sessionId);
    }

    private int paymentCount(String sessionId) {
        return jdbc.queryForObject("select count(*) from payments where checkout_session_id = ?::uuid",
                Integer.class, sessionId);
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
}
