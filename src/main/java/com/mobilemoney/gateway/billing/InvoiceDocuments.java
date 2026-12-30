package com.mobilemoney.gateway.billing;

import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.messaging.MessageAttachments;

/**
 * An invoice as a document: both sides' details, the fees by network, and how to pay. The same content makes the PDF
 * ({@link InvoicePdf}) for the console, the merchant's portal and the email.
 *
 * <p>Both sides' details are fixed on an invoice when it is issued, if ours are complete, else when it is first sent.
 * Until then it shows today's.
 */
@Service
public class InvoiceDocuments implements MessageAttachments {

    /** The merchant as invoiced. {@code code}: its merchant code. */
    public record Buyer(String legalName, String address, String tin, String code) {}

    /** What an admin sets for a merchant. A null {@code legalName}: the merchant's name is used. */
    public record BuyerDetails(String legalName, String address, String tin) {}

    /** {@code network} is null for one line with everything. {@code volume}: what customers paid, null when not known. */
    public record Line(String network, int payments, Long volume, long fee) {}

    /**
     * @param number   null for a draft
     * @param missing  what of our details is not set ({@link BillingIssuer.Details#missing(boolean)})
     * @param fixed    both sides' details no longer follow the settings
     * @param test     made from TEST payments, on a test installation: not to be paid
     * @param issuedOn for a draft, when it will be issued; likewise {@code dueOn} and {@code graceUntil}
     */
    public record Document(String number, UUID merchantId, BillingIssuer.Details issuer, List<String> missing,
                           Buyer buyer, boolean fixed, boolean draft, boolean test, LocalDate periodStart,
                           LocalDate periodEnd, LocalDate issuedOn, LocalDate dueOn, LocalDate graceUntil,
                           String currency, List<Line> lines, int payments, long fee, long vat, long total,
                           long amountPaid, long amountDue, String efrisFdn, String efrisVerificationCode) {

        public String fileName() {
            return (number == null ? "DRAFT-" + buyer.code() + "-" + YearMonth.from(periodStart) : number) + ".pdf";
        }
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Invoices invoices;
    private final BillingIssuer issuer;
    private final MerchantService merchants;
    private final BookedPayments booked;
    private final GatewayProperties props;

    public InvoiceDocuments(JdbcClient jdbc, JsonMapper json, Invoices invoices, BillingIssuer issuer,
                            MerchantService merchants, BookedPayments booked, GatewayProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.invoices = invoices;
        this.issuer = issuer;
        this.merchants = merchants;
        this.booked = booked;
        this.props = props;
    }

    @Transactional(readOnly = true)
    public Document of(UUID invoiceId) {
        Invoices.Invoice i = invoices.get(invoiceId).orElseThrow(() -> ApiException.notFound("Invoice"));
        record Fixed(String issuer, String buyer) {}
        Fixed f = jdbc.sql("select issuer_details, buyer_details from invoices where id = :id").param("id", invoiceId)
                .query((rs, n) -> new Fixed(rs.getString(1), rs.getString(2))).single();
        boolean fixed = f.issuer() != null;
        BillingIssuer.Details us = fixed ? json.readValue(f.issuer(), BillingIssuer.Details.class) : issuer.details();
        Buyer buyer = fixed ? json.readValue(f.buyer(), Buyer.class) : buyer(i.merchantId());
        List<Line> lines = lines(i.merchantId(), i.periodStart(), i.periodEnd());
        // The invoice's own totals are what is owed; an entry added to its month later is not on it.
        if (lines.stream().mapToLong(Line::fee).sum() != i.fee()
                || lines.stream().mapToInt(Line::payments).sum() != i.paymentCount()) {
            lines = List.of(new Line(null, i.paymentCount(), null, i.fee()));
        }
        return new Document(i.number(), i.merchantId(), us, issuer.missing(us), buyer, fixed, false, booked.testPayments(),
                i.periodStart(), i.periodEnd(), i.issuedOn(), i.dueOn(), i.graceUntil(), i.currency(), lines,
                i.paymentCount(), i.fee(), i.vat(), i.total(), i.amountPaid(), i.amountDue(), i.efrisFdn(),
                i.efrisVerificationCode());
    }

    /** This month so far, as the invoice it will become on the 1st. Nothing is stored. */
    @Transactional(readOnly = true)
    public Document draft(UUID merchantId) {
        Merchant m = merchants.get(merchantId);
        YearMonth month = YearMonth.from(invoices.today());
        record Sums(int n, long fee, long vat) {}
        Sums s = jdbc.sql("""
                        select count(*), coalesce(sum(fee), 0), coalesce(sum(vat), 0) from accounting_entries
                        where merchant_id = :m and kind = 'DIRECT_PAYMENT_FEE' and value_date between :s and :e
                        """)
                .param("m", merchantId).param("s", Date.valueOf(month.atDay(1)))
                .param("e", Date.valueOf(month.atEndOfMonth()))
                .query((rs, n) -> new Sums(rs.getInt(1), rs.getLong(2), rs.getLong(3))).single();
        if (m.getAccountMode() != AccountMode.DIRECT && s.n() == 0) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This merchant gets no invoices: our fees are taken from the money we collect for it");
        }
        LocalDate issue = month.plusMonths(1).atDay(1);
        LocalDate due = issue.plusDays(props.billing().invoiceDueDays());
        BillingIssuer.Details us = issuer.details();
        long total = s.fee() + s.vat();
        return new Document(null, merchantId, us, issuer.missing(us), buyer(merchantId), false, true, booked.testPayments(),
                month.atDay(1), month.atEndOfMonth(), issue, due, due.plusDays(props.billing().graceDays()),
                props.payments().currency(), lines(merchantId, month.atDay(1), month.atEndOfMonth()), s.n(), s.fee(),
                s.vat(), total, 0, total, null, null);
    }

