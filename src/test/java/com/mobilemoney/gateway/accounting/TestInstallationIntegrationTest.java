package com.mobilemoney.gateway.accounting;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.accounting.fineract.FineractStubs;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** BOOK_TEST_PAYMENTS on: what follows a payment works for TEST payments as it will for LIVE ones. */
class TestInstallationIntegrationTest extends IntegrationTest {

    static final WireMockServer fineract = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final String BATCH = "/api/v1/batches?enclosingTransaction=true";

    static {
        fineract.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.accounting.book-test-payments", () -> "true");
        registry.add("gateway.fineract.enabled", () -> "true");
        registry.add("gateway.fineract.base-url", () -> fineract.baseUrl() + "/api/v1");
        registry.add("gateway.fineract.username", () -> "mifos");
        registry.add("gateway.fineract.password", () -> "password");
    }

    @AfterAll
    static void stop() {
        fineract.stop();
    }

    @Autowired
    BookedPayments booked;

    @Autowired
    AccountingEntries entries;

    @Autowired
    AccountingBookings bookings;

    @Autowired
    AccountingPostingJob postingJob;

    @Autowired
    MerchantAccountsJob accountsJob;

    @Autowired
    FineractSetup setup;

    @Autowired
    PaymentRepository payments;

    @Autowired
    UserService users;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void setUp() {
        fineract.resetAll();
        FineractStubs.alreadySetUp(fineract);
        setup.ensureSetUp();
        assertThat(setup.catalog()).isPresent();
        // Only the test's own merchant is due.
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() + interval '1 day' "
                + "where status = 'PENDING'").update();
    }

    @Test
    void aTestPaymentIsOnTheStatementAndInTheBalanceAtOnceAndInFineractAfterItsDay() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = UUID.fromString(shop.id());
        UUID payment = pay(shop, 10_000);
        String user = user(UserRole.MERCHANT, merchant);

        portal(user, "/api/ui/portal/statement")
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].paymentId").value(payment.toString()))
                .andExpect(jsonPath("$.items[0].amount").value(10_000))
                .andExpect(jsonPath("$.items[0].fee").value(300))
                .andExpect(jsonPath("$.items[0].net").value(9_700))
                .andExpect(jsonPath("$.items[0].status").value("AWAITING_DAY_END"));
        portal(user, "/api/ui/portal/balances")
                .andExpect(jsonPath("$.accounts[0].product").value("MERCHANT_SETTLEMENT"))
                .andExpect(jsonPath("$.accounts[0].balance").value(9_700))
                .andExpect(jsonPath("$.accounts[0].pending").value(9_700));
        portal(user, "/api/ui/portal/merchant").andExpect(jsonPath("$.testPaymentsBooked").value(true));
        portal(user(UserRole.ADMIN, null), "/api/ui/admin/platform")
                .andExpect(jsonPath("$.testPaymentsBooked").value(true));
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/balance").header("Authorization", shop.bearer()))
                .andExpect(jsonPath("$.balances[0].balance").value(9_700));

        openAccount(merchant, "settle-", 9);
        book(payment);
        portal(user, "/api/ui/portal/statement").andExpect(jsonPath("$.items[0].status").value("POSTED"));
    }

    @Test
    void aSimulatedCardPaymentIsBookedAsCardMoneyAndItsRefundToo() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = UUID.fromString(shop.id());
        mvc.perform(MockMvcRequestBuilders.patch("/api/admin/merchants/{id}", merchant).with(admin())
                .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":true}")).andExpect(status().isOk());
        UUID payment = earlierPayment(merchant, true, AccountMode.AGGREGATOR, 20_000, 1_100);
        assertThat(booked.enterEarlierTestPayments()).isEqualTo(1);
        openAccount(merchant, "card-", 11);
        book(payment);
        // The card payment type, not a missing one.
        fineract.verify(WireMock.postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(WireMock.containing("paymentTypeId")));

        mvc.perform(post("/api/admin/payments/{id}/refunds", payment).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1000,\"reason\":\"Returned\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.booked").value(true));

        // Booked, and still a TEST one: the console labels it by its environment.
        String dispute = parse(mvc.perform(post("/api/admin/payments/{id}/disputes", payment).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":2000,\"reason\":\"Not received\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.booked").value(true))
                .andExpect(jsonPath("$.environment").value("TEST"))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        portal(user(UserRole.MERCHANT, merchant), "/api/ui/portal/disputes")
                .andExpect(jsonPath("$.items[0].environment").value("TEST"));
        String admin = user(UserRole.ADMIN, null);
        portal(admin, "/api/ui/admin/disputes?merchantId=" + merchant)
                .andExpect(jsonPath("$.items[0].environment").value("TEST"));
        portal(admin, "/api/ui/admin/disputes/" + dispute).andExpect(jsonPath("$.environment").value("TEST"));
        mvc.perform(post("/api/admin/disputes/{id}/resolve", dispute).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"WON\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("TEST"));
    }

    @Test
    void testPaymentsFromBeforeItWasTurnedOnAreEnteredOnce() throws Exception {
        UUID aggregator = UUID.fromString(newMerchant("AGGREGATOR", "TEST").id());
        UUID direct = UUID.fromString(newMerchant("DIRECT", "TEST").id());
        UUID collected = earlierPayment(aggregator, false, AccountMode.AGGREGATOR, 5_000, 150);
        UUID fee = earlierPayment(direct, false, AccountMode.DIRECT, 50_000, 250);
        UUID free = earlierPayment(direct, false, AccountMode.DIRECT, 50_000, 0);
        UUID refunded = earlierPayment(aggregator, true, AccountMode.AGGREGATOR, 8_000, 440);
        jdbc.sql("""
                        insert into card_refunds (id, payment_id, merchant_id, amount, currency, reason, created_by,
                                                  created_at)
                        values (:id, :p, :m, 1000, 'UGX', 'Before', 'test', now())
                        """)
                .param("id", UUID.randomUUID()).param("p", refunded).param("m", aggregator).update();

        assertThat(booked.enterEarlierTestPayments()).isEqualTo(2);
        assertThat(booked.enterEarlierTestPayments()).isZero();

        var e = entries.forPayment(collected).orElseThrow();
        assertThat(e.kind()).isEqualTo(AccountingEntries.Kind.AGGREGATOR_PAYMENT);
        assertThat(e.amount()).isEqualTo(5_000);
        assertThat(e.fee()).isEqualTo(150);
        // 22:30 UTC is the next day in Kampala.
        assertThat(e.valueDate()).isEqualTo(earlierDay().plusDays(1));
        var f = entries.forPayment(fee).orElseThrow();
        assertThat(f.kind()).isEqualTo(AccountingEntries.Kind.DIRECT_PAYMENT_FEE);
        assertThat(f.amount()).isZero();
        assertThat(f.fee()).isEqualTo(250);
        assertThat(entries.forPayment(free)).isEmpty();
        assertThat(entries.forPayment(refunded)).isEmpty();
    }

    @Test
    void aMerchantBehindOnItsBillsCannotStartTestPaymentsEither() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        jdbc.sql("insert into merchant_billing (merchant_id, blocked_reason, blocked_at, updated_at) "
                + "values (:m, 'invoice INV-1 is unpaid', now(), now())").param("m", UUID.fromString(shop.id())).update();
        mvc.perform(post("/api/v1/payments").header("Authorization", shop.bearer())
                        .header("Idempotency-Key", "blocked").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"blocked\"}"))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("New TEST payments are blocked")));
    }

    @Test
    void theReportsTreatTestPaymentsAsMoney() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID payment = pay(shop, 5_000);
        String transaction = jdbc.sql("select provider_transaction_id from payments where id = :id")
                .param("id", payment).query(String.class).single();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        mvc.perform(post("/api/admin/provider-statements").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"provider":"MTN","periodFrom":"%s","periodTo":"%s","openingBalance":0,
                                 "closingBalance":5000,"lines":[{"transactionId":"%s","kind":"CREDIT","amount":5000,
                                 "occurredAt":"%sT00:00:00Z"}]}
                                """.formatted(today, today, transaction, today)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.statement.matched").value(1));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/reconciliation/report").param("date", today.toString())
                        .with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.missingAccountingEntries[?(@.paymentId == '" + payment + "')]").isEmpty());
    }

    // --- helpers ---

    private UUID pay(TestMerchant shop, long amount) throws Exception {
        UUID id = UUID.fromString(parse(mvc.perform(post("/api/v1/payments").header("Authorization", shop.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":" + amount + ",\"msisdn\":\"0772123456\",\"merchantReference\":\"t-"
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(entries.forPayment(id)).isPresent());
        return id;
    }

    private static LocalDate earlierDay() {
        return LocalDate.now(ZoneOffset.UTC).minusDays(4);
    }

    /** A successful TEST payment without an entry, as made while the setting was off. */
    private UUID earlierPayment(UUID merchant, boolean card, AccountMode mode, long amount, long fee) {
        Payment p = tx.execute(s -> payments.saveAndFlush(Payment.createCard(new Payment.NewCardPayment(merchant,
                ApiEnvironment.TEST, AccountMode.AGGREGATOR, ProviderCode.MOCK, true, amount, "UGX",
                "earlier-" + UUID.randomUUID(), UUID.randomUUID().toString(), "hash", null, null, null),
                Instant.now())));
        jdbc.sql("""
                        update payments set status = 'SUCCESSFUL', completed_at = :at, fee_amount = :fee, vat_amount = 0,
                               account_mode = :mode, method = :method, provider = :provider,
                               msisdn = case when :method = 'CARD' then null else '256772123456' end
                        where id = :id
                        """)
                .param("at", java.sql.Timestamp.from(earlierDay().atTime(22, 30).toInstant(ZoneOffset.UTC)))
                .param("fee", fee).param("mode", mode.name()).param("method", card ? "CARD" : "MOBILE_MONEY")
                .param("provider", card ? "MOCK" : "MTN").param("id", p.getId()).update();
        return p.getId();
    }

    private void openAccount(UUID merchant, String prefix, long accountId) {
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(okJson("{\"id\":7}")));
        for (String p : new String[] {"settle-", "card-"}) {
            long id = p.equals(prefix) ? accountId : accountId + 100;
            fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/" + p + merchant)).willReturn(okJson(
                    "{\"id\":" + id + ",\"accountNo\":\"" + id
                            + "\",\"clientId\":7,\"status\":{\"id\":300,\"value\":\"Active\"}}")));
        }
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() - interval '1 hour' where merchant_id = :m")
                .param("m", merchant).update();
        accountsJob.runOnce();
    }

    /** Dates the payment's entry on a day that is over, and sends its booking. */
    private void book(UUID payment) {
        jdbc.sql("update accounting_entries set value_date = :d where payment_id = :p")
                .param("d", java.sql.Date.valueOf(LocalDate.now(ZoneId.of("Africa/Kampala")).minusDays(2)))
                .param("p", payment).update();
        StringBuilder answers = new StringBuilder("[{\"requestId\":1,\"statusCode\":200,\"headers\":[],\"body\":"
                + "\"{\\\"resourceId\\\":4242}\"}");
        for (int i = 2; i <= 5; i++) {
            answers.append(",{\"requestId\":").append(i).append(",\"statusCode\":200,\"headers\":[],\"body\":\"{}\"}");
        }
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(answers.append("]").toString())));
        postingJob.runOnce();
        long booking = entries.forPayment(payment).orElseThrow().bookingId();
        var b = bookings.byId(booking).orElseThrow();
        assertThat(b.status()).as(b.lastError()).isEqualTo(AccountingBookings.Status.POSTED);
    }

    private String user(UserRole role, UUID merchant) {
        return users.create("ti-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role, merchant)
                .getId().toString();
    }

    private ResultActions portal(String user, String path) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get(path).header("Authorization", "Bearer test-ui-token")
                .header("X-UI-User", user)).andExpect(status().isOk());
    }
}
