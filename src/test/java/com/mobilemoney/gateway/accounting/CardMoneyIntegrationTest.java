package com.mobilemoney.gateway.accounting;

import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.accounting.fineract.FineractStubs;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.PaymentFinalized;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.settlement.SettlementBatches;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/**
 * Card money in the books (docs/accounting-design.md 10.6, 10.7): card payments booked per day on the merchant's
 * card account, then released to its settlement account after the holdback, keeping the reserve; and a cover when
 * the card account is overdrawn. Fineract is a WireMock stand-in that never answers balance reads, so every
 * figure here is the gateway's own (all of it "pending").
 */
class CardMoneyIntegrationTest extends IntegrationTest {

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

    static final String BATCH = "/api/v1/batches?enclosingTransaction=true";
    static final ZoneId KAMPALA = ZoneId.of("Africa/Kampala");
    static final LocalDate TODAY = LocalDate.now(KAMPALA);
    /** Outside the 2-day holdback, inside the 120-day reserve. */
    static final LocalDate CLOSED_DAY = TODAY.minusDays(2);
    static final long CARD_ACCOUNT = 61;
    static final long SETTLEMENT_ACCOUNT = 62;

    @Autowired
    MerchantAccountsJob accountsJob;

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
    SettlementBatches settlement;

    @Autowired
    ApplicationEventPublisher events;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    UserService users;

    @Autowired
    AccountingCheckResults checks;

    @BeforeEach
    void setUp() {
        fineract.resetAll();
        FineractStubs.alreadySetUp(fineract);
        setup.ensureSetUp();
        assertThat(setup.catalog()).isPresent();
        // Only this test's merchant is worked on: park everyone else's accounts and bookings.
        jdbc.sql("update fineract_merchant_accounts set status = 'FAILED' where product = 'MERCHANT_CARD'").update();
        fineract.stubFor(WireMock.post(urlEqualTo(BATCH)).willReturn(okJson(okBatch(9100))));
    }

    @Test
    void aLiveCardPaymentIsAnEntryOnTheCardAccountWhateverTheMerchantsMode() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        UUID merchant = UUID.fromString(shop.id());
        // No real card processor exists yet, so a LIVE card payment is made by hand: as the Flutterwave adapter
        // will make it, then marked successful.
        Payment p = tx.execute(s -> payments.saveAndFlush(Payment.createCard(new Payment.NewCardPayment(merchant,
                ApiEnvironment.TEST, AccountMode.AGGREGATOR, ProviderCode.FLUTTERWAVE, false, 20_000, "UGX",
                "live-card-" + UUID.randomUUID(), UUID.randomUUID().toString(), "hash", null, null, null),
                Instant.now())));
        jdbc.sql("update payments set environment = 'LIVE', status = 'SUCCESSFUL', completed_at = now() where id = :id")
                .param("id", p.getId()).update();
        tx.executeWithoutResult(s -> events.publishEvent(new PaymentFinalized(p.getId(), merchant,
                PaymentStatus.PENDING, PaymentStatus.SUCCESSFUL, ProviderCode.FLUTTERWAVE, ApiEnvironment.LIVE, false,
                Instant.now(), Instant.now())));