    public byte[] pdf(Document d) {
        return InvoicePdf.render(d);
    }

    @Override
    public Attachment forInvoice(UUID invoiceId) {
        Document d = of(invoiceId);
        return new Attachment(d.fileName(), "application/pdf", pdf(d));
    }

    /** Fixes both sides' details on it, unless they are already. Does nothing while ours are incomplete. */
    @Transactional
    public void fix(UUID invoiceId) {
        BillingIssuer.Details us = issuer.details();
        if (issuer.missing(us).isEmpty()) {
            write(invoiceId, us, " and issuer_details is null");
        }
    }

    /** Puts today's details on an issued invoice, to correct a mistake: only while it is unpaid and not fiscalised. */
    @Transactional
    public void refresh(UUID invoiceId) {
        Invoices.Invoice i = invoices.get(invoiceId).orElseThrow(() -> ApiException.notFound("Invoice"));
        if (i.amountPaid() > 0 || i.efrisFdn() != null) {
            throw new ApiException(ErrorCode.CONFLICT, i.efrisFdn() != null
                    ? "The invoice has its EFRIS number, so its details can't change"
                    : "The invoice has been paid, at least in part, so its details can't change");
        }
        requireComplete();
        write(invoiceId, issuer.details(), " and amount_paid = 0 and efris_fdn is null");
    }

    void requireComplete() {
        List<String> missing = issuer.view().missing();
        if (!missing.isEmpty()) {
            throw new ApiException(ErrorCode.CONFLICT, "Our own details on invoices are not complete. Missing: "
                    + String.join(", ", missing.stream().map(InvoiceDocuments::label).toList()));
        }
    }

    private static String label(String field) {
        return switch (field) {
            case "legalName" -> "business name";
            case "tin" -> "TIN";
            case "payment" -> "how to pay";
            default -> field;
        };
    }

    private void write(UUID invoiceId, BillingIssuer.Details us, String condition) {
        UUID merchant = invoices.get(invoiceId).orElseThrow(() -> ApiException.notFound("Invoice")).merchantId();
        jdbc.sql("update invoices set issuer_details = :us, buyer_details = :buyer where id = :id" + condition)
                .param("us", json.writeValueAsString(us)).param("buyer", json.writeValueAsString(buyer(merchant)))
                .param("id", invoiceId).update();
    }

    // --- the merchant's side ---

    @Transactional(readOnly = true)
    public BuyerDetails buyerDetails(UUID merchantId) {
        return jdbc.sql("select legal_name, address, tin from merchant_billing where merchant_id = :m")
                .param("m", merchantId)
                .query((rs, n) -> new BuyerDetails(rs.getString(1), rs.getString(2), rs.getString(3)))
                .optional().orElse(new BuyerDetails(null, null, null));
    }

    /** A blank one is cleared. */
    @Transactional
    public BuyerDetails setBuyerDetails(UUID merchantId, BuyerDetails d) {
        jdbc.sql("""
                        insert into merchant_billing (merchant_id, legal_name, address, tin, updated_at)
                        values (:m, :name, :address, :tin, now())
                        on conflict (merchant_id) do update set legal_name = excluded.legal_name,
                            address = excluded.address, tin = excluded.tin, updated_at = excluded.updated_at
                        """)
                .param("m", merchantId).param("name", BillingIssuer.text(d.legalName()))
                .param("address", BillingIssuer.text(d.address())).param("tin", BillingIssuer.tin("tin", d.tin()))
                .update();
        return buyerDetails(merchantId);
    }

    private Buyer buyer(UUID merchantId) {
        Merchant m = merchants.get(merchantId);
        BuyerDetails d = buyerDetails(merchantId);
        return new Buyer(d.legalName() == null ? m.getName() : d.legalName(), d.address(), d.tin(), m.getCode());
    }

    private List<Line> lines(UUID merchantId, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        select e.provider, count(*) as n, sum(p.amount) as volume, sum(e.fee) as fee
                        from accounting_entries e join payments p on p.id = e.payment_id
                        where e.merchant_id = :m and e.kind = 'DIRECT_PAYMENT_FEE' and e.value_date between :s and :e
                        group by e.provider order by e.provider desc
                        """)
                .param("m", merchantId).param("s", Date.valueOf(from)).param("e", Date.valueOf(to))
                .query((rs, n) -> new Line(rs.getString("provider"), rs.getInt("n"), rs.getLong("volume"),
                        rs.getLong("fee")))
                .list();
    }
}
