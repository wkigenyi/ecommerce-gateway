package com.mobilemoney.gateway.billing;

import java.text.NumberFormat;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.messaging.MessagingChannel;
import com.mobilemoney.gateway.messaging.Notifications;

/**
 * Issues a month's invoices and emails each to its merchant with the PDF, to the billing contact or else the
 * merchant's own email. While our own details are incomplete nothing is emailed: an admin completes them and sends
 * the invoices from the console.
 */
@Service
public class InvoiceIssuing {

    private static final Logger log = LoggerFactory.getLogger(InvoiceIssuing.class);
    private static final String PURPOSE = "INVOICE_ISSUED";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

    private final JdbcClient jdbc;
    private final Invoices invoices;
    private final InvoiceDocuments documents;
    private final BillingIssuer issuer;
    private final Notifications notifications;

    public InvoiceIssuing(JdbcClient jdbc, Invoices invoices, InvoiceDocuments documents, BillingIssuer issuer,
                          Notifications notifications) {
        this.jdbc = jdbc;
        this.invoices = invoices;
        this.documents = documents;
        this.issuer = issuer;
        this.notifications = notifications;
    }

    /** Returns how many were issued. */
    @Transactional
    public int issueFor(YearMonth month) {
        List<UUID> issued = invoices.issueFor(month);
        List<String> missing = issuer.view().missing();
        if (!missing.isEmpty()) {
            if (!issued.isEmpty()) {
                log.warn("{} invoice(s) for {} were not emailed: our own details on invoices are missing {}",
                        issued.size(), month, missing);
            }
            return issued.size();
        }
        for (UUID id : issued) {
            documents.fix(id);
            queue(id, "invoice-issued:" + id);
        }
        return issued.size();
    }

    /** Emails an invoice to its merchant now, again if it went before. */
    @Transactional
    public void send(UUID invoiceId) {
        invoices.get(invoiceId).orElseThrow(() -> ApiException.notFound("Invoice"));
        documents.requireComplete();
        if (recipient(invoiceId) == null) {
            throw new ApiException(ErrorCode.CONFLICT, "The merchant has no email address to send it to");
        }
        documents.fix(invoiceId);
        queue(invoiceId, "invoice-sent:" + Ids.newId());
    }

    private void queue(UUID id, String key) {
        InvoiceDocuments.Document d = documents.of(id);
        notifications.queue(new Notifications.NewMessage(MessagingChannel.EMAIL, PURPOSE, key, d.merchantId(), id,
                recipient(id), subject(d), body(d), true));
    }

    private String recipient(UUID invoiceId) {
        String email = jdbc.sql("""
                        select coalesce(b.contact_email, m.contact_email, '') from invoices i
                        join merchants m on m.id = i.merchant_id
                        left join merchant_billing b on b.merchant_id = i.merchant_id
                        where i.id = :id
                        """)
                .param("id", invoiceId).query(String.class).single();
        return email.isBlank() ? null : email;
    }

    private static String subject(InvoiceDocuments.Document d) {
        String s = (d.test() ? "[TEST] " : "") + "Invoice " + d.number() + " from " + d.issuer().legalName();
        return s.length() <= 200 ? s : s.substring(0, 200);
    }

    private static String body(InvoiceDocuments.Document d) {
        StringBuilder b = new StringBuilder("Dear ").append(d.buyer().legalName()).append(",\n\n");
        if (d.test()) {
            b.append("This is a test invoice, made from test payments. Please do not pay it.\n\n");
        }
        b.append("Invoice ").append(d.number()).append(" for our payment service fees in ")
                .append(MONTH.format(d.periodStart())).append(" is attached.\n\n");
        if (d.amountDue() == 0) {
            b.append("It is paid in full. Thank you.\n");
        } else {
            b.append("Amount due: ").append(d.currency()).append(' ')
                    .append(NumberFormat.getIntegerInstance(Locale.ENGLISH).format(d.amountDue())).append('\n')
                    .append("Due date: ").append(DAY.format(d.dueOn())).append("\n\n")
                    .append("How to pay is on the invoice. Please quote ").append(d.number())
                    .append(" with your payment.\n");
        }
        return b.append("\nIt is also in your merchant portal, with the payments it covers.\n\n")
                .append(d.issuer().legalName()).append('\n').toString();
    }
}
