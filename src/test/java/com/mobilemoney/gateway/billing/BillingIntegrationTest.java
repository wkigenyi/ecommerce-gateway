package com.mobilemoney.gateway.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.mobilemoney.gateway.IntegrationTest;
import com.mobilemoney.gateway.payment.PaymentRepository;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** Invoices for DIRECT merchants, paying them, and blocking new LIVE payments when a merchant does not pay. */
class BillingIntegrationTest extends IntegrationTest {

    static final ZoneId KAMPALA = ZoneId.of("Africa/Kampala");

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PaymentRepository payments;

    @Autowired
    UserService users;

    @Autowired
    MerchantBilling billing;

    @Test
    void anInvoiceIsIssuedPaidAndBlocksPaymentsWhileOverdue() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "LIVE");
        String testKey = issueApiKey(shop.id(), "TEST");
        UUID merchant = UUID.fromString(shop.id());
        YearMonth lastMonth = YearMonth.now(KAMPALA).minusMonths(1);
        fee(merchant, testKey, lastMonth.atDay(3), 100, 18);
        fee(merchant, testKey, lastMonth.atEndOfMonth(), 2_500, 450);
        fee(merchant, testKey, LocalDate.now(KAMPALA), 300, 54); // this month: not on the invoice

        // Issued once: a second run adds nothing. The current month cannot be invoiced yet.
        mvc.perform(post("/api/admin/invoices/issue").param("month", lastMonth.toString()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.issued").isNumber());
        mvc.perform(post("/api/admin/invoices/issue").param("month", lastMonth.toString()).with(admin()))
                .andExpect(jsonPath("$.issued").value(0));
        mvc.perform(post("/api/admin/invoices/issue").param("month", YearMonth.now(KAMPALA).toString()).with(admin()))
                .andExpect(status().isBadRequest());

        String list = mvc.perform(get("/api/admin/invoices").param("merchantId", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].number").value(org.hamcrest.Matchers.startsWith(
                        "INV-" + lastMonth.format(DateTimeFormatter.ofPattern("yyyyMM")) + "-")))
                .andExpect(jsonPath("$.items[0].periodStart").value(lastMonth.atDay(1).toString()))
                .andExpect(jsonPath("$.items[0].periodEnd").value(lastMonth.atEndOfMonth().toString()))
                .andExpect(jsonPath("$.items[0].paymentCount").value(2))
                .andExpect(jsonPath("$.items[0].fee").value(2_600))
                .andExpect(jsonPath("$.items[0].vat").value(468))
                .andExpect(jsonPath("$.items[0].total").value(3_068))
                .andExpect(jsonPath("$.items[0].amountDue").value(3_068))
                .andExpect(jsonPath("$.items[0].state").value("OPEN"))
                .andExpect(jsonPath("$.items[0].dueOn").value(LocalDate.now(KAMPALA).plusDays(14).toString()))
                .andExpect(jsonPath("$.items[0].graceUntil").value(LocalDate.now(KAMPALA).plusDays(21).toString()))
                .andReturn().getResponse().getContentAsString();
        String invoice = parse(list).at("/items/0/id").asString();

        // Open: nothing is blocked (and the fees owed, 3,422, are well under the default credit limit).
        assertThat(billing.evaluate(merchant)).isEmpty();
        livePayment(shop).andExpect(status().is(org.hamcrest.Matchers.not(402)));

        // Past its grace days: new LIVE payments stop. TEST payments and the portal keep working.
        jdbc.sql("update invoices set due_on = current_date - 30, grace_until = current_date - 10 where id = :id")
                .param("id", UUID.fromString(invoice)).update();
        assertThat(billing.evaluate(merchant)).hasValueSatisfying(r -> assertThat(r).contains("is unpaid"));
        livePayment(shop)
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.code").value("BILLING_BLOCKED"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("UGX 3,068")));
        mvc.perform(post("/api/v1/payments").header("Authorization", "Bearer " + testKey)
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"b-"
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted());
        String user = users.create("bill-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.MERCHANT, merchant).getId().toString();
        mvc.perform(ui(user, get("/api/ui/portal/billing")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blocked").value(true))
                .andExpect(jsonPath("$.blockedReason").value(org.hamcrest.Matchers.containsString("is unpaid")))
                .andExpect(jsonPath("$.owed").value(3_422))
                .andExpect(jsonPath("$.unpaidInvoices[0].state").value("BLOCKING"));

        // Part paid: still due, still blocked. The rest: PAID, booked, and the block lifts at once.
        payInvoice(invoice, 1_000, "BANK_TRANSFER", "STANBIC-0001")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invoice.status").value("ISSUED"))
                .andExpect(jsonPath("$.invoice.amountDue").value(2_068))
                .andExpect(jsonPath("$.payments[0].recordedBy").value(ADMIN_USER))
                .andExpect(jsonPath("$.payments[0].bookingStatus").value("PENDING"))
                .andExpect(jsonPath("$.payments[0].bookingKey").value(org.hamcrest.Matchers.startsWith("ip-")));
        assertThat(billing.blockedReason(merchant)).isPresent();
        payInvoice(invoice, 2_068, "MTN_COLLECTION", "MP-77")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invoice.status").value("PAID"))
                .andExpect(jsonPath("$.invoice.state").value("PAID"))
                .andExpect(jsonPath("$.invoice.paidAt").isString())
                .andExpect(jsonPath("$.payments.length()").value(2));
        assertThat(billing.blockedReason(merchant)).isEmpty();
        livePayment(shop).andExpect(status().is(org.hamcrest.Matchers.not(402)));
        // Paid: only this month's fees are owed now. The payments wait to be booked in Fineract as deposits.
        mvc.perform(ui(user, get("/api/ui/portal/billing")))
                .andExpect(jsonPath("$.blocked").value(false))
                .andExpect(jsonPath("$.owed").value(354))
                .andExpect(jsonPath("$.unpaidInvoices").isEmpty());
        assertThat(jdbc.sql("select count(*) from accounting_bookings where merchant_id = :m and kind = 'INVOICE_PAYMENT' "
                        + "and channel in ('BANK_TRANSFER', 'MTN_COLLECTION') and receipt in ('STANBIC-0001', 'MP-77')")
                .param("m", merchant).query(Long.class).single()).isEqualTo(2);

        // A paid invoice takes no more payments; dates in the future and payouts channels are refused.
        payInvoice(invoice, 10, "BANK_TRANSFER", "X").andExpect(status().isConflict());

        // The merchant sees its invoice, not the internals; another merchant gets a 404.
        mvc.perform(ui(user, get("/api/ui/portal/invoices/{id}", invoice)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payments[0].reference").value("STANBIC-0001"))
                .andExpect(jsonPath("$.payments[0].recordedBy").doesNotExist());
        TestMerchant other = newMerchant("DIRECT", "TEST");
        String otherUser = users.create("bill-" + UUID.randomUUID().toString().substring(0, 8), "correct-password",
                UserRole.MERCHANT, UUID.fromString(other.id())).getId().toString();
        mvc.perform(ui(otherUser, get("/api/ui/portal/invoices/{id}", invoice))).andExpect(status().isNotFound());

        // EFRIS fields, once the invoice is fiscalised.
        mvc.perform(patch("/api/admin/invoices/{id}", invoice).with(admin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"efrisFdn\":\"325000123456\",\"efrisVerificationCode\":\"ABC123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invoice.efrisFdn").value("325000123456"));
    }

    @Test
    void aMerchantOverItsCreditLimitIsBlockedUntilBelowIt() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "LIVE");
        String testKey = issueApiKey(shop.id(), "TEST");
        UUID merchant = UUID.fromString(shop.id());
        fee(merchant, testKey, LocalDate.now(KAMPALA), 2_000, 0);

        mvc.perform(get("/api/admin/merchants/{id}/billing", shop.id()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settings.creditLimit").value(500_000))
                .andExpect(jsonPath("$.settings.customCreditLimit").doesNotExist())
                .andExpect(jsonPath("$.status.owed").value(2_000))
                .andExpect(jsonPath("$.status.availableCredit").value(498_000));

        // Prepaid (limit 0): anything owed blocks, at once.
        mvc.perform(put("/api/admin/merchants/{id}/billing", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"creditLimit\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settings.creditLimit").value(0))
                .andExpect(jsonPath("$.status.blocked").value(true))
                .andExpect(jsonPath("$.status.blockedReason").value(
                        "Prepaid: fees owed UGX 2,000 must be paid first"));
        livePayment(shop).andExpect(status().isPaymentRequired());

        // A limit above what is owed lifts it; back to the default too.
        mvc.perform(put("/api/admin/merchants/{id}/billing", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"creditLimit\":1500}"))
                .andExpect(jsonPath("$.status.blockedReason").value(
                        "Fees owed UGX 2,000 are over the credit limit of UGX 1,500"));
        mvc.perform(put("/api/admin/merchants/{id}/billing", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"creditLimit\":null}"))
                .andExpect(jsonPath("$.settings.creditLimit").value(500_000))
                .andExpect(jsonPath("$.status.blocked").value(false));
        livePayment(shop).andExpect(status().is(org.hamcrest.Matchers.not(402)));
        mvc.perform(put("/api/admin/merchants/{id}/billing", shop.id()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"creditLimit\":-1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void paymentsAreValidated() throws Exception {
        TestMerchant shop = newMerchant("DIRECT", "LIVE");
        String testKey = issueApiKey(shop.id(), "TEST");
        UUID merchant = UUID.fromString(shop.id());
        YearMonth month = YearMonth.now(KAMPALA).minusMonths(2);
        fee(merchant, testKey, month.atDay(10), 500, 0);
        mvc.perform(post("/api/admin/invoices/issue").param("month", month.toString()).with(admin()))
                .andExpect(status().isOk());
        String invoice = parse(mvc.perform(get("/api/admin/invoices").param("merchantId", shop.id()).with(admin()))
                .andReturn().getResponse().getContentAsString()).at("/items/0/id").asString();

        payInvoice(invoice, 500, "MTN_DISBURSEMENT", "X").andExpect(status().isBadRequest());
        // Values that can't be read are VALIDATION_FAILED too, naming the field and what it accepts.
        payInvoice(invoice, 500, "CASH", "X")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.channel").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("'CASH' is not one of"),
                        org.hamcrest.Matchers.containsString("BANK_TRANSFER"))));
        mvc.perform(get("/api/admin/settlement-batches").param("status", "X").with(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("status: 'X' is not one of")));
        mvc.perform(post("/api/admin/invoices/{id}/payments", invoice).with(admin())
                        .contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value("The request body is not valid JSON"));
        mvc.perform(post("/api/admin/invoices/{id}/payments", invoice).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":500,\"channel\":\"BANK_TRANSFER\",\"reference\":\"X\",\"paidOn\":\""
                                + LocalDate.now(KAMPALA).plusDays(2) + "\"}"))
                .andExpect(status().isBadRequest());
        payInvoice(invoice, 0, "BANK_TRANSFER", "X").andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/invoices/{id}/payments", UUID.randomUUID()).with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":500,\"channel\":\"BANK_TRANSFER\",\"reference\":\"X\",\"paidOn\":\""
                                + LocalDate.now(KAMPALA) + "\"}"))
                .andExpect(status().isNotFound());
    }

    /** A fee as a successful LIVE direct payment records it: a TEST payment with an entry added by hand. */
    private void fee(UUID merchant, String testKey, LocalDate day, long fee, long vat) throws Exception {
        String id = parse(mvc.perform(post("/api/v1/payments").header("Authorization", "Bearer " + testKey)
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"f-"
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).at("/id").asString();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(
                payments.findById(UUID.fromString(id)).orElseThrow().getFeeAmount()).isNotNull());
        jdbc.sql("""
                        insert into accounting_entries (kind, merchant_id, product, payment_id, provider, amount, fee,
                                                        vat, currency, value_date, created_at)
                        values ('DIRECT_PAYMENT_FEE', :m, 'MERCHANT_BILLING', :p, 'MTN', 0, :fee, :vat, 'UGX', :day,
                                now())
                        """)
                .param("m", merchant).param("p", UUID.fromString(id)).param("fee", fee).param("vat", vat)
                .param("day", java.sql.Date.valueOf(day))
                .update();
    }

    private ResultActions livePayment(TestMerchant shop) throws Exception {
        return mvc.perform(post("/api/v1/payments").header("Authorization", shop.bearer())
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":5000,\"msisdn\":\"0772123456\",\"merchantReference\":\"l-" + UUID.randomUUID()
                        + "\"}"));
    }

    private ResultActions payInvoice(String invoice, long amount, String channel, String reference) throws Exception {
        return mvc.perform(post("/api/admin/invoices/{id}/payments", invoice).with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + ",\"channel\":\"" + channel + "\",\"reference\":\"" + reference
                        + "\",\"paidOn\":\"" + LocalDate.now(KAMPALA) + "\"}"));
    }

    private MockHttpServletRequestBuilder ui(String userId, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer test-ui-token").header("X-UI-User", userId);
    }
}
