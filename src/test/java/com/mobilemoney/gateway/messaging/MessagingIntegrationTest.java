package com.mobilemoney.gateway.messaging;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.billing.InvoiceReminders;
import com.mobilemoney.gateway.billing.efris.EfrisSubmissions;

/**
 * Email and SMS providers set under Settings (saved only after a test message), invoice reminders through them,
 * and invoices fiscalised with EFRIS (simulated here).
 */
class MessagingIntegrationTest extends IntegrationTest {

    static final WireMockServer africasTalking = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final FakeSmtpServer smtp;

    static {
        africasTalking.start();
        try {
            smtp = new FakeSmtpServer();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.efris.mode", () -> "SIMULATED");
    }

    @AfterAll
    static void stop() throws Exception {
        africasTalking.stop();
        smtp.close();
    }

    static final String SENT = """
            {"SMSMessageData":{"Message":"Sent to 1/1 Total Cost: UGX 35","Recipients":[{"statusCode":101,
             "number":"+256772123456","status":"Success","cost":"UGX 35.0000","messageId":"ATXid_1"}]}}
            """;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Notifications notifications;

    @Autowired
    InvoiceReminders reminders;

    @Autowired
    EfrisSubmissions efris;

    @Autowired
    com.mobilemoney.gateway.user.UserService users;

    @BeforeEach
    void setUp() {
        africasTalking.resetAll();
        smtp.messages.clear();
        smtp.refuseLogins = false;
    }

    @Test
    void anSmsProviderIsSavedOnlyOnceATestMessageWentThrough() throws Exception {
        String body = """
                {"provider":"AFRICAS_TALKING","settings":{"username":"sandbox","sender-id":"GATEWAY",
                 "base-url":"%s"},"secret":"at-api-key","testRecipient":"0772123456"}
                """.formatted(africasTalking.baseUrl());
        // Africa's Talking refuses the key: not saved.
        africasTalking.stubFor(post(urlEqualTo("/version1/messaging")).willReturn(aResponse().withStatus(401)));
        mvc.perform(put("/api/admin/messaging/SMS").with(admin()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CONNECTION_CHECK_FAILED"));
        mvc.perform(get("/api/admin/messaging").with(admin()))
                .andExpect(jsonPath("$.sms.source").value("ENVIRONMENT"))
                .andExpect(jsonPath("$.sms.provider").value("NONE"));

        africasTalking.stubFor(post(urlEqualTo("/version1/messaging")).willReturn(okJson(SENT)));
        mvc.perform(put("/api/admin/messaging/SMS").with(admin()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("AFRICAS_TALKING"))
                .andExpect(jsonPath("$.source").value("CONSOLE"))
                .andExpect(jsonPath("$.secretSet").value(true))
                .andExpect(jsonPath("$.secret").doesNotExist())
                .andExpect(jsonPath("$.settings['sender-id']").value("GATEWAY"));
        africasTalking.verify(postRequestedFor(urlEqualTo("/version1/messaging"))
                .withHeader("apiKey", equalTo("at-api-key"))
                .withRequestBody(containing("username=sandbox"))
                .withRequestBody(containing("to=%2B256772123456"))
                .withRequestBody(containing("from=GATEWAY")));
        // The secret is never shown, nor kept in the history.
        String all = mvc.perform(get("/api/admin/messaging/changes").with(admin()))
                .andExpect(jsonPath("$[0].channel").value("SMS"))
                .andExpect(jsonPath("$[0].secretChanged").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(all).doesNotContain("at-api-key");
        // A provider of the other channel is refused.
        mvc.perform(put("/api/admin/messaging/SMS").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provider\":\"SMTP\",\"settings\":{\"host\":\"x\"},\"testRecipient\":\"a@b.c\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void emailGoesOverSmtpAndALoginItRefusesIsNotSaved() throws Exception {
        String body = """
                {"provider":"SMTP","settings":{"host":"localhost","port":"%d","username":"mailer","start-tls":"false",
                 "from-address":"billing@gateway.example","from-name":"Gateway billing"},"secret":"smtp-pass",
                 "testRecipient":"finance@shop.example"}
                """.formatted(smtp.port());
        smtp.refuseLogins = true;
        mvc.perform(put("/api/admin/messaging/EMAIL").with(admin()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnprocessableContent());
        smtp.refuseLogins = false;
        mvc.perform(put("/api/admin/messaging/EMAIL").with(admin()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("SMTP"));
        assertThat(smtp.messages).anySatisfy(m -> assertThat(m)
                .contains("To: finance@shop.example").contains("Gateway billing").contains("Test message"));

        // Back to the environment's (none): nothing is sent, messages are kept as SKIPPED.
        mvc.perform(delete("/api/admin/messaging/EMAIL").with(admin()))
                .andExpect(jsonPath("$.source").value("ENVIRONMENT"))
                .andExpect(jsonPath("$.provider").value("NONE"));
    }

    @Test
    void anUnpaidInvoiceIsRemindedOncePerStageByEmailAndSms() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Kampala"));
        africasTalking.stubFor(post(urlEqualTo("/version1/messaging")).willReturn(okJson(SENT)));
        mvc.perform(put("/api/admin/messaging/SMS").with(admin()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"provider":"AFRICAS_TALKING","settings":{"username":"sandbox","base-url":"%s"},
                         "secret":"k","testRecipient":"0772123456"}
                        """.formatted(africasTalking.baseUrl())))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/admin/messaging/EMAIL").with(admin())).andExpect(status().isOk());

        TestMerchant shop = newMerchant("DIRECT", "TEST");
        mvc.perform(put("/api/admin/merchants/{id}/billing-contacts", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"not-an-email\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/merchants/{id}/billing-contacts", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"finance@shop.example\",\"phone\":\"0772 123 456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phone").value("256772123456"));
        String invoice = invoice(shop, today.plusDays(3), today.plusDays(10));

        reminders.run();
        reminders.run(); // once per stage
        mvc.perform(get("/api/admin/notifications").param("invoiceId", invoice).with(admin()))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[?(@.channel == 'EMAIL')].status").value("SKIPPED"))
                .andExpect(jsonPath("$.items[?(@.channel == 'EMAIL')].lastError")
                        .value("No EMAIL provider is set"))
                .andExpect(jsonPath("$.items[?(@.channel == 'SMS')].status").value("PENDING"));
        africasTalking.resetRequests();
        notifications.sendDue();
        africasTalking.verify(postRequestedFor(urlEqualTo("/version1/messaging"))
                .withRequestBody(containing("INV-TEST-")).withRequestBody(containing("Reminder")));
        mvc.perform(get("/api/admin/notifications").param("invoiceId", invoice).param("status", "SENT").with(admin()))
                .andExpect(jsonPath("$.items[0].providerMessageId").value("ATXid_1"));

        // Overdue now: the next stage goes, once.
        jdbc.update("update invoices set due_on = ?, grace_until = ? where id = ?::uuid",
                java.sql.Date.valueOf(today.minusDays(1)), java.sql.Date.valueOf(today.plusDays(6)), invoice);
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/reminders/run").with(admin()))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForList("select dedupe_key from notifications where invoice_id = ?::uuid and channel = 'SMS'",
                String.class, invoice)).anyMatch(k -> k.endsWith(":OVERDUE:SMS")).hasSize(2);
        // Paid: no more reminders.
        jdbc.update("update invoices set status = 'PAID', amount_paid = total where id = ?::uuid", invoice);
        jdbc.update("update invoices set due_on = ?, grace_until = ? where id = ?::uuid",
                java.sql.Date.valueOf(today.minusDays(9)), java.sql.Date.valueOf(today.minusDays(2)), invoice);
        reminders.run();
        assertThat(jdbc.queryForObject("select count(*) from notifications where invoice_id = ?::uuid", Integer.class,
                invoice)).isEqualTo(4);
    }

    @Test
    void remindersGoToTheMerchantsOwnContactsWhereNoBillingContactIsSet() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Kampala"));
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        mvc.perform(put("/api/admin/merchants/{id}/billing-contacts", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"finance@shop.example\"}"))
                .andExpect(status().isOk());
        String invoice = invoice(shop, today, today.plusDays(7));
        reminders.run();
        assertThat(jdbc.queryForList("select recipient from notifications where invoice_id = ?::uuid", String.class,
                invoice)).containsExactlyInAnyOrder("finance@shop.example", "256772000001");
    }

    /** Everything about the invoice as a document, in the order it happens: our details are shared by all tests. */
    @Test
    void anInvoiceIsPreviewedIssuedEmailedWithItsPdfAndKeepsItsDetails() throws Exception {
        jdbc.update("delete from billing_issuer");
        mvc.perform(put("/api/admin/messaging/EMAIL").with(admin()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"provider":"SMTP","settings":{"host":"localhost","port":"%d","start-tls":"false",
                         "from-address":"billing@gateway.example"},"testRecipient":"finance@shop.example"}
                        """.formatted(smtp.port())))
                .andExpect(status().isOk());
        YearMonth month = YearMonth.now(ZoneId.of("Africa/Kampala"));
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        TestMerchant other = newMerchant("DIRECT", "TEST");
        fee(shop, month.atDay(1), 2_500, 450);
        fee(shop, month.minusMonths(1).atDay(5), 1_000, 180);
        fee(other, month.minusMonths(1).atDay(5), 700, 0);

        // Nothing is set yet: this month so far can be looked at, with what is missing, and nothing is stored.
        mvc.perform(get("/api/admin/billing-issuer").with(admin()))
                .andExpect(jsonPath("$.missing.length()").value(4));
        mvc.perform(get("/api/admin/merchants/{id}/invoice-draft", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draft").value(true))
                .andExpect(jsonPath("$.number").doesNotExist())
                .andExpect(jsonPath("$.total").value(2_950))
                .andExpect(jsonPath("$.lines[0].network").value("MTN"))
                .andExpect(jsonPath("$.lines[0].volume").value(5_000))
                .andExpect(jsonPath("$.issuedOn").value(month.plusMonths(1).atDay(1).toString()));
        assertThat(pdf(mvc.perform(get("/api/admin/merchants/{id}/invoice-draft/pdf", shop.id()).with(admin()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()))
                .contains("DRAFT", "[Business name not set]", "UGX 2,950");
        TestMerchant collected = newMerchant("AGGREGATOR", "TEST");
        mvc.perform(get("/api/admin/merchants/{id}/invoice-draft", collected.id()).with(admin()))
                .andExpect(status().isConflict());

        // Issued while our details are incomplete: not emailed, and it can't be sent by hand either.
        issue(month.minusMonths(1));
        String invoice = jdbc.queryForObject("select id::text from invoices where merchant_id = ?::uuid", String.class,
                shop.id());
        assertThat(messages(invoice)).isEmpty();
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/{id}/send", invoice).with(admin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("how to pay")));

        // Our details and the merchant's.
        issuer("Example Payments Ltd", "123").andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/billing-issuer").with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bankName\":\"Example Bank\"}"))
                .andExpect(status().isBadRequest());
        // Masked: kept, but still missing where money is real.
        issuer("Example Payments Ltd", "xxxxxxxxxx").andExpect(status().isOk())
                .andExpect(jsonPath("$.details.tin").value("XXXXXXXXXX"))
                .andExpect(jsonPath("$.missing[0]").value("tin"));
        issuer("Example Payments Ltd", "1000 000 001").andExpect(status().isOk())
                .andExpect(jsonPath("$.missing").isEmpty())
                .andExpect(jsonPath("$.details.tin").value("1000000001"))
                .andExpect(jsonPath("$.details.hasBank").doesNotExist());
        mvc.perform(get("/api/admin/billing-issuer/changes").with(admin()))
                .andExpect(jsonPath("$.items[0].after.tin").value("1000000001"))
                .andExpect(jsonPath("$.items[0].before.tin").value("XXXXXXXXXX"))
                .andExpect(jsonPath("$.items[0].changedBy").value(ADMIN_USER));
        buyer(shop, "Shop Limited", "12").andExpect(status().isBadRequest());
        buyer(shop, "Shop Limited", "1000000002").andExpect(status().isOk())
                .andExpect(jsonPath("$.legalName").value("Shop Limited"));

        // No email address: nowhere to send it. Then sent, with the PDF.
        jdbc.update("update merchants set contact_email = null where id = ?::uuid", shop.id());
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/{id}/send", invoice).with(admin())).andExpect(status().isConflict());
        mvc.perform(put("/api/admin/merchants/{id}/billing-contacts", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"finance@shop.example\"}"))
                .andExpect(status().isOk());
        smtp.messages.clear();
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/{id}/send", invoice).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.document.fixed").value(true));
        notifications.sendDue();
        String email = smtp.messages.stream().filter(m -> m.contains("finance@shop.example")).findFirst().orElseThrow();
        assertThat(email).contains("Content-Type: application/pdf", ".pdf", "Dear Shop Limited", "UGX 1,180");
        assertThat(pdf(attachment(email))).contains("Shop Limited", "TIN 1000000002", "Example Bank", "UGX 1,180");

        // It keeps those details when the settings change, until an admin puts the new ones on it.
        buyer(shop, "Shop Renamed Limited", "1000000002").andExpect(status().isOk());
        mvc.perform(get("/api/admin/invoices/{id}", invoice).with(admin()))
                .andExpect(jsonPath("$.document.buyer.legalName").value("Shop Limited"));
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/{id}/details/refresh", invoice).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.document.buyer.legalName").value("Shop Renamed Limited"));
        jdbc.update("update invoices set amount_paid = 100 where id = ?::uuid", invoice);
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/{id}/details/refresh", invoice).with(admin()))
                .andExpect(status().isConflict());

        // With our details set, issuing emails each invoice by itself, once.
        TestMerchant late = newMerchant("DIRECT", "TEST");
        mvc.perform(put("/api/admin/merchants/{id}/billing-contacts", late.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"late@shop.example\"}"))
                .andExpect(status().isOk());
        fee(late, month.minusMonths(1).atDay(6), 900, 0);
        issue(month.minusMonths(1));
        issue(month.minusMonths(1));
        String lateInvoice = jdbc.queryForObject("select id::text from invoices where merchant_id = ?::uuid",
                String.class, late.id());
        assertThat(messages(lateInvoice)).containsExactly("INVOICE_ISSUED");

        // The merchant opens its own, not another's.
        String user = users.create("inv-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                com.mobilemoney.gateway.user.UserRole.MERCHANT, UUID.fromString(shop.id())).getId().toString();
        mvc.perform(portal(user, "/api/ui/portal/invoices/" + invoice + "/pdf?download=true"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment")));
        mvc.perform(portal(user, "/api/ui/portal/invoices/" + lateInvoice + "/pdf")).andExpect(status().isNotFound());
        mvc.perform(portal(user, "/api/ui/portal/invoice-draft")).andExpect(jsonPath("$.total").value(2_950));
        mvc.perform(portal(user, "/api/ui/portal/invoice-draft/pdf")).andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("inline")));

        mvc.perform(delete("/api/admin/messaging/EMAIL").with(admin())).andExpect(status().isOk());
        jdbc.update("delete from billing_issuer");
    }

    private void issue(YearMonth month) throws Exception {
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/issue").param("month", month.toString()).with(admin()))
                .andExpect(status().isOk());
    }

    private java.util.List<String> messages(String invoice) {
        return jdbc.queryForList("select purpose from notifications where invoice_id = ?::uuid", String.class, invoice);
    }

    private ResultActions issuer(String name, String tin) throws Exception {
        return mvc.perform(put("/api/admin/billing-issuer").with(admin()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"legalName":"%s","address":"Plot 1, Example Road","tin":"%s","email":"billing@example.com",
                         "bankName":"Example Bank","accountName":"Example Payments Ltd","accountNumber":"0000000000"}
                        """.formatted(name, tin)));
    }

    private ResultActions buyer(TestMerchant shop, String name, String tin) throws Exception {
        return mvc.perform(put("/api/admin/merchants/{id}/billing-details", shop.id()).with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"legalName\":\"" + name + "\",\"address\":\"Plot 2\",\"tin\":\"" + tin + "\"}"));
    }

    private static MockHttpServletRequestBuilder portal(String user, String url) {
        return get(url).header("Authorization", "Bearer test-ui-token").header("X-UI-User", user);
    }

    private static byte[] attachment(String email) throws Exception {
        jakarta.mail.internet.MimeMessage m = new jakarta.mail.internet.MimeMessage(null,
                new java.io.ByteArrayInputStream(email.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return ((jakarta.mail.Multipart) m.getContent()).getBodyPart(1).getInputStream().readAllBytes();
    }

    private static String pdf(byte[] bytes) throws Exception {
        try (var doc = org.apache.pdfbox.Loader.loadPDF(bytes)) {
            return new org.apache.pdfbox.text.PDFTextStripper().getText(doc);
        }
    }

    private void fee(TestMerchant shop, LocalDate day, long fee, long vat) throws Exception {
        String payment = parse(mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments")
                        .header("Authorization", shop.bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"inv-"
                                + UUID.randomUUID() + "\"}"))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        jdbc.update("insert into accounting_entries (kind, merchant_id, product, payment_id, provider, amount, fee, vat, "
                + "currency, value_date, created_at) values ('DIRECT_PAYMENT_FEE', ?::uuid, 'MERCHANT_BILLING', ?::uuid, "
                + "'MTN', 0, ?, ?, 'UGX', ?, now())", shop.id(), payment, fee, vat, java.sql.Date.valueOf(day));
    }

    @Test
    void stagesFollowTheDueAndGraceDates() {
        LocalDate due = LocalDate.of(2026, 12, 14);
        LocalDate grace = due.plusDays(7);
        assertThat(InvoiceReminders.stage(due, grace, due.minusDays(4), 3)).isNull();
        assertThat(InvoiceReminders.stage(due, grace, due.minusDays(3), 3)).isEqualTo(InvoiceReminders.Stage.BEFORE_DUE);
        assertThat(InvoiceReminders.stage(due, grace, due, 3)).isEqualTo(InvoiceReminders.Stage.DUE);
        assertThat(InvoiceReminders.stage(due, grace, due.plusDays(1), 3)).isEqualTo(InvoiceReminders.Stage.OVERDUE);
        assertThat(InvoiceReminders.stage(due, grace, grace, 3)).isEqualTo(InvoiceReminders.Stage.FINAL);
        assertThat(InvoiceReminders.stage(due, grace, grace.plusDays(1), 3)).isEqualTo(InvoiceReminders.Stage.BLOCKED);
    }

    @Test
    void anIssuedInvoiceIsFiscalisedWithEfris() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "TEST");
        YearMonth last = YearMonth.now(ZoneId.of("Africa/Kampala")).minusMonths(1);
        String payment = parse(mvc.perform(MockMvcRequestBuilders.post("/api/v1/payments")
                        .header("Authorization", shop.bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"efris-"
                                + UUID.randomUUID() + "\"}"))
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        jdbc.update("insert into accounting_entries (kind, merchant_id, product, payment_id, provider, amount, fee, vat, "
                + "currency, value_date, created_at) values ('DIRECT_PAYMENT_FEE', ?::uuid, 'MERCHANT_BILLING', ?::uuid, "
                + "'MTN', 0, 2500, 0, 'UGX', ?, now())", shop.id(), payment, java.sql.Date.valueOf(last.atDay(5)));
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/issue").param("month", last.toString())
                .with(admin())).andExpect(status().isOk());
        String invoice = jdbc.queryForObject("select id::text from invoices where merchant_id = ?::uuid", String.class,
                shop.id());
        assertThat(jdbc.queryForObject("select efris_status from invoices where id = ?::uuid", String.class, invoice))
                .isEqualTo("PENDING");

        efris.submitDue();
        mvc.perform(get("/api/admin/invoices/{id}", invoice).with(admin()))
                .andExpect(jsonPath("$.invoice.efrisStatus").value("SUBMITTED"))
                .andExpect(jsonPath("$.invoice.efrisFdn").value(org.hamcrest.Matchers.startsWith("SIM-")))
                .andExpect(jsonPath("$.invoice.efrisVerificationCode").isString());
        // Only a FAILED one can be retried.
        mvc.perform(MockMvcRequestBuilders.post("/api/admin/invoices/{id}/efris/retry", invoice).with(admin()))
                .andExpect(status().isConflict());
    }

    /** An unpaid invoice of UGX 12,500, made by hand. */
    private String invoice(TestMerchant shop, LocalDate dueOn, LocalDate graceUntil) {
        String id = UUID.randomUUID().toString();
        LocalDate start = LocalDate.now(ZoneId.of("Africa/Kampala")).minusMonths(2).withDayOfMonth(1);
        jdbc.update("insert into invoices (id, number, merchant_id, period_start, period_end, currency, payment_count, "
                        + "fee, vat, total, status, issued_on, due_on, grace_until, created_at) values (?::uuid, ?, "
                        + "?::uuid, ?, ?, 'UGX', 5, 12500, 0, 12500, 'ISSUED', ?, ?, ?, now())",
                id, "INV-TEST-" + id.substring(0, 6), shop.id(), java.sql.Date.valueOf(start),
                java.sql.Date.valueOf(start.plusMonths(1).minusDays(1)), java.sql.Date.valueOf(dueOn.minusDays(14)),
                java.sql.Date.valueOf(dueOn), java.sql.Date.valueOf(graceUntil));
        return id;
    }
}
