package com.mobilemoney.gateway.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.accounting.JournalPostings;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.settlement.SettlementBatches;

/**
 * MTN and Airtel statements: imported, matched to payments, booked (one journal entry per statement), reported; and
 * payouts waiting for them when {@code require-statement} is on (it is, in this test).
 */
class ProviderStatementsIntegrationTest extends IntegrationTest {

    static final LocalDate TODAY = LocalDate.now(ZoneId.of("Africa/Kampala"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.settlement.require-statement", () -> "true");
        // Airtel's export, as a provider might lay it out.
        registry.add("gateway.statements.airtel.delimiter", () -> ";");
        registry.add("gateway.statements.airtel.columns.transaction-id", () -> "Txn ID");
        registry.add("gateway.statements.airtel.columns.external-id", () -> "Reference");
        registry.add("gateway.statements.airtel.columns.kind", () -> "Type");
        registry.add("gateway.statements.airtel.columns.amount", () -> "Amount (UGX)");
        registry.add("gateway.statements.airtel.columns.fee", () -> "Charge");
        registry.add("gateway.statements.airtel.columns.occurred-at", () -> "Date");
        registry.add("gateway.statements.airtel.columns.description", () -> "Details");
        registry.add("gateway.statements.airtel.kinds.CREDIT", () -> "Collection");
        registry.add("gateway.statements.airtel.kinds.TRANSFER_OUT", () -> "Sweep");
        registry.add("gateway.statements.airtel.date-format", () -> "dd/MM/yyyy HH:mm");
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PaymentRepository payments;

    @Autowired
    JournalPostings journals;

    @Autowired
    SettlementBatches settlement;

    @Test
    void anMtnStatementIsMatchedBookedAndReported() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        String byTx = livePayment(shop, "MTN", 5_000, "MTN-TX-" + UUID.randomUUID());
        String byExternal = livePayment(shop, "MTN", 3_000, null);
        String differs = livePayment(shop, "MTN", 2_000, "MTN-TX-" + UUID.randomUUID());
        String missing = livePayment(shop, "MTN", 900, "MTN-TX-" + UUID.randomUUID());
        String txByTx = txOf(byTx);
        String txDiffers = txOf(differs);
        String unknown = "MTN-X-" + UUID.randomUUID();
        String lines = """
                [{"transactionId":"%s","kind":"CREDIT","amount":5000,"fee":50,"occurredAt":"%sT08:00:00Z"},
                 {"transactionId":"MTN-B-%s","externalId":"%s","kind":"CREDIT","amount":3000,"occurredAt":"%sT08:05:00Z"},
                 {"transactionId":"%s","kind":"CREDIT","amount":2500,"occurredAt":"%sT08:10:00Z"},
                 {"transactionId":"%s","kind":"CREDIT","amount":700,"occurredAt":"%sT09:00:00Z","description":"Unknown sender"},
                 {"transactionId":"MTN-D-%s","kind":"DEBIT","amount":400,"occurredAt":"%sT10:00:00Z"},
                 {"transactionId":"MTN-T-%s","kind":"TRANSFER_OUT","amount":6000,"occurredAt":"%sT11:00:00Z"},
                 {"transactionId":"MTN-F-%s","kind":"FEE","amount":10,"occurredAt":"%sT23:00:00Z"}]
                """.formatted(txByTx, TODAY, UUID.randomUUID(), byExternal, TODAY, txDiffers, TODAY, unknown, TODAY,
                UUID.randomUUID(), TODAY, UUID.randomUUID(), TODAY, UUID.randomUUID(), TODAY);

        // 1,000 + in 11,200 - out 6,460 (debit, transfer, fee line and the 50 fee) = 5,740.
        statement("MTN", 1_000, 5_000, lines).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("5740")));
        JsonNode imported = parse(statement("MTN", 1_000, 5_740, lines)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        JsonNode s = imported.at("/statement");
        assertThat(s.at("/lineCount").asInt()).isEqualTo(7);
        assertThat(s.at("/matched").asInt()).isEqualTo(2);
        assertThat(s.at("/amountDiffers").asInt()).isEqualTo(1);
        assertThat(s.at("/unmatched").asInt()).isEqualTo(2);
        assertThat(s.at("/fees").asLong()).isEqualTo(60);
        assertThat(s.at("/transfersOut").asLong()).isEqualTo(6_000);
        assertThat(s.at("/unexplainedIn").asLong()).isEqualTo(1_200); // the unknown 700 and 500 more than paid
        assertThat(s.at("/unexplainedOut").asLong()).isEqualTo(400);

        // One journal entry, net per account: suspense +800, fees 60, the bank 6,000 swept in.
        JournalPostings.Posting je = journals.list(null, 50).stream()
                .filter(j -> j.reference().equals(s.at("/journalReference").asString())).findFirst().orElseThrow();
        assertThat(je.kind()).isEqualTo(JournalPostings.Kind.PROVIDER_STATEMENT);
        assertThat(je.lines()).containsExactlyInAnyOrder(
                new FineractJournal.Line(GlAccount.MTN_COLLECTION_WALLET, FineractJournal.Side.CREDIT, 5_260),
                new FineractJournal.Line(GlAccount.ACCOUNTING_SUSPENSE, FineractJournal.Side.CREDIT, 800),
                new FineractJournal.Line(GlAccount.MTN_PROVIDER_CHARGES, FineractJournal.Side.DEBIT, 60),
                new FineractJournal.Line(GlAccount.SETTLEMENT_BANK, FineractJournal.Side.DEBIT, 6_000));

        // An overlapping statement: the line already imported is skipped, not counted twice.
        String overlap = """
                [{"transactionId":"%s","kind":"CREDIT","amount":5000,"fee":50,"occurredAt":"%sT08:00:00Z"}]
                """.formatted(txByTx, TODAY);
        statement("MTN", 5_740, 10_690, overlap).andExpect(status().isCreated())
                .andExpect(jsonPath("$.skipped").value(1))
                .andExpect(jsonPath("$.statement.lineCount").value(0));

        mvc.perform(get("/api/admin/reconciliation/report").param("date", TODAY.toString()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statements.lines[?(@.transactionId == '" + unknown + "')].status")
                        .value("UNMATCHED"))
                .andExpect(jsonPath("$.statements.lines[?(@.transactionId == '" + txDiffers + "')].status")
                        .value("AMOUNT_DIFFERS"))
                .andExpect(jsonPath("$.statements.notOnStatement[?(@.paymentId == '" + missing + "')].amount")
                        .value(900))
                .andExpect(jsonPath("$.statements.wallets[?(@.provider == 'MTN')].statementClosing")
                        .value(org.hamcrest.Matchers.hasItem(10_690)));
        mvc.perform(get("/api/admin/provider-statements/{id}", s.at("/id").asString()).with(admin()))
                .andExpect(jsonPath("$.lines[?(@.transactionId == '" + txByTx + "')].paymentId").value(byTx));
    }

    @Test
    void anAirtelExportIsReadInItsOwnLayout() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        String paid = livePayment(shop, "AIRTEL", 12_000, "AIR-" + UUID.randomUUID());
        String ref = jdbc.queryForObject("select replace(provider_ref, '-', '') from payments where id = ?::uuid",
                String.class, paid);
        String date = TODAY.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"));
        String csv = "Txn ID;Reference;Type;Amount (UGX);Charge;Date;Details\n"
                + "AIR-NEW-" + UUID.randomUUID() + ";" + ref + ";Collection;\"12,000.00\";120;" + date
                + " 09:30;\"Payment; order 7\"\n"
                + "AIR-SW-" + UUID.randomUUID() + ";;Sweep;8000;0;" + date + " 18:00;To Stanbic\n";
        mvc.perform(multipart("/api/admin/provider-statements/csv")
                        .file(new MockMultipartFile("file", "airtel.csv", "text/csv", csv.getBytes()))
                        .param("provider", "AIRTEL").param("periodFrom", TODAY.toString())
                        .param("periodTo", TODAY.toString()).param("openingBalance", "0")
                        .param("closingBalance", "3880").with(admin()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.statement.source").value("CSV"))
                .andExpect(jsonPath("$.statement.fileName").value("airtel.csv"))
                .andExpect(jsonPath("$.statement.matched").value(1))
                .andExpect(jsonPath("$.statement.transfersOut").value(8_000))
                .andExpect(jsonPath("$.statement.fees").value(120));
        // A row that cannot be read names its row, and nothing is imported.
        String bad = "Txn ID;Reference;Type;Amount (UGX);Charge;Date;Details\nX;;Collection;abc;0;" + date + " 09:30;x\n";
        mvc.perform(multipart("/api/admin/provider-statements/csv")
                        .file(new MockMultipartFile("file", "bad.csv", "text/csv", bad.getBytes()))
                        .param("provider", "AIRTEL").param("periodFrom", TODAY.toString())
                        .param("periodTo", TODAY.toString()).param("openingBalance", "0")
                        .param("closingBalance", "0").with(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("Row 2")));
    }

    @Test
    void anUploadWithoutItsFileOrProviderNamesWhatIsMissing() throws Exception {
        mvc.perform(multipart("/api/admin/provider-statements/csv")
                        .param("provider", "MTN").param("periodFrom", TODAY.toString())
                        .param("periodTo", TODAY.toString()).param("openingBalance", "0")
                        .param("closingBalance", "0").with(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.file").value("is required"));
        mvc.perform(multipart("/api/admin/provider-statements/csv")
                        .file(new MockMultipartFile("file", "mtn.csv", "text/csv", "x".getBytes()))
                        .param("periodFrom", TODAY.toString()).param("periodTo", TODAY.toString())
                        .param("openingBalance", "0").param("closingBalance", "0").with(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.provider").value("is required"));
    }

    @Test
    void mobileMoneyIsPaidOutOnlyOnceTheStatementShowsIt() throws Exception {
        TestMerchant shop = newMerchant("AGGREGATOR", "TEST");
        UUID merchant = UUID.fromString(shop.id());
        String a = livePayment(shop, "MTN", 10_000, "MTN-TX-" + UUID.randomUUID());
        String b = livePayment(shop, "MTN", 4_000, "MTN-TX-" + UUID.randomUUID());
        entry(merchant, a, 10_000, 300);
        entry(merchant, b, 4_000, 120);
        // The books (as last read from Fineract) hold both, net of fees.
        jdbc.update("update fineract_merchant_accounts set status = 'OPEN', fineract_account_id = 1, "
                + "fineract_balance = 13580, balance_synced_at = now(), opened_at = now() "
                + "where merchant_id = ?::uuid and product = 'MERCHANT_SETTLEMENT'", merchant);
        assertThat(settlement.available(merchant)).isZero();

        statement("MTN", 0, 10_000, """
                [{"transactionId":"%s","kind":"CREDIT","amount":10000,"occurredAt":"%sT08:00:00Z"}]
                """.formatted(txOf(a), TODAY)).andExpect(status().isCreated());
        // Only what reached the wallet: 10,000 less its 300 fee.
        assertThat(settlement.available(merchant)).isEqualTo(9_700);
    }

    // --- helpers ---

    private org.springframework.test.web.servlet.ResultActions statement(String provider, long opening, long closing,
                                                                         String lines) throws Exception {
        return mvc.perform(post("/api/admin/provider-statements").with(admin()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"provider":"%s","periodFrom":"%s","periodTo":"%s","openingBalance":%d,"closingBalance":%d,
                         "lines":%s}
                        """.formatted(provider, TODAY.minusDays(1), TODAY, opening, closing, lines)));
    }

    /** A successful payment made LIVE and real by hand (the mock only makes TEST ones), completed now. */
    private String livePayment(TestMerchant shop, String provider, long amount, String providerTransactionId)
            throws Exception {
        String id = parse(mvc.perform(post("/api/v1/payments").header("Authorization", shop.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":" + amount + ",\"msisdn\":\"0772123456\",\"merchantReference\":\"st-"
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(
                payments.findById(UUID.fromString(id)).orElseThrow().getFeeAmount()).isNotNull());
        jdbc.update("update payments set environment = 'LIVE', simulated = false, provider = ?, "
                + "provider_transaction_id = ?, completed_at = now() where id = ?::uuid", provider,
                providerTransactionId, id);
        return id;
    }

    private void entry(UUID merchant, String paymentId, long amount, long fee) {
        jdbc.update("insert into accounting_entries (kind, merchant_id, product, payment_id, provider, amount, fee, vat, "
                + "currency, value_date, created_at) values ('AGGREGATOR_PAYMENT', ?, 'MERCHANT_SETTLEMENT', ?::uuid, "
                + "'MTN', ?, ?, 0, 'UGX', ?, now())", merchant, paymentId, amount, fee, java.sql.Date.valueOf(TODAY));
    }

    private String txOf(String paymentId) {
        return jdbc.queryForObject("select provider_transaction_id from payments where id = ?::uuid", String.class,
                paymentId);
    }
}
