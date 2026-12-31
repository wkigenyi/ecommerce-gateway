package com.mobilemoney.gateway.accounting;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.accounting.fineract.FineractStubs;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** The Fineract jobs (opening accounts, closing days and sending bookings) with Fineract enabled, against a WireMock stand-in. */
class FineractJobsIntegrationTest extends IntegrationTest {

    static final WireMockServer fineract = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        fineract.start();
    }

    @DynamicPropertySource
    static void fineractProperties(DynamicPropertyRegistry registry) {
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
    MerchantAccountsJob job;

    @Autowired
    MerchantAccounts accounts;

    @Autowired
    FineractSetup setup;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    AccountingPostingJob postingJob;

    @Autowired
    AccountingEntries entries;

    @Autowired
    AccountingBookings bookings;

    @Autowired
    PaymentRepository payments;

    @Autowired
    UserService users;

    @Autowired
    AccountingCheckResults checks;

    @Autowired
    BookingLinesJob linesJob;

    @BeforeEach
    void setUp() {
        fineract.resetAll();
        FineractStubs.alreadySetUp(fineract);
        setup.ensureSetUp();
        assertThat(setup.catalog()).isPresent();
    }

    // --- waiting for the accountant's chart ---

    @Test
    void bookingsWaitForMissingAccountsAndContinueByThemselves() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 9);
        entry(shop, "MTN", CLOSED_DAY, 5_000, 150, 27);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(4242))));
        fineract.stubFor(WireMock.get(urlEqualTo("/api/v1/glaccounts")).willReturn(okJson("[]")));
        setup.reset();
        setup.ensureSetUp();

        assertThat(postingJob.runOnce()).isZero();
        fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1/glaccounts")));
        fineract.verify(0, postRequestedFor(urlEqualTo(BATCH)));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/admin/merchants/" + merchant + "/accounting").with(admin()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.setupReady").value(false))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.setupError").value(org.hamcrest.Matchers.containsString("Settings > Fineract")));

        // The accountant adds them; the next scheduled attempt finds them.
        FineractStubs.alreadySetUp(fineract);
        setup.ensureSetUp();
        assertThat(postingJob.runOnce()).isEqualTo(1);
    }

    // --- held for a second approver (maker-checker) ---

    @Test
    void aHeldAccountStopsAtOnceAndOpensOnRetryAfterApproval() throws Exception {
        UUID merchant = onlyDue(newMerchant("AGGREGATOR", "TEST"));
        String client = "/api/v1/clients/external-id/" + merchant;
        fineract.stubFor(get(urlEqualTo(client)).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json").withBody("{\"developerMessage\":\"not found\"}")));
        fineract.stubFor(WireMock.post(urlEqualTo("/api/v1/clients"))
                .willReturn(okJson("{\"commandId\":13,\"rollbackTransaction\":true}")));

        job.runOnce();
        var row = accounts.forMerchant(merchant).getFirst();
        assertThat(row.status()).isEqualTo(MerchantAccounts.Status.FAILED);
        assertThat(row.lastError()).contains("second approver");
        // Asked once: every repeat would give the approver another request for the same client.
        job.runOnce();
        fineract.verify(1, postRequestedFor(urlEqualTo("/api/v1/clients")));

        mvc.perform(post("/api/admin/merchants/{id}/accounting/retry", merchant).with(admin()))
                .andExpect(status().is2xxSuccessful());
        openSettlementAccount(merchant, 9);
        fineract.verify(1, postRequestedFor(urlEqualTo("/api/v1/clients")));
    }

    // --- day bookings ---

    static final String BATCH = "/api/v1/batches?enclosingTransaction=true";
    /** A day that is certainly closed (yesterday may not be, for the first minutes after midnight). */
    static final LocalDate CLOSED_DAY = LocalDate.now(ZoneId.of("Africa/Kampala")).minusDays(2);

    @Test
    void aDayIsBookedPerAccountAndProviderOnceItIsOver() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 9);
        UUID mtn1 = entry(shop, "MTN", CLOSED_DAY, 5_000, 150, 27);
        entry(shop, "MTN", CLOSED_DAY, 3_000, 90, 16);
        UUID airtel = entry(shop, "AIRTEL", CLOSED_DAY, 2_000, 60, 0);
        UUID today = entry(shop, "MTN", LocalDate.now(ZoneId.of("Africa/Kampala")).plusDays(1), 1_000, 30, 0);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(4242))));

        assertThat(postingJob.runOnce()).isEqualTo(2);

        String day = CLOSED_DAY.format(DateTimeFormatter.BASIC_ISO_DATE);
        assertThat(AccountingBookings.key(merchant, SavingsProduct.MERCHANT_SETTLEMENT, "AIRTEL", CLOSED_DAY, 999))
                .startsWith(day + "-SA999-").hasSizeLessThanOrEqualTo(42);
        assertThat(AccountingBookings.key(UUID.fromString("01a202fd-67b3-7df2-a642-acbe59e818e5"),
                SavingsProduct.MERCHANT_BILLING, "", LocalDate.of(2026, 11, 21), 1))
                .isEqualTo("20261121-BF1-AaIC_WezffKmQqy-WegY5Q");
        var mtnDay = booking(mtn1);
        assertThat(mtnDay.key()).isEqualTo(
                AccountingBookings.key(merchant, SavingsProduct.MERCHANT_SETTLEMENT, "MTN", CLOSED_DAY, 1));
        assertThat(mtnDay.paymentCount()).isEqualTo(2);
        assertThat(mtnDay.amount()).isEqualTo(8_000);
        assertThat(mtnDay.fee()).isEqualTo(240);
        assertThat(mtnDay.vat()).isEqualTo(43);
        assertThat(mtnDay.status()).isEqualTo(AccountingBookings.Status.POSTED);
        assertThat(mtnDay.fineractTransactionId()).isEqualTo(4242);
        assertThat(booking(airtel).key()).isEqualTo(
                AccountingBookings.key(merchant, SavingsProduct.MERCHANT_SETTLEMENT, "AIRTEL", CLOSED_DAY, 1));
        assertThat(booking(airtel).amount()).isEqualTo(2_000);
        // A day that is not over is not booked.
        assertThat(entries.forPayment(today).orElseThrow().bookingId()).isNull();
        fineract.verify(2, postRequestedFor(urlEqualTo(BATCH)));
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/9/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].headers[?(@.name == 'Idempotency-Key')].value",
                        equalTo(mtnDay.key() + ":deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":8000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"receiptNumber\":\"2 payments\"")))
                .withRequestBody(matchingJsonPath("$[1].body", containing("\"amount\":240"))));

        // A payment that arrives after its day was booked goes into a further booking for that day.
        UUID late = entry(shop, "MTN", CLOSED_DAY, 4_000, 120, 0);
        assertThat(postingJob.runOnce()).isEqualTo(1);
        assertThat(booking(late).key()).isEqualTo(
                AccountingBookings.key(merchant, SavingsProduct.MERCHANT_SETTLEMENT, "MTN", CLOSED_DAY, 2));
        assertThat(booking(late).paymentCount()).isEqualTo(1);
        assertThat(booking(mtn1).paymentCount()).isEqualTo(2);
    }

    @Test
    void aBookingWaitsForTheMerchantsAccountThenIsPostedOnce() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        UUID payment = entry(shop, "MTN", CLOSED_DAY, 20_000, 600, 108);

        // The settlement account is still PENDING: nothing is sent, and it is not counted as a failure.
        assertThat(postingJob.runOnce()).isZero();
        var row = booking(payment);
        assertThat(bookings.due(1000)).noneMatch(b -> b.id() == row.id()); // deferred
        assertThat(row.status()).isEqualTo(AccountingBookings.Status.PENDING);
        assertThat(row.attempts()).isZero();
        assertThat(row.lastError()).contains("waiting for the merchant's MERCHANT_SETTLEMENT account");

        openSettlementAccount(merchant, 9);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(4242))));
        makeBookingsDue(merchant);

        assertThat(postingJob.runOnce()).isEqualTo(1);
        var posted = booking(payment);
        assertThat(posted.status()).isEqualTo(AccountingBookings.Status.POSTED);
        assertThat(posted.fineractTransactionId()).isEqualTo(4242);
        assertThat(posted.postedAt()).isNotNull();

        // Posted means done: another run sends nothing.
        makeBookingsDue(merchant);
        assertThat(postingJob.runOnce()).isZero();
        fineract.verify(1, postRequestedFor(urlEqualTo(BATCH)));
    }

    @Test
    void anAccountsBookingsGoInOrder() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 9);
        UUID first = entry(shop, "MTN", CLOSED_DAY.minusDays(1), 1_000, 30, 0);
        UUID second = entry(shop, "MTN", CLOSED_DAY, 2_000, 60, 0);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(aResponse().withStatus(503)));

        postingJob.runOnce();
        assertThat(booking(first).attempts()).isEqualTo(1);
        assertThat(booking(second).attempts()).isZero();
        // While the first waits for its retry, the second is held back too.
        postingJob.runOnce();
        assertThat(booking(second).attempts()).isZero();
        fineract.verify(1, postRequestedFor(urlEqualTo(BATCH)));
    }

    @Test
    void aRefusedBookingIsDeadAfterThreeAttemptsAndCanBeRequeued() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 9);
        UUID payment = entry(shop, "MTN", CLOSED_DAY, 5_000, 150, 0);
        UUID open = entry(shop, "MTN", LocalDate.now(ZoneId.of("Africa/Kampala")).plusDays(1), 1_000, 30, 0);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(
                "[{\"requestId\":1,\"statusCode\":403,\"headers\":[],\"body\":\"{\\\"developerMessage\\\":"
                        + "\\\"Request was understood but caused a domain rule violation.\\\"}\"}]")));

        for (int i = 0; i < 3; i++) {
            makeBookingsDue(merchant);
            postingJob.runOnce();
        }
        assertThat(booking(payment).status()).isEqualTo(AccountingBookings.Status.DEAD);
        assertThat(booking(payment).lastError()).contains("domain rule violation");

        mvc.perform(post("/api/admin/payments/{id}/accounting/retry", payment).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value(booking(payment).key()))
                .andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(booking(payment).status()).isEqualTo(AccountingBookings.Status.PENDING);
        assertThat(booking(payment).attempts()).isZero();
        // Retrying something that is not DEAD, or not booked yet, is a conflict.
        mvc.perform(post("/api/admin/payments/{id}/accounting/retry", payment).with(admin()))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/admin/payments/{id}/accounting/retry", open).with(admin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("Not booked yet")));
    }

    /**
     * A payment (a successful TEST one, which is not booked by itself) with an accounting entry for {@code day}, as
     * a LIVE payment would have.
     */
    private UUID entry(TestMerchant shop, String provider, LocalDate day, long amount, long fee, long vat)
            throws Exception {
        UUID paymentId = successfulTestPayment(shop);
        jdbc.sql("""
                        insert into accounting_entries (kind, merchant_id, product, payment_id, provider, amount, fee,
                                                        vat, currency, value_date, created_at)
                        values ('AGGREGATOR_PAYMENT', :m, 'MERCHANT_SETTLEMENT', :p, :provider, :amount, :fee, :vat,
                                'UGX', :day, now())
                        """)
                .param("m", UUID.fromString(shop.id())).param("p", paymentId).param("provider", provider)
                .param("amount", amount).param("fee", fee).param("vat", vat).param("day", java.sql.Date.valueOf(day))
                .update();
        return paymentId;
    }

    private AccountingBookings.Booking booking(UUID paymentId) {
        Long id = entries.forPayment(paymentId).orElseThrow().bookingId();
        assertThat(id).as("booking of payment %s", paymentId).isNotNull();
        return bookings.byId(id).orElseThrow();
    }

    /** Five successful batch responses: the deposit's resourceId is {@code tx}. */
    private static String okBatch(long tx) {
        return okBatch(tx, null, null);
    }

    /** The same, naming the fee's and the VAT's transactions (the answers to requests 3 and 5). */
    private static String okBatch(long tx, Integer feeTx, Integer vatTx) {
        StringBuilder sb = new StringBuilder("[{\"requestId\":1,\"statusCode\":200,\"headers\":[],\"body\":"
                + "\"{\\\"resourceId\\\":" + tx + "}\"}");
        for (int i = 2; i <= 5; i++) {
            Integer charge = i == 3 ? feeTx : i == 5 ? vatTx : null;
            sb.append(",{\"requestId\":").append(i).append(",\"statusCode\":200,\"headers\":[],\"body\":\"{")
                    .append(charge == null ? "" : "\\\"transactionId\\\":\\\"" + charge + "\\\"").append("}\"}");
        }
        return sb.append("]").toString();
    }

    private void openSettlementAccount(UUID merchant, long accountId) {
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/settle-" + merchant)).willReturn(okJson(
                "{\"id\":" + accountId + ",\"accountNo\":\"00000000" + accountId
                        + "\",\"clientId\":7,\"status\":{\"id\":300,\"value\":\"Active\"}}")));
        makeDue(merchant);
        job.runOnce();
        assertThat(accounts.forMerchant(merchant).getFirst().status()).isEqualTo(MerchantAccounts.Status.OPEN);
    }

    private UUID successfulTestPayment(TestMerchant shop) throws Exception {
        String id = parse(mvc.perform(post("/api/v1/payments").header("Authorization", shop.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"job-"
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(
                payments.findById(UUID.fromString(id)).orElseThrow().getFeeAmount()).isNotNull());
        return UUID.fromString(id);
    }

    private void makeBookingsDue(UUID merchant) {
        jdbc.sql("update accounting_bookings set next_attempt_at = now() - interval '1 minute' "
                        + "where merchant_id = :m and status = 'PENDING'")
                .param("m", merchant).update();
    }

    // --- balances and statements ---

    @Test
    void aBalanceIsTheBooksPlusWhatIsNotBookedYet() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 9);
        UUID first = entry(shop, "MTN", CLOSED_DAY, 5_000, 150, 0);
        entry(shop, "MTN", CLOSED_DAY, 3_000, 90, 0);
        UUID open = entry(shop, "MTN", LocalDate.now(ZoneId.of("Africa/Kampala")).plusDays(1), 1_000, 30, 0);
        String admin = newUser(UserRole.ADMIN, null);
        String user = newUser(UserRole.MERCHANT, merchant);

        // Nothing read from Fineract yet: all of it is pending.
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/balances", merchant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts.length()").value(1))
                .andExpect(jsonPath("$.accounts[0].product").value("MERCHANT_SETTLEMENT"))
                .andExpect(jsonPath("$.accounts[0].balance").value(8_730))
                .andExpect(jsonPath("$.accounts[0].booked").value(0))
                .andExpect(jsonPath("$.accounts[0].pending").value(8_730))
                .andExpect(jsonPath("$.accounts[0].pendingPayments").value(3))
                .andExpect(jsonPath("$.accounts[0].asOf").doesNotExist());

        // The day is booked, and the account read right after: 8,000 less 240 in the books, the open day pending.
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(4242))));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/9")).willReturn(okJson(
                "{\"id\":9,\"summary\":{\"accountBalance\":7760.000000}}")));
        assertThat(postingJob.runOnce()).isEqualTo(1);

        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/balances", merchant)))
                .andExpect(jsonPath("$.accounts[0].balance").value(8_730))
                .andExpect(jsonPath("$.accounts[0].booked").value(7_760))
                .andExpect(jsonPath("$.accounts[0].pending").value(970))
                .andExpect(jsonPath("$.accounts[0].pendingPayments").value(1))
                .andExpect(jsonPath("$.accounts[0].credits").value(9_000))
                .andExpect(jsonPath("$.accounts[0].debits").value(270))
                .andExpect(jsonPath("$.accounts[0].asOf").isString())
                .andExpect(jsonPath("$.accounts[0].accountStatus").value("OPEN"))
                .andExpect(jsonPath("$.accounts[0].fineractAccountNo").value("000000009"));
        // Merchant users: the same figures, without Fineract internals. The merchant API agrees.
        mvc.perform(as(user, MockMvcRequestBuilders.get("/api/ui/portal/balances")))
                .andExpect(jsonPath("$.accounts[0].balance").value(8_730))
                .andExpect(jsonPath("$.accounts[0].fineractAccountNo").doesNotExist());
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/balance").header("Authorization", shop.bearer()))
                .andExpect(jsonPath("$.balances[0].balance").value(8_730))
                .andExpect(jsonPath("$.balances[0].booked").value(7_760))
                .andExpect(jsonPath("$.balances[0].pending").value(970));

        // Something booked in Fineract by hand (a payout, say) shows once the account is read again.
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/9")).willReturn(okJson(
                "{\"id\":9,\"summary\":{\"accountBalance\":2760.000000}}")));
        jdbc.sql("update fineract_merchant_accounts set balance_synced_at = now() - interval '1 hour' "
                + "where merchant_id = :m").param("m", merchant).update();
        postingJob.refreshStaleBalances();
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/balances", merchant)))
                .andExpect(jsonPath("$.accounts[0].balance").value(3_730));

        // The statement: one line per payment, newest first, with totals.
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/statement", merchant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].paymentId").value(open.toString()))
                .andExpect(jsonPath("$.items[0].status").value("AWAITING_DAY_END"))
                .andExpect(jsonPath("$.items[0].net").value(970))
                .andExpect(jsonPath("$.items[2].paymentId").value(first.toString()))
                .andExpect(jsonPath("$.items[2].status").value("POSTED"))
                .andExpect(jsonPath("$.items[2].bookingKey").value(booking(first).key()))
                .andExpect(jsonPath("$.totals.payments").value(3))
                .andExpect(jsonPath("$.totals.amount").value(9_000))
                .andExpect(jsonPath("$.totals.fee").value(270))
                .andExpect(jsonPath("$.totals.net").value(8_730));
        mvc.perform(as(user, MockMvcRequestBuilders.get("/api/ui/portal/statement").param("from", CLOSED_DAY.toString())
                        .param("to", CLOSED_DAY.toString())))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.totals.net").value(7_760))
                .andExpect(jsonPath("$.items[0].bookingKey").doesNotExist());
        mvc.perform(as(user, MockMvcRequestBuilders.get("/api/ui/portal/statement").param("from", CLOSED_DAY.toString())
                        .param("to", CLOSED_DAY.minusDays(1).toString())))
                .andExpect(status().isBadRequest());
    }

    @Test
    void adminsSeeTheAccountAsFineractHasIt() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 9);
        String admin = newUser(UserRole.ADMIN, null);
        // As Fineract 1.16.1 answers (trimmed).
        fineract.stubFor(get(urlEqualTo(
                "/api/v1/savingsaccounts/9/transactions/search?offset=0&limit=50&orderBy=id&sortOrder=DESC"))
                .willReturn(okJson("""
                        {"total":2,"content":[
                          {"id":5,"transactionType":{"id":7,"value":"Pay Charge"},"entryType":"DEBIT",
                           "date":[2026,11,22],"amount":240.000000,"runningBalance":7760.000000,"reversed":false},
                          {"id":4,"transactionType":{"id":1,"value":"Deposit"},"entryType":"CREDIT",
                           "externalId":"20261120-SM1-AaIC_WezffKmQqy-WegY5Q","date":[2026,11,22],
                           "paymentDetailData":{"id":1,"paymentType":{"id":4,"name":"MTN collection"},
                                                "receiptNumber":"2 payments"},
                           "amount":8000.000000,"runningBalance":8000.000000,"reversed":false}]}
                        """)));

        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/fineract-transactions", merchant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fineractAccountNo").value("000000009"))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].type").value("Pay Charge"))
                .andExpect(jsonPath("$.items[0].amount").value(-240))
                .andExpect(jsonPath("$.items[0].date").value("2026-11-22"))
                .andExpect(jsonPath("$.items[1].amount").value(8_000))
                .andExpect(jsonPath("$.items[1].runningBalance").value(8_000))
                .andExpect(jsonPath("$.items[1].externalId").value("20261120-SM1-AaIC_WezffKmQqy-WegY5Q"))
                .andExpect(jsonPath("$.items[1].paymentType").value("MTN collection"))
                .andExpect(jsonPath("$.items[1].receiptNumber").value("2 payments"));
        // No billing account: a conflict, not an error.
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/fineract-transactions", merchant)
                        .param("product", "MERCHANT_BILLING")))
                .andExpect(status().isConflict());
        // Fineract down: 503.
        fineract.stubFor(get(urlEqualTo(
                "/api/v1/savingsaccounts/9/transactions/search?offset=0&limit=50&orderBy=id&sortOrder=DESC"))
                .willReturn(aResponse().withStatus(503)));
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/fineract-transactions", merchant)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ACCOUNTING_UNAVAILABLE"));
    }

    private MockHttpServletRequestBuilder as(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer test-ui-token").header("X-UI-User", userId);
    }

    private String newUser(UserRole role, UUID merchantId) {
        return users.create("fj-" + UUID.randomUUID().toString().substring(0, 8), "correct-password", role,
                merchantId).getId().toString();
    }

    // --- from a Fineract line to the payments behind it ---

    @Test
    void aFineractLineLeadsToThePaymentsBehindIt() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 71);
        UUID first = entry(shop, "MTN", CLOSED_DAY, 5_000, 150, 27);
        entry(shop, "MTN", CLOSED_DAY, 3_000, 90, 16);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(710_001, 710_002, 710_003))));
        assertThat(postingJob.runOnce()).isEqualTo(1);
        String key = booking(first).key();
        String admin = newUser(UserRole.ADMIN, null);
        accountInFineract(71, line(710_004, "Withdrawal", 500, null), line(710_003, "Pay Charge", 43, null),
                line(710_002, "Pay Charge", 240, null), line(710_001, "Deposit", 8_000, key));

        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/fineract-transactions", merchant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].origin").value("OTHER"))
                .andExpect(jsonPath("$.items[0].bookingKey").doesNotExist())
                .andExpect(jsonPath("$.items[1].origin").value("GATEWAY"))
                .andExpect(jsonPath("$.items[1].bookingKey").value(key))
                .andExpect(jsonPath("$.items[1].part").value("VAT"))
                .andExpect(jsonPath("$.items[2].part").value("FEE"))
                .andExpect(jsonPath("$.items[3].part").value("AMOUNT"))
                .andExpect(jsonPath("$.items[3].bookingKind").value("AGGREGATOR_PAYMENT"));

        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/bookings/{key}", key)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchantCode").value(shop.code()))
                .andExpect(jsonPath("$.fineractAccountNo").value("0000000071"))
                .andExpect(jsonPath("$.payments").value(2))
                .andExpect(jsonPath("$.net").value(7_717))
                .andExpect(jsonPath("$.source.type").value("PAYMENTS"))
                .andExpect(jsonPath("$.linesUnclear").value(false))
                .andExpect(jsonPath("$.lines[0].amount").value(8_000))
                .andExpect(jsonPath("$.lines[0].transactionId").value(710_001))
                .andExpect(jsonPath("$.lines[1].amount").value(-240))
                .andExpect(jsonPath("$.lines[1].transactionId").value(710_002))
                .andExpect(jsonPath("$.lines[2].transactionId").value(710_003));
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/bookings/{key}/payments", key)
                        .param("size", "1")))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].paymentId").value(first.toString()))
                .andExpect(jsonPath("$.items[0].net").value(4_823));
        String csv = mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/bookings/{key}/payments.csv", key)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(csv.lines()).hasSize(3);
        assertThat(csv).contains(first + ",job-").contains(",5000,150,27,4823,UGX");

        // Pasted from Fineract: the external id, a transaction id, or the id its journal entries show.
        for (String q : new String[] {key, "710002", " S710002 "}) {
            mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/bookings").param("q", q)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].key").value(key));
        }
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/bookings").param("q", "710004")))
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/bookings/nothing")))
                .andExpect(status().isNotFound());
        mvc.perform(as(newUser(UserRole.MERCHANT, merchant), MockMvcRequestBuilders.get("/api/ui/admin/bookings/{key}", key)))
                .andExpect(status().isForbidden());
    }

    @Test
    void theFeeLinesOfOlderBookingsAreFoundOrLeftUnclear() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 72);
        // Booked without the fee's transaction id, as before it was kept.
        UUID older = entry(shop, "MTN", CLOSED_DAY.minusDays(1), 5_000, 150, 0);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(720_001))));
        assertThat(postingJob.runOnce()).isEqualTo(1);
        UUID mixedUp = entry(shop, "MTN", CLOSED_DAY, 3_000, 90, 0);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(720_003))));
        assertThat(postingJob.runOnce()).isEqualTo(1);
        String admin = newUser(UserRole.ADMIN, null);
        // After the second deposit something else comes first, so which charge is its fee is not certain.
        accountInFineract(72, line(720_005, "Pay Charge", 90, null), line(720_004, "Pay Charge", 70, null),
                line(720_003, "Deposit", 3_000, booking(mixedUp).key()), line(720_002, "Pay Charge", 150, null),
                line(720_001, "Deposit", 5_000, booking(older).key()));

        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/fineract-transactions", merchant)))
                .andExpect(jsonPath("$.items[3].origin").value("UNCLEAR"));

        assertThat(linesJob.runOnce()).isEqualTo(1);

        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/fineract-transactions", merchant)))
                .andExpect(jsonPath("$.items[0].origin").value("UNCLEAR"))
                .andExpect(jsonPath("$.items[1].origin").value("OTHER"))
                .andExpect(jsonPath("$.items[3].origin").value("GATEWAY"))
                .andExpect(jsonPath("$.items[3].bookingKey").value(booking(older).key()));
        mvc.perform(as(admin, MockMvcRequestBuilders.get("/api/ui/admin/bookings/{key}", booking(mixedUp).key())))
                .andExpect(jsonPath("$.linesUnclear").value(true))
                .andExpect(jsonPath("$.lines[1].transactionId").doesNotExist());
        // Settled either way: the account is not read again.
        fineract.resetRequests();
        assertThat(linesJob.runOnce()).isZero();
        fineract.verify(0, WireMock.getRequestedFor(WireMock.urlPathEqualTo("/api/v1/savingsaccounts/72/transactions/search")));
    }

    /** The account's transactions, newest first, whatever page is asked for. */
    private void accountInFineract(long accountId, String... lines) {
        fineract.stubFor(get(WireMock.urlPathEqualTo("/api/v1/savingsaccounts/" + accountId + "/transactions/search"))
                .willReturn(okJson("{\"total\":" + lines.length + ",\"content\":[" + String.join(",", lines) + "]}")));
    }

    private static String line(long id, String type, long amount, String externalId) {
        return "{\"id\":" + id + ",\"transactionType\":{\"value\":\"" + type + "\"},\"entryType\":\""
                + (type.equals("Deposit") ? "CREDIT" : "DEBIT") + "\",\"date\":[2026,11,22],\"amount\":" + amount
                + (externalId == null ? "" : ",\"externalId\":\"" + externalId + "\"") + "}";
    }

    // --- gateway <-> Fineract check ---

    @Test
    void theCheckReportsWhatFineractDoesNotAgreeWith() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 31);
        UUID a = entry(shop, "MTN", CLOSED_DAY, 5_000, 150, 0);
        UUID b = entry(shop, "MTN", CLOSED_DAY.minusDays(1), 2_000, 60, 0);
        UUID c = entry(shop, "AIRTEL", CLOSED_DAY, 1_000, 30, 0);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(4242))));
        assertThat(postingJob.runOnce()).isEqualTo(3);
        String keyA = booking(a).key();
        String keyB = booking(b).key();
        String keyC = booking(c).key();

        // Fineract: A as booked, B with another amount, C missing, and 760 less in the account than posted.
        depositInFineract(keyA, 5_000);
        depositInFineract(keyB, 1_999);
        balanceInFineract(7_000);
        // ...and here, one of A's payments no longer adds up to the booking.
        jdbc.sql("update accounting_entries set fee = fee + 1 where payment_id = :p").param("p", a).update();
        String day = CLOSED_DAY.toString();

        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", day).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.date").value(day))
                .andExpect(jsonPath("$.finishedAt").isString())
                .andExpect(jsonPath("$.error").doesNotExist());
        var issues = checks.forDate(CLOSED_DAY).orElseThrow().issues().stream()
                .filter(i -> merchant.equals(i.merchantId())).toList();
        assertThat(issues).extracting(i -> i.kind() + " " + i.bookingKey() + " " + i.expected() + " " + i.actual())
                .containsExactlyInAnyOrder(
                        "TOTALS_MISMATCH " + keyA + " null null",
                        "AMOUNT_MISMATCH " + keyB + " 2000 1999",
                        "MISSING_IN_FINERACT " + keyC + " 1000 null",
                        "BALANCE_MISMATCH null 7760 7000");
        assertThat(booking(a).status()).isEqualTo(AccountingBookings.Status.POSTED);

        // The report shows the stored check, and (live) a DEAD booking and a day that was never booked.
        jdbc.sql("update accounting_bookings set status = 'DEAD' where booking_key = :k").param("k", keyC).update();
        UUID never = entry(shop, "MTN", CLOSED_DAY.minusDays(5), 700, 21, 0);
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/reconciliation/report").param("date", day).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounting.enabled").value(true))
                .andExpect(jsonPath("$.accounting.check.issues[?(@.merchantId == '" + merchant + "')].kind")
                        .value(org.hamcrest.Matchers.hasItems("AMOUNT_MISMATCH", "BALANCE_MISMATCH")))
                .andExpect(jsonPath("$.accounting.stuckBookings[*].key").value(org.hamcrest.Matchers.hasItem(keyC)))
                .andExpect(jsonPath("$.accounting.openDays[?(@.merchantId == '" + merchant + "')].valueDate")
                        .value(org.hamcrest.Matchers.hasItem(CLOSED_DAY.minusDays(5).toString())));
        jdbc.sql("update accounting_bookings set status = 'POSTED' where booking_key = :k").param("k", keyC).update();
        jdbc.sql("delete from accounting_entries where payment_id = :p").param("p", never).update();

        // Put right: the re-run replaces the day's result, and the bookings are verified (not checked again).
        jdbc.sql("update accounting_entries set fee = fee - 1 where payment_id = :p").param("p", a).update();
        depositInFineract(keyB, 2_000);
        depositInFineract(keyC, 1_000);
        balanceInFineract(7_760);
        mvc.perform(post("/api/ui/admin/reconciliation/accounting-check").param("date", day)
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", newUser(UserRole.ADMIN, null)))
                .andExpect(status().isOk());
        assertThat(checks.forDate(CLOSED_DAY).orElseThrow().issues())
                .noneMatch(i -> merchant.equals(i.merchantId()));
        assertThat(checks.unverified(5000)).noneMatch(x -> x.merchantId().equals(merchant));
    }

    private void depositInFineract(String key, long amount) {
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/31/transactions/external-id/" + key))
                .willReturn(okJson("{\"id\":77,\"transactionType\":{\"value\":\"Deposit\"},\"entryType\":\"CREDIT\","
                        + "\"amount\":" + amount + ".000000,\"reversed\":false}")));
    }

    private void balanceInFineract(long balance) {
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/31")).willReturn(okJson(
                "{\"id\":31,\"summary\":{\"accountBalance\":" + balance + ".000000}}")));
    }

    // --- invoice payments ---

    @Test
    void anInvoicePaymentIsBookedAsADepositToTheBillingAccount() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        UUID merchant = onlyDue(shop);
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/bill-" + merchant)).willReturn(okJson(
                "{\"id\":41,\"accountNo\":\"000000041\",\"clientId\":7,\"status\":{\"id\":300,\"value\":\"Active\"}}")));
        makeDue(merchant);
        job.runOnce();
        long id = bookings.queueInvoicePayment(UUID.randomUUID(), merchant, 3_068, "UGX",
                PaymentChannel.BANK_TRANSFER, "STANBIC-0001", CLOSED_DAY);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(5151))));

        assertThat(postingJob.runOnce()).isEqualTo(1);

        var posted = bookings.byId(id).orElseThrow();
        assertThat(posted.status()).isEqualTo(AccountingBookings.Status.POSTED);
        assertThat(posted.key()).startsWith("ip-").hasSizeLessThanOrEqualTo(42);
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/41/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":3068")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"paymentTypeId\":"
                        + setup.catalog().orElseThrow().paymentType(PaymentChannel.BANK_TRANSFER) + ",")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"receiptNumber\":\"STANBIC-0001\""))));

        // The check finds it in Fineract, with no payments behind it to add up.
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/41/transactions/external-id/" + posted.key()))
                .willReturn(okJson("{\"id\":5151,\"transactionType\":{\"value\":\"Deposit\"},\"entryType\":\"CREDIT\","
                        + "\"amount\":3068.000000,\"reversed\":false}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/41")).willReturn(okJson(
                "{\"id\":41,\"summary\":{\"accountBalance\":3068.000000}}")));
        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", CLOSED_DAY.toString())
                        .with(admin()))
                .andExpect(status().isOk());
        assertThat(checks.forDate(CLOSED_DAY).orElseThrow().issues()).noneMatch(i -> merchant.equals(i.merchantId()));
        assertThat(checks.unverified(5000)).noneMatch(b -> b.id() == id);
    }

    // --- payouts ---

    @Test
    void aSettlementBatchPaysAMerchantAndBooksTheWithdrawal() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = onlyDue(shop);
        openSettlementAccount(merchant, 51);
        String m = merchant.toString();
        // A booked day: 123,711 collected less 3,711 in fees = 120,000 owed, in the books.
        entry(shop, "MTN", CLOSED_DAY, 123_711, 3_711, 0);
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(6001))));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/51")).willReturn(okJson(
                "{\"id\":51,\"summary\":{\"accountBalance\":120000.000000}}")));
        assertThat(postingJob.runOnce()).isEqualTo(1);
        String second = newUser(UserRole.ADMIN, null);

        // No payout details yet: not payable.
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/payouts/candidates").with(admin()))
                .andExpect(jsonPath("$[?(@.merchantId == '" + m + "')].reason").value(
                        org.hamcrest.Matchers.hasItem("No payout details")))
                .andExpect(jsonPath("$[?(@.merchantId == '" + m + "')].available").value(
                        org.hamcrest.Matchers.hasItem(120_000)));
        createBatch(m).andExpect(status().isConflict());

        // Payout details: validated, then saved (and the change kept with who made it).
        putPayout(m, "{\"method\":\"MTN_WALLET\",\"accountName\":\"Shop Ltd\",\"msisdn\":\"0752123456\"}")
                .andExpect(status().isBadRequest());
        putPayout(m, "{\"method\":\"BANK\",\"accountName\":\"Shop Ltd\",\"bankName\":\"Stanbic\"}")
                .andExpect(status().isBadRequest());
        putPayout(m, "{\"method\":\"BANK\",\"accountName\":\"Shop Ltd\",\"bankName\":\"Stanbic\","
                + "\"bankBranch\":\"Kampala Road\",\"accountNumber\":\"9030 0123 4567\",\"schedule\":\"WEEKLY\","
                + "\"minimumPayout\":100000}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settings.accountNumber").value("903001234567"))
                .andExpect(jsonPath("$.settings.minimumPayout").value(100_000))
                .andExpect(jsonPath("$.settings.updatedBy").value(ADMIN_USER))
                .andExpect(jsonPath("$.available").value(120_000));
        assertThat(jdbc.sql("select count(*) from merchant_payout_settings_history where merchant_id = :m")
                .param("m", merchant).query(Long.class).single()).isEqualTo(1);

        // Proposed with everything available; trimmed to 100,000. The rest stays available.
        String batch = parse(createBatch(m)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.batch.status").value("DRAFT"))
                .andExpect(jsonPath("$.batch.number").value(org.hamcrest.Matchers.startsWith("SB-")))
                .andExpect(jsonPath("$.lines[0].amount").value(120_000))
                .andExpect(jsonPath("$.lines[0].bankName").value("Stanbic"))
                .andReturn().getResponse().getContentAsString()).at("/batch/id").asString();
        String line = lineId(batch);
        setLineAmount(batch, line, 150_000).andExpect(status().isBadRequest());
        setLineAmount(batch, line, 100_000).andExpect(status().isOk())
                .andExpect(jsonPath("$.batch.total").value(100_000));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/payout-settings", m).with(admin()))
                .andExpect(jsonPath("$.available").value(20_000));
        // The same money can't go in a second batch while this one is open.
        createBatch(m).andExpect(status().isConflict());

        // Four eyes: not approved by whoever proposed it.
        mvc.perform(post("/api/admin/settlement-batches/{id}/approve", batch).with(admin()))
                .andExpect(status().isConflict());
        approveAs(second, batch).andExpect(status().isOk())
                .andExpect(jsonPath("$.batch.status").value("APPROVED"));
        String csv = mvc.perform(MockMvcRequestBuilders.get("/api/admin/settlement-batches/{id}/export.csv", batch)
                        .with(admin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(csv).contains("Stanbic", "Kampala Road", "903001234567", ",100000,UGX,");

        // Paid: the batch completes and the withdrawal is booked in Fineract.
        mvc.perform(post("/api/admin/settlement-batches/{id}/lines/{line}/paid", batch, line).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reference\":\"STB-TRF-1\",\"paidOn\":\""
                                + LocalDate.now(ZoneId.of("Africa/Kampala")) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batch.status").value("COMPLETED"))
                .andExpect(jsonPath("$.lines[0].status").value("PAID"))
                .andExpect(jsonPath("$.lines[0].bookingKey").value(org.hamcrest.Matchers.startsWith("po-")));
        fineract.resetRequests();
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/51")).willReturn(okJson(
                "{\"id\":51,\"summary\":{\"accountBalance\":20000.000000}}")));
        assertThat(postingJob.runOnce()).isEqualTo(1);
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/51/transactions?command=withdrawal")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":100000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"paymentTypeId\":"
                        + setup.catalog().orElseThrow().paymentType(PaymentChannel.BANK_TRANSFER) + ",")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"receiptNumber\":\"STB-TRF-1\""))));
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/balance").header("Authorization", shop.bearer()))
                .andExpect(jsonPath("$.balances[0].balance").value(20_000))
                .andExpect(jsonPath("$.balances[0].debits").value(103_711));

        // The check agrees: 120,000 in, 100,000 out.
        String key = parse(mvc.perform(MockMvcRequestBuilders.get("/api/admin/settlement-batches/{id}", batch)
                .with(admin())).andReturn().getResponse().getContentAsString()).at("/lines/0/bookingKey").asString();
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/51/transactions/external-id/" + key))
                .willReturn(okJson("{\"id\":6001,\"transactionType\":{\"value\":\"Withdrawal\"},"
                        + "\"entryType\":\"DEBIT\",\"amount\":100000.000000,\"reversed\":false}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/51/transactions/external-id/"
                + AccountingBookings.key(merchant, SavingsProduct.MERCHANT_SETTLEMENT, "MTN", CLOSED_DAY, 1)))
                .willReturn(okJson("{\"id\":6000,\"transactionType\":{\"value\":\"Deposit\"},"
                        + "\"entryType\":\"CREDIT\",\"amount\":123711.000000,\"reversed\":false}")));
        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", CLOSED_DAY.toString())
                .with(admin())).andExpect(status().isOk());
        assertThat(checks.forDate(CLOSED_DAY).orElseThrow().issues()).noneMatch(i -> merchant.equals(i.merchantId()));

        // The merchant sees its payout, with the account number masked.
        String user = newUser(UserRole.MERCHANT, merchant);
        mvc.perform(MockMvcRequestBuilders.get("/api/ui/portal/payouts")
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settings.accountNumber").value("••••••4567"))
                .andExpect(jsonPath("$.settings.updatedBy").doesNotExist())
                .andExpect(jsonPath("$.available").value(20_000))
                .andExpect(jsonPath("$.items[0].status").value("PAID"))
                .andExpect(jsonPath("$.items[0].reference").value("STB-TRF-1"));

        // Under the minimum: not in an automatic batch. Asked for by name it is; a payout that fails gives the
        // money back, and so does a cancelled batch.
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/payouts/candidates").with(admin()))
                .andExpect(jsonPath("$[?(@.merchantId == '" + m + "')].reason").value(
                        org.hamcrest.Matchers.hasItem("Under the minimum payout")));
        String failing = parse(createBatch(m).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).at("/batch/id").asString();
        approveAs(second, failing).andExpect(status().isOk());
        mvc.perform(post("/api/admin/settlement-batches/{id}/lines/{line}/failed", failing, lineId(failing))
                        .with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Account closed\"}"))
                .andExpect(jsonPath("$.batch.status").value("COMPLETED"))
                .andExpect(jsonPath("$.lines[0].status").value("FAILED"));
        String cancelled = parse(createBatch(m).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).at("/batch/id").asString();
        mvc.perform(post("/api/admin/settlement-batches/{id}/cancel", cancelled).with(admin()))
                .andExpect(jsonPath("$.batch.status").value("CANCELLED"));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/payout-settings", m).with(admin()))
                .andExpect(jsonPath("$.available").value(20_000));
    }

    private ResultActions createBatch(String merchantId) throws Exception {
        return mvc.perform(post("/api/admin/settlement-batches").with(admin()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantIds\":[\"" + merchantId + "\"]}"));
    }

    private ResultActions approveAs(String adminUserId, String batch) throws Exception {
        return mvc.perform(post("/api/ui/admin/settlement-batches/{id}/approve", batch)
                .header("Authorization", "Bearer test-ui-token").header("X-UI-User", adminUserId));
    }

    private String lineId(String batch) throws Exception {
        return parse(mvc.perform(MockMvcRequestBuilders.get("/api/admin/settlement-batches/{id}", batch)
                .with(admin())).andReturn().getResponse().getContentAsString()).at("/lines/0/id").asString();
    }

    private ResultActions putPayout(String merchantId, String body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.put("/api/admin/merchants/{id}/payout-settings", merchantId)
                .with(admin()).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions setLineAmount(String batch, String line, long amount) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.patch("/api/admin/settlement-batches/{id}/lines/{line}", batch, line)
                .with(admin()).contentType(MediaType.APPLICATION_JSON).content("{\"amount\":" + amount + "}"));
    }

    // --- accounts ---

    @Test
    void opensAQueuedAccount() throws Exception {
        UUID merchant = onlyDue(newMerchant("AGGREGATOR", "TEST"));
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(okJson("{\"id\":7}")));
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/settle-" + merchant)).willReturn(okJson(
                "{\"id\":9,\"accountNo\":\"000000009\",\"clientId\":7,\"status\":{\"id\":300,\"value\":\"Active\"}}")));

        assertThat(job.runOnce()).isEqualTo(1);

        var row = accounts.forMerchant(merchant).getFirst();
        assertThat(row.status()).isEqualTo(MerchantAccounts.Status.OPEN);
        assertThat(row.fineractClientId()).isEqualTo(7);
        assertThat(row.fineractAccountId()).isEqualTo(9);
        assertThat(row.fineractAccountNo()).isEqualTo("000000009");
        assertThat(row.openedAt()).isNotNull();
        assertThat(row.lastError()).isNull();
    }

    @Test
    void fineractDownIsRetriedLater() throws Exception {
        UUID merchant = onlyDue(newMerchant("AGGREGATOR", "TEST"));
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant))
                .willReturn(aResponse().withStatus(503)));

        assertThat(job.runOnce()).isZero();

        var row = accounts.forMerchant(merchant).getFirst();
        assertThat(row.status()).isEqualTo(MerchantAccounts.Status.PENDING);
        assertThat(row.attempts()).isEqualTo(1);
        assertThat(row.lastError()).contains("503");
        assertThat(row.nextAttemptAt()).isBetween(Instant.now().plus(Duration.ofSeconds(50)),
                Instant.now().plus(Duration.ofSeconds(70)));

        // An admin who fixed the cause need not wait for the next attempt.
        mvc.perform(post("/api/admin/merchants/{id}/accounting/retry", merchant).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts[0].attempts").value(0));
        assertThat(accounts.forMerchant(merchant).getFirst().nextAttemptAt()).isBeforeOrEqualTo(Instant.now());
    }

    @Test
    void refusedRequestsFailAfterThreeAttemptsAndCanBeRetried() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        UUID merchant = onlyDue(shop);
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(aResponse()
                .withStatus(403).withHeader("Content-Type", "application/json")
                .withBody("{\"developerMessage\":\"Request was understood but caused a domain rule violation.\"}")));

        for (int i = 0; i < 3; i++) {
            makeDue(merchant);
            job.runOnce();
        }

        var row = accounts.forMerchant(merchant).getFirst();
        assertThat(row.status()).isEqualTo(MerchantAccounts.Status.FAILED);
        assertThat(row.attempts()).isEqualTo(3);
        assertThat(row.lastError()).contains("domain rule violation");

        mvc.perform(post("/api/admin/merchants/{id}/accounting/retry", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fineractEnabled").value(true))
                .andExpect(jsonPath("$.setupReady").value(true))
                .andExpect(jsonPath("$.accounts[0].status").value("PENDING"))
                .andExpect(jsonPath("$.accounts[0].attempts").value(0))
                .andExpect(jsonPath("$.accounts[0].lastError").value(
                        "Fineract GET /clients/external-id/" + merchant
                                + " returned 403: Request was understood but caused a domain rule violation."));
    }

    /** Leaves only this merchant's accounts due, so other tests' merchants do not interfere. */
    private UUID onlyDue(TestMerchant shop) {
        UUID merchant = UUID.fromString(shop.id());
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() + interval '1 day' "
                        + "where merchant_id <> :m and status = 'PENDING'")
                .param("m", merchant).update();
        jdbc.sql("update accounting_bookings set next_attempt_at = now() + interval '1 day' "
                        + "where merchant_id <> :m and status = 'PENDING'")
                .param("m", merchant).update();
        return merchant;
    }

    private void makeDue(UUID merchant) {
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() - interval '1 minute' where merchant_id = :m")
                .param("m", merchant).update();
    }
}