        AccountingEntries.Entry e = entries.forPayment(p.getId()).orElseThrow();
        assertThat(e.kind()).isEqualTo(AccountingEntries.Kind.CARD_PAYMENT);
        assertThat(e.product()).isEqualTo(SavingsProduct.MERCHANT_CARD);
        assertThat(e.provider()).isEqualTo(ProviderCode.FLUTTERWAVE);
        assertThat(e.amount()).isEqualTo(20_000);
        assertThat(e.fee()).isEqualTo(1_100); // 5.5%
        assertThat(e.valueDate()).isEqualTo(TODAY);
    }

    @Test
    void cardMoneyIsBookedPerDayThenReleasedAfterTheHoldbackKeepingTheReserve() throws Exception {
        TestMerchant shop = cardMerchant();
        UUID merchant = UUID.fromString(shop.id());
        // Two days ago: 10,000 net, past the holdback; 10% of it is kept as the reserve.
        cardEntry(shop, CLOSED_DAY, 10_550, 550);
        // Today: 5,000 net, held in full.
        cardEntry(shop, TODAY, 5_275, 275);
        var catalog = setup.catalog().orElseThrow();

        // The closed day is booked, today's release is queued, and both are sent (the release's deposit waits).
        assertThat(postingJob.runOnce()).isEqualTo(2);
        String dayKey = AccountingBookings.key(merchant, SavingsProduct.MERCHANT_CARD, "FLUTTERWAVE", CLOSED_DAY, 1);
        assertThat(dayKey).contains("-CW1-");
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + CARD_ACCOUNT + "/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":10550")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"externalId\":\"" + dayKey + "\"")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"paymentTypeId\":"
                        + catalog.paymentType(PaymentChannel.FLUTTERWAVE_CARD) + ",")))
                .withRequestBody(matchingJsonPath("$[1].body", containing("\"chargeId\":"
                        + catalog.charge(FeeCharge.CARD_FEE) + ",")))
                .withRequestBody(matchingJsonPath("$[1].body", containing("\"amount\":550"))));
        // 15,000 held, less 5,000 held back and 1,000 reserve: 9,000 released. The withdrawal goes alone.
        String releaseKey = releaseKey(merchant);
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + CARD_ACCOUNT + "/transactions?command=withdrawal")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":9000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"externalId\":\"" + releaseKey + "\"")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"paymentTypeId\":"
                        + catalog.paymentType(PaymentChannel.CARD_RELEASE) + ","))));
        fineract.verify(0, postRequestedFor(urlEqualTo(BATCH)).withRequestBody(matchingJsonPath("$[0].relativeUrl",
                equalTo("savingsaccounts/" + SETTLEMENT_ACCOUNT + "/transactions?command=deposit"))));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-money", merchant).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.recent[0].status").value("HALF_WAY"));

        // Next run: the deposit into the settlement account, now that the withdrawal is in Fineract.
        fineract.resetRequests();
        assertThat(postingJob.runOnce()).isEqualTo(1);
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + SETTLEMENT_ACCOUNT + "/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":9000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"externalId\":\"" + releaseKey + "-in\""))));

        // Once a day: nothing more today.
        fineract.resetRequests();
        assertThat(postingJob.runOnce()).isZero();
        assertThat(jdbc.sql("select count(*) from accounting_bookings where merchant_id = :m and kind = 'CARD_RELEASE'")
                .param("m", merchant).query(Long.class).single()).isEqualTo(1);

        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-money", merchant).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(6_000))
                .andExpect(jsonPath("$.holdback").value(5_000))
                .andExpect(jsonPath("$.reserve").value(1_000))
                .andExpect(jsonPath("$.releasable").value(0))
                .andExpect(jsonPath("$.owed").value(0))
                .andExpect(jsonPath("$.terms.terms.holdbackDays").value(2))
                .andExpect(jsonPath("$.recent[0].kind").value("CARD_RELEASE"))
                .andExpect(jsonPath("$.recent[0].amount").value(9_000))
                .andExpect(jsonPath("$.recent[0].status").value("POSTED"));
        mvc.perform(MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/balances", merchant)
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", adminUser()))
                .andExpect(jsonPath("$.accounts[?(@.product == 'MERCHANT_CARD')].balance").value(6_000))
                .andExpect(jsonPath("$.accounts[?(@.product == 'MERCHANT_SETTLEMENT')].balance").value(9_000));
        // The card payments are on the card statement.
        mvc.perform(MockMvcRequestBuilders.get("/api/ui/admin/merchants/{id}/statement", merchant)
                        .param("product", "MERCHANT_CARD")
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", adminUser()))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.totals.net").value(15_000));

        // The daily check agrees when Fineract has what was posted: the card account 10,000 in and 9,000 out,
        // the settlement account 9,000 in.
        transactionInFineract(CARD_ACCOUNT, dayKey, "Deposit", "CREDIT", 10_550);
        transactionInFineract(CARD_ACCOUNT, releaseKey, "Withdrawal", "DEBIT", 9_000);
        transactionInFineract(SETTLEMENT_ACCOUNT, releaseKey + "-in", "Deposit", "CREDIT", 9_000);
        balanceInFineract(CARD_ACCOUNT, 1_000);
        balanceInFineract(SETTLEMENT_ACCOUNT, 9_000);
        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", CLOSED_DAY.toString())
                .with(admin())).andExpect(status().isOk());
        assertThat(checks.forDate(CLOSED_DAY).orElseThrow().issues()).noneMatch(i -> i.merchantId().equals(merchant));
        // Off by one in Fineract, and the check says so.
        balanceInFineract(CARD_ACCOUNT, 999);
        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", CLOSED_DAY.toString())
                .with(admin())).andExpect(status().isOk());
        assertThat(checks.forDate(CLOSED_DAY).orElseThrow().issues())
                .filteredOn(i -> i.merchantId().equals(merchant))
                .extracting(i -> i.kind() + " " + i.product() + " " + i.expected() + " " + i.actual())
                .containsExactly("BALANCE_MISMATCH MERCHANT_CARD 1000 999");
    }

    private void transactionInFineract(long account, String key, String type, String entryType, long amount) {
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/" + account + "/transactions/external-id/" + key))
                .willReturn(okJson("{\"id\":" + (7000 + amount % 997) + ",\"transactionType\":{\"value\":\"" + type
                        + "\"},\"entryType\":\"" + entryType + "\",\"amount\":" + amount + ".000000,\"reversed\":false}")));
    }

    private void balanceInFineract(long account, long balance) {
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/" + account)).willReturn(okJson(
                "{\"id\":" + account + ",\"summary\":{\"accountBalance\":" + balance + ".000000}}")));
    }

    @Test
    void anOverdrawnCardAccountIsCoveredFromTheSettlementAccountAsFarAsItAllows() throws Exception {
        TestMerchant shop = cardMerchant();
        UUID merchant = UUID.fromString(shop.id());
        // As after a chargeback larger than what was held: the card account is 3,000 overdrawn, and 2,000 is
        // available for payout.
        recordBalance(merchant, SavingsProduct.MERCHANT_CARD, -3_000);
        recordBalance(merchant, SavingsProduct.MERCHANT_SETTLEMENT, 2_000);
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-money", merchant).with(admin()))
                .andExpect(jsonPath("$.owed").value(3_000))
                .andExpect(jsonPath("$.releasable").value(0));

        assertThat(postingJob.runOnce()).isEqualTo(1);
        String coverKey = "cv-" + TODAY.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) + "-"
                + releaseKey(merchant).substring(12);
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + SETTLEMENT_ACCOUNT + "/transactions?command=withdrawal")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":2000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"externalId\":\"" + coverKey + "\""))));
        // Nothing is left to pay out while the cover is on its way.
        assertThat(settlement.available(merchant)).isZero();

        assertThat(postingJob.runOnce()).isEqualTo(1);
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + CARD_ACCOUNT + "/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"externalId\":\"" + coverKey + "-in\""))));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-money", merchant).with(admin()))
                .andExpect(jsonPath("$.balance").value(-1_000))
                .andExpect(jsonPath("$.owed").value(1_000))
                .andExpect(jsonPath("$.recent[0].kind").value("CARD_COVER"))
                .andExpect(jsonPath("$.recent[0].status").value("POSTED"));
    }

    @Test
    void adminsSetAMerchantsOwnHoldbackAndReserve() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");

        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-terms", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.terms.holdbackDays").value(2))
                .andExpect(jsonPath("$.terms.reserveBps").value(1000))
                .andExpect(jsonPath("$.terms.reserveDays").value(120))
                .andExpect(jsonPath("$.custom").value(false));
        // At least a day is always held back.
        mvc.perform(put("/api/admin/merchants/{id}/card-terms", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdbackDays\":0,\"reserveBps\":0,\"reserveDays\":0}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/ui/admin/merchants/{id}/card-terms", shop.id())
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", adminUser())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdbackDays\":7,\"reserveBps\":500,\"reserveDays\":90}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.terms.holdbackDays").value(7))
                .andExpect(jsonPath("$.terms.reserveBps").value(500))
                .andExpect(jsonPath("$.custom").value(true))
                .andExpect(jsonPath("$.platformDefault.holdbackDays").value(2));
        mvc.perform(delete("/api/admin/merchants/{id}/card-terms", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.terms.holdbackDays").value(2))
                .andExpect(jsonPath("$.custom").value(false));
    }

    // --- helpers ---

    /** A merchant taking cards, with its card and settlement accounts open in Fineract. */
    private TestMerchant cardMerchant() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = UUID.fromString(shop.id());
        mvc.perform(patch("/api/admin/merchants/{id}", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardsEnabled\":true}"))
                .andExpect(status().isOk());
        fineract.stubFor(get(urlEqualTo("/api/v1/clients/external-id/" + merchant)).willReturn(okJson("{\"id\":7}")));
        stubAccount("card-" + merchant, CARD_ACCOUNT);
        stubAccount("settle-" + merchant, SETTLEMENT_ACCOUNT);
        // Only this merchant's accounts and bookings are due.
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() + interval '1 day' "
                + "where merchant_id <> :m and status = 'PENDING'").param("m", merchant).update();
        jdbc.sql("update accounting_bookings set next_attempt_at = now() + interval '1 day' "
                + "where merchant_id <> :m and status = 'PENDING'").param("m", merchant).update();
        jdbc.sql("update fineract_merchant_accounts set next_attempt_at = now() - interval '1 minute' "
                + "where merchant_id = :m").param("m", merchant).update();
        accountsJob.runOnce();
        assertThat(accounts.forMerchant(merchant)).extracting(MerchantAccounts.Row::status)
                .containsOnly(MerchantAccounts.Status.OPEN).hasSize(2);
        return shop;
    }

    private void stubAccount(String externalId, long id) {
        fineract.stubFor(get(urlEqualTo("/api/v1/savingsaccounts/external-id/" + externalId)).willReturn(okJson(
                "{\"id\":" + id + ",\"accountNo\":\"00000000" + id
                        + "\",\"clientId\":7,\"status\":{\"id\":300,\"value\":\"Active\"}}")));
    }

    /** A card payment's entry, as {@link AccountingEntries} records a LIVE one. */
    private void cardEntry(TestMerchant shop, LocalDate day, long amount, long fee) throws Exception {
        UUID merchant = UUID.fromString(shop.id());
        UUID paymentId = successfulTestPayment(shop);
        jdbc.sql("""
                        insert into accounting_entries (kind, merchant_id, product, payment_id, provider, amount, fee,
                                                        vat, currency, value_date, created_at)
                        values ('CARD_PAYMENT', :m, 'MERCHANT_CARD', :p, 'FLUTTERWAVE', :amount, :fee, 0, 'UGX', :day,
                                now())
                        """)
                .param("m", merchant).param("p", paymentId).param("amount", amount).param("fee", fee)
                .param("day", java.sql.Date.valueOf(day))
                .update();
    }

    /** Any successful payment for the entry to point at (a TEST one, so it has no entry of its own). */
    private UUID successfulTestPayment(TestMerchant shop) throws Exception {
        String id = parse(mvc.perform(post("/api/v1/payments").header("Authorization", shop.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"card-"
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(
                payments.findById(UUID.fromString(id)).orElseThrow().getFeeAmount()).isNotNull());
        return UUID.fromString(id);
    }

    private void recordBalance(UUID merchant, SavingsProduct product, long balance) {
        MerchantAccounts.Row row = accounts.forMerchant(merchant).stream().filter(a -> a.product() == product)
                .findFirst().orElseThrow();
        accounts.recordBalance(row.id(), balance, Instant.now());
    }

    private static String releaseKey(UUID merchant) {
        String sample = AccountingBookings.key(merchant, SavingsProduct.MERCHANT_CARD, "FLUTTERWAVE", TODAY, 1);
        // Same day and merchant parts as a day booking key: <yyyymmdd>-CW1-<merchant>.
        return "rl-" + sample.substring(0, 8) + "-" + sample.substring(sample.indexOf("-CW1-") + 5);
    }

    private String adminUser() {
        return users.create("cm-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.ADMIN, null).getId().toString();
    }

    /** Five successful batch responses: the first one's resourceId is {@code tx}. */
    private static String okBatch(long tx) {
        StringBuilder sb = new StringBuilder("[{\"requestId\":1,\"statusCode\":200,\"headers\":[],\"body\":"
                + "\"{\\\"resourceId\\\":" + tx + "}\"}");
        for (int i = 2; i <= 5; i++) {
            sb.append(",{\"requestId\":").append(i).append(",\"statusCode\":200,\"headers\":[],\"body\":\"{}\"}");
        }
        return sb.append("]").toString();
    }
}
