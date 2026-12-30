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
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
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

    @Autowired
    CardDisputes disputes;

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
        assertThat(checks.forDate(CLOSED_DAY).orElseThrow().issues()).noneMatch(i -> merchant.equals(i.merchantId()));
        // Off by one in Fineract, and the check says so.
        balanceInFineract(CARD_ACCOUNT, 999);
        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", CLOSED_DAY.toString())
                .with(admin())).andExpect(status().isOk());
        assertThat(checks.forDate(CLOSED_DAY).orElseThrow().issues())
                .filteredOn(i -> merchant.equals(i.merchantId()))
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
    void refundsAndChargebacksComeOutOfTheCardAccountAndAWriteOffClearsWhatIsLeft() throws Exception {
        TestMerchant shop = cardMerchant();
        UUID merchant = UUID.fromString(shop.id());
        UUID payment = liveCardPayment(merchant, 20_000);
        var catalog = setup.catalog().orElseThrow();
        String ui = adminUser();

        // A refund made at Flutterwave: out of the card account, alone in its batch.
        String refund = parse(mvc.perform(post("/api/admin/payments/{id}/refunds", payment).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":3000,\"reason\":\"Customer returned an item\",\"processorReference\":\"FLW-RF-1\",\"sendToProcessor\":false}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.booked").value(true))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        // A dispute: 5,000 out at once, and its 500 fee as a booking of its own after it.
        String won = parse(mvc.perform(post("/api/admin/payments/{id}/disputes", payment).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"chargebackFee\":500,\"reason\":\"Not received\","
                                + "\"processorReference\":\"FLW-CB-1\",\"respondBy\":\"" + TODAY.plusDays(7) + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.chargebackFee").value(500))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        // Never more than the payment: 20,000 less 3,000 refunded and 5,000 disputed leaves 12,000.
        mvc.perform(post("/api/admin/payments/{id}/refunds", payment).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":12001,\"reason\":\"Too much\"}"))
                .andExpect(status().isConflict());
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/payments/{id}/card-adjustments", payment).with(admin()))
                .andExpect(jsonPath("$.remaining").value(12_000))
                .andExpect(jsonPath("$.refunds.length()").value(1))
                .andExpect(jsonPath("$.disputes.length()").value(1));

        for (int i = 0; i < 3; i++) {
            postingJob.runOnce();
        }
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + CARD_ACCOUNT + "/transactions?command=withdrawal")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":3000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"receiptNumber\":\"FLW-RF-1\"")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"paymentTypeId\":"
                        + catalog.paymentType(PaymentChannel.FLUTTERWAVE_CARD) + ","))));
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":5000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"receiptNumber\":\"FLW-CB-1\""))));
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl", equalTo("savingsaccounts/" + CARD_ACCOUNT + "/charges")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"chargeId\":"
                        + catalog.charge(FeeCharge.CHARGEBACK_FEE) + ",")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"amount\":500"))));

        // Won: the 5,000 comes back (the fee does not), as a deposit once the chargeback is in Fineract.
        mvc.perform(post("/api/ui/admin/disputes/{id}/resolve", won)
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", ui)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"WON\",\"note\":\"Proof of delivery\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WON"));
        mvc.perform(post("/api/admin/disputes/{id}/resolve", won).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"LOST\"}"))
                .andExpect(status().isConflict());
        // A won dispute frees its amount again: a second one of 12,000 + 5,000 fits.
        String lost = parse(mvc.perform(post("/api/admin/payments/{id}/disputes", payment).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":17000,\"reason\":\"Fraud\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.chargebackFee").value(0))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        mvc.perform(post("/api/admin/disputes/{id}/resolve", lost).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"LOST\"}"))
                .andExpect(jsonPath("$.status").value("LOST"));
        fineract.resetRequests();
        for (int i = 0; i < 3; i++) {
            postingJob.runOnce();
        }
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + CARD_ACCOUNT + "/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":5000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"externalId\":\"cbr-"))));

        // 3,000 refunded, 500 fee, 17,000 lost: 20,500 out and nothing in (this payment has no entry here),
        // with nothing in the settlement account to cover it.
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-money", merchant).with(admin()))
                .andExpect(jsonPath("$.balance").value(-20_500))
                .andExpect(jsonPath("$.owed").value(20_500));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/disputes").param("merchantId", merchant.toString())
                        .param("status", "OPEN").with(admin()))
                .andExpect(jsonPath("$.items.length()").value(0));
        String portalUser = users.create("cm-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.MERCHANT, merchant).getId().toString();
        mvc.perform(MockMvcRequestBuilders.get("/api/ui/portal/disputes")
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", portalUser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].openedBy").doesNotExist());

        // Written off: never more than is owed, one waiting at a time, and approved by another admin.
        mvc.perform(post("/api/admin/merchants/{id}/card-write-offs", merchant).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":20501,\"reason\":\"Gone\"}"))
                .andExpect(status().isConflict());
        String writeOff = parse(mvc.perform(post("/api/admin/merchants/{id}/card-write-offs", merchant).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":20500,\"reason\":\"Merchant closed, nothing to recover\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        mvc.perform(post("/api/admin/merchants/{id}/card-write-offs", merchant).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1,\"reason\":\"Again\"}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/admin/card-write-offs/{id}/approve", writeOff).with(admin()))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/ui/admin/card-write-offs/{id}/approve", writeOff)
                        .header("Authorization", "Bearer test-ui-token").header("X-UI-User", ui))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        fineract.resetRequests();
        postingJob.runOnce();
        fineract.verify(postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + CARD_ACCOUNT + "/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":20500")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"paymentTypeId\":"
                        + catalog.paymentType(PaymentChannel.CARD_WRITE_OFF) + ","))));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/merchants/{id}/card-money", merchant).with(admin()))
                .andExpect(jsonPath("$.balance").value(0))
                .andExpect(jsonPath("$.owed").value(0));
        assertThat(refund).isNotBlank();
    }

    @Test
    void aSettlementIsAJournalEntryAndWhatDoesNotMatchIsReported() throws Exception {
        TestMerchant shop = cardMerchant();
        UUID merchant = UUID.fromString(shop.id());
        String ref1 = providerRef(liveCardPayment(merchant, 20_000));
        String ref2 = providerRef(liveCardPayment(merchant, 10_000));
        // Paid five days ago and in no settlement: late.
        UUID late = liveCardPayment(merchant, 7_000);
        jdbc.sql("update payments set completed_at = now() - interval '5 days' where id = :id").param("id", late).update();
        String settlementId = "FLW-SET-" + UUID.randomUUID();
        String lines = "[{\"reference\":\"" + ref1 + "\",\"processorTransactionId\":\"9001\",\"amount\":20000,\"fee\":960},"
                + "{\"reference\":\"" + ref2 + "\",\"amount\":10000,\"fee\":480},"
                + "{\"reference\":\"not-ours\",\"amount\":500,\"fee\":24}]";

        // The net must be what the lines and deductions come to: 30,500 - 1,464 fees - 3,000 refunds = 26,036.
        mvc.perform(post("/api/admin/card-settlements").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"processorSettlementId\":\"" + settlementId + "\",\"settledOn\":\"" + TODAY
                                + "\",\"lines\":" + lines + ",\"refunds\":3000,\"net\":26000}"))
                .andExpect(status().isBadRequest());
        String body = "{\"processorSettlementId\":\"" + settlementId + "\",\"settledOn\":\"" + TODAY + "\",\"lines\":"
                + lines + ",\"refunds\":3000,\"net\":26036,\"bankReference\":\"STB-IN-77\",\"unsettledBalance\":1000}";
        String id = parse(mvc.perform(post("/api/admin/card-settlements").with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.gross").value(30_500))
                .andExpect(jsonPath("$.processorFees").value(1_464))
                .andExpect(jsonPath("$.lineCount").value(3))
                .andExpect(jsonPath("$.unmatchedLines").value(1))
                .andExpect(jsonPath("$.journalStatus").value("PENDING"))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        mvc.perform(post("/api/admin/card-settlements").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict());
        String reference = parse(mvc.perform(MockMvcRequestBuilders.get("/api/admin/card-settlements/{id}", id)
                        .with(admin()))
                .andExpect(jsonPath("$.lines[0].paymentId").isString())
                .andExpect(jsonPath("$.lines[2].paymentId").doesNotExist())
                .andReturn().getResponse().getContentAsString()).at("/journalReference").asString();

        // The journal entry: Dr 1200 26,036 and Dr 5120 1,464, Cr 1120 27,500, with its reference as the
        // Idempotency-Key. The first answer is lost; the retry finds it in Fineract and does not send it again.
        var catalog = setup.catalog().orElseThrow();
        fineract.stubFor(WireMock.post(urlEqualTo("/api/v1/journalentries"))
                .willReturn(WireMock.aResponse().withStatus(503)));
        postingJob.runOnce();
        fineract.verify(postRequestedFor(urlEqualTo("/api/v1/journalentries"))
                .withHeader("Idempotency-Key", equalTo(reference))
                .withRequestBody(matchingJsonPath("$.referenceNumber", equalTo(reference)))
                .withRequestBody(matchingJsonPath("$.officeId", equalTo("1")))
                .withRequestBody(matchingJsonPath("$.debits[?(@.glAccountId == "
                        + catalog.glAccount(GlAccount.SETTLEMENT_BANK) + ")].amount", equalTo("26036")))
                .withRequestBody(matchingJsonPath("$.debits[?(@.glAccountId == "
                        + catalog.glAccount(GlAccount.CARD_PROCESSOR_CHARGES) + ")].amount", equalTo("1464")))
                .withRequestBody(matchingJsonPath("$.credits[0].glAccountId",
                        equalTo(String.valueOf(catalog.glAccount(GlAccount.CARD_PROCESSOR_RECEIVABLE)))))
                .withRequestBody(matchingJsonPath("$.credits[0].amount", equalTo("27500"))));
        fineract.stubFor(get(WireMock.urlPathEqualTo("/api/v1/journalentries"))
                .withQueryParam("manualEntriesOnly", equalTo("true"))
                .willReturn(okJson("{\"totalFilteredRecords\":1,\"pageItems\":[{\"id\":1,\"transactionId\":\"tx-fs-1\","
                        + "\"referenceNumber\":\"" + reference + "\",\"reversed\":false}]}")));
        jdbc.sql("update journal_postings set next_attempt_at = now() where reference = :r").param("r", reference)
                .update();
        fineract.resetRequests();
        postingJob.runOnce();
        fineract.verify(0, postRequestedFor(urlEqualTo("/api/v1/journalentries")));
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/journal-postings").param("status", "POSTED").with(admin()))
                .andExpect(jsonPath("$.items[?(@.reference == '" + reference + "')].fineractTransactionId")
                        .value("tx-fs-1"));

        // The check finds it in Fineract as sent; then, changed by hand, it is reported (with no merchant account).
        stubJournalLines("tx-fs-1", 26_036);
        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", TODAY.toString()).with(admin()))
                .andExpect(status().isOk());
        assertThat(checks.forDate(TODAY).orElseThrow().issues()).noneMatch(i -> reference.equals(i.bookingKey()));
        jdbc.sql("update journal_postings set verified_at = null where reference = :r").param("r", reference).update();
        stubJournalLines("tx-fs-1", 26_000);
        mvc.perform(post("/api/admin/reconciliation/accounting-check").param("date", TODAY.toString()).with(admin()))
                .andExpect(status().isOk());
        assertThat(checks.forDate(TODAY).orElseThrow().issues()).filteredOn(i -> reference.equals(i.bookingKey()))
                .extracting(i -> i.kind() + " " + i.merchantId() + " " + i.expected())
                .containsExactly("AMOUNT_MISMATCH null 27500");

        // The report: the line that is not ours, the late payment, and Flutterwave's last word on what it holds.
        mvc.perform(MockMvcRequestBuilders.get("/api/admin/reconciliation/report").param("date", TODAY.toString())
                        .with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cards.settlementLines[?(@.reference == 'not-ours')].problem")
                        .value("NO_SUCH_PAYMENT"))
                .andExpect(jsonPath("$.cards.unsettled[?(@.paymentId == '" + late + "')].amount").value(7_000))
                .andExpect(jsonPath("$.cards.processorBalance.processorReported").value(1_000))
                .andExpect(jsonPath("$.cards.processorBalance.reportedOn").value(TODAY.toString()));
    }

    private void stubJournalLines(String transactionId, long bank) {
        long fees = 27_500 - bank;
        fineract.stubFor(get(WireMock.urlPathEqualTo("/api/v1/journalentries"))
                .withQueryParam("transactionId", equalTo(transactionId))
                .willReturn(okJson("{\"pageItems\":["
                        + "{\"glAccountCode\":\"1200\",\"entryType\":{\"value\":\"DEBIT\"},\"amount\":" + bank + ",\"reversed\":false},"
                        + "{\"glAccountCode\":\"5120\",\"entryType\":{\"value\":\"DEBIT\"},\"amount\":" + fees + ",\"reversed\":false},"
                        + "{\"glAccountCode\":\"1120\",\"entryType\":{\"value\":\"CREDIT\"},\"amount\":27500,\"reversed\":false}]}")));
    }

    private String providerRef(UUID paymentId) {
        return jdbc.sql("select provider_ref from payments where id = :id").param("id", paymentId)
                .query(String.class).single();
    }

    @Test
    void aRefundTheProcessorFailedIsDepositedBack() throws Exception {
        TestMerchant shop = cardMerchant();
        UUID merchant = UUID.fromString(shop.id());
        UUID payment = liveCardPayment(merchant, 20_000);
        UUID refund = disputes.refund(payment, 4_000, "Returned", "FLW-RF-9", false, "test").id();
        // One made elsewhere is not followed, so nothing puts it back.
        disputes.concludeRefund(refund, payment, false, "failed");
        assertThat(disputes.refunds(payment).getFirst().state()).isEqualTo(CardDisputes.RefundState.RECORDED);
        jdbc.sql("update card_refunds set state = 'IN_PROGRESS' where id = :id").param("id", refund).update();
        disputes.concludeRefund(refund, payment, false, "failed");
        for (int i = 0; i < 3; i++) {
            postingJob.runOnce();
        }
        fineract.verify(1, postRequestedFor(urlEqualTo(BATCH))
                .withRequestBody(matchingJsonPath("$[0].relativeUrl",
                        equalTo("savingsaccounts/" + CARD_ACCOUNT + "/transactions?command=deposit")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"transactionAmount\":4000")))
                .withRequestBody(matchingJsonPath("$[0].body", containing("\"externalId\":\"rfr-"))));
        assertThat(checks.postedNet(merchant, SavingsProduct.MERCHANT_CARD)).isZero();
        assertThat(disputes.forPayment(payment).remaining()).isEqualTo(20_000);
    }

    @Test
    void aTestCardPaymentsRefundIsRecordedAndNeverBooked() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = UUID.fromString(shop.id());
        Payment p = tx.execute(s -> payments.saveAndFlush(Payment.createCard(new Payment.NewCardPayment(merchant,
                ApiEnvironment.TEST, AccountMode.AGGREGATOR, ProviderCode.MOCK, true, 8_000, "UGX",
                "test-card-" + UUID.randomUUID(), UUID.randomUUID().toString(), "hash", null, null, null),
                Instant.now())));
        // Not paid yet: nothing to refund.
        mvc.perform(post("/api/admin/payments/{id}/refunds", p.getId()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1000,\"reason\":\"x\"}"))
                .andExpect(status().isConflict());
        jdbc.sql("update payments set status = 'SUCCESSFUL', completed_at = now() where id = :id")
                .param("id", p.getId()).update();
        mvc.perform(post("/api/admin/payments/{id}/refunds", p.getId()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1000,\"reason\":\"Trying it out\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.booked").value(false));
        assertThat(jdbc.sql("select count(*) from accounting_bookings where merchant_id = :m").param("m", merchant)
                .query(Long.class).single()).isZero();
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

    /** A successful LIVE card payment, made by hand: no real card processor exists yet. No entry of its own. */
    private UUID liveCardPayment(UUID merchant, long amount) {
        Payment p = tx.execute(s -> payments.saveAndFlush(Payment.createCard(new Payment.NewCardPayment(merchant,
                ApiEnvironment.TEST, AccountMode.AGGREGATOR, ProviderCode.FLUTTERWAVE, false, amount, "UGX",
                "live-card-" + UUID.randomUUID(), UUID.randomUUID().toString(), "hash", null, null, null),
                Instant.now())));
        jdbc.sql("update payments set environment = 'LIVE', status = 'SUCCESSFUL', completed_at = now() where id = :id")
                .param("id", p.getId()).update();
        return p.getId();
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
