package com.mobilemoney.gateway.admin.api;

import java.security.Principal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.billing.Invoices;
import com.mobilemoney.gateway.billing.MerchantBilling;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.billing.InvoiceReminders;
import com.mobilemoney.gateway.billing.efris.EfrisSubmissions;
import com.mobilemoney.gateway.merchant.MerchantService;

/** Invoices and billing settings for DIRECT merchants. Also under {@code /api/ui/admin}. */
@RestController
class AdminBillingController {

    private static final int MAX_PAGE_SIZE = 200;

    record InvoicePage(List<Invoices.Invoice> items, int page, int size, long total) {}

    record InvoiceDetail(Invoices.Invoice invoice, List<Invoices.InvoicePayment> payments) {}

    record IssueResponse(YearMonth month, int issued) {}

    record PaymentRequest(@NotNull @Min(1) Long amount, @NotNull PaymentChannel channel,
                          @NotBlank @Size(max = 100) String reference, @NotNull LocalDate paidOn) {}

    record EfrisRequest(@Size(max = 64) String efrisFdn, @Size(max = 64) String efrisVerificationCode) {}

    record CreditLimitRequest(@Min(0) Long creditLimit) {}

    /** Where invoice reminders go. Blank clears one. */
    record ContactsRequest(@Size(max = 254) String email, @Size(max = 20) String phone) {}

    record RemindersRun(int queued) {}

    record BillingResponse(MerchantBilling.Settings settings, MerchantBilling.Status status) {}

    private final Invoices invoices;
    private final MerchantBilling billing;
    private final MerchantService merchants;
    private final InvoiceReminders reminders;
    private final EfrisSubmissions efris;

    AdminBillingController(Invoices invoices, MerchantBilling billing, MerchantService merchants,
                           InvoiceReminders reminders, EfrisSubmissions efris) {
        this.reminders = reminders;
        this.efris = efris;
        this.invoices = invoices;
        this.billing = billing;
        this.merchants = merchants;
    }

    /** {@code state}: OPEN, OVERDUE, BLOCKING or PAID. Newest first. */
    @GetMapping({"/api/admin/invoices", "/api/ui/admin/invoices"})
    InvoicePage list(@RequestParam(required = false) UUID merchantId,
                     @RequestParam(required = false) Invoices.State state,
                     @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        int p = Math.max(page, 0);
        int s = Math.clamp(size, 1, MAX_PAGE_SIZE);
        Invoices.Page found = invoices.list(merchantId, state, p * s, s);
        return new InvoicePage(found.items(), p, s, found.total());
    }

    @GetMapping({"/api/admin/invoices/{id}", "/api/ui/admin/invoices/{id}"})
    InvoiceDetail get(@PathVariable UUID id) {
        return detail(id);
    }

    /** Records money the merchant paid; it is booked in Fineract and may lift a block at once. */
    @PostMapping({"/api/admin/invoices/{id}/payments", "/api/ui/admin/invoices/{id}/payments"})
    InvoiceDetail recordPayment(@PathVariable UUID id, @Valid @RequestBody PaymentRequest req, Principal who) {
        Invoices.InvoicePayment p = invoices.recordPayment(id, req.amount(), req.channel(), req.reference(),
                req.paidOn(), who.getName());
        InvoiceDetail d = detail(p.invoiceId());
        billing.evaluate(d.invoice().merchantId());
        return d;
    }

    /** The EFRIS fiscal document number and verification code (blank clears). */
    @PatchMapping({"/api/admin/invoices/{id}", "/api/ui/admin/invoices/{id}"})
    InvoiceDetail setEfris(@PathVariable UUID id, @Valid @RequestBody EfrisRequest req) {
        invoices.setEfris(id, req.efrisFdn(), req.efrisVerificationCode());
        return detail(id);
    }

    /** Issues a month's missing invoices now (normally done on the 1st). {@code month}: YYYY-MM, over already. */
    @PostMapping({"/api/admin/invoices/issue", "/api/ui/admin/invoices/issue"})
    IssueResponse issue(@RequestParam YearMonth month) {
        return new IssueResponse(month, invoices.issueFor(month));
    }

    @GetMapping({"/api/admin/merchants/{id}/billing", "/api/ui/admin/merchants/{id}/billing"})
    BillingResponse billing(@PathVariable UUID id) {
        merchants.get(id); // 404 for unknown merchants
        return new BillingResponse(billing.settings(id), billing.status(id));
    }

    /** {@code creditLimit}: UGX the merchant may owe before new LIVE payments stop; 0 = prepaid, null = default. */
    @PutMapping({"/api/admin/merchants/{id}/billing", "/api/ui/admin/merchants/{id}/billing"})
    BillingResponse setCreditLimit(@PathVariable UUID id, @Valid @RequestBody CreditLimitRequest req) {
        merchants.get(id);
        billing.setCreditLimit(id, req.creditLimit());
        return billing(id);
    }

    @GetMapping({"/api/admin/merchants/{id}/billing-contacts", "/api/ui/admin/merchants/{id}/billing-contacts"})
    InvoiceReminders.Contacts contacts(@PathVariable UUID id) {
        merchants.get(id);
        return reminders.contacts(id);
    }

    @PutMapping({"/api/admin/merchants/{id}/billing-contacts", "/api/ui/admin/merchants/{id}/billing-contacts"})
    InvoiceReminders.Contacts setContacts(@PathVariable UUID id, @Valid @RequestBody ContactsRequest req) {
        merchants.get(id);
        return reminders.setContacts(id, req.email(), req.phone());
    }

    /** Queues today's invoice reminders now (normally at 08:00 Kampala); each stage goes once. */
    @PostMapping({"/api/admin/invoices/reminders/run", "/api/ui/admin/invoices/reminders/run"})
    RemindersRun runReminders() {
        return new RemindersRun(reminders.run());
    }

    /** Submits an invoice to EFRIS again after its submission FAILED. */
    @PostMapping({"/api/admin/invoices/{id}/efris/retry", "/api/ui/admin/invoices/{id}/efris/retry"})
    InvoiceDetail retryEfris(@PathVariable UUID id) {
        efris.retry(id);
        return detail(id);
    }

    private InvoiceDetail detail(UUID id) {
        Invoices.Invoice invoice = invoices.get(id).orElseThrow(() -> ApiException.notFound("Invoice"));
        return new InvoiceDetail(invoice, invoices.payments(id));
    }
}
