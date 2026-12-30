package com.mobilemoney.gateway.ui.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.billing.InvoiceDocuments;
import com.mobilemoney.gateway.billing.Invoices;
import com.mobilemoney.gateway.billing.MerchantBilling;
import com.mobilemoney.gateway.billing.PdfResponses;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.user.AppUserDetails;

/** A merchant's own billing: whether payments are blocked, what is owed, and its invoices. */
@RestController
@RequestMapping("/api/ui/portal")
class UiPortalBillingController {

    private static final int MAX_PAGE_SIZE = 200;

    record InvoicePage(List<Invoices.Invoice> items, int page, int size, long total) {}

    /** A payment towards an invoice, without internals (who recorded it, the Fineract booking). */
    record Payment(UUID id, long amount, PaymentChannel channel, String reference, LocalDate paidOn) {}

    record InvoiceDetail(Invoices.Invoice invoice, List<Payment> payments, InvoiceDocuments.Document document) {}

    private final Invoices invoices;
    private final MerchantBilling billing;
    private final InvoiceDocuments documents;

    UiPortalBillingController(Invoices invoices, MerchantBilling billing, InvoiceDocuments documents) {
        this.documents = documents;
        this.invoices = invoices;
        this.billing = billing;
    }

    @GetMapping("/billing")
    MerchantBilling.Status billing(@AuthenticationPrincipal AppUserDetails user) {
        return billing.status(user.merchantId());
    }

    @GetMapping("/invoices")
    InvoicePage invoices(@AuthenticationPrincipal AppUserDetails user,
                         @RequestParam(required = false) Invoices.State state,
                         @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        int p = Math.max(page, 0);
        int s = Math.clamp(size, 1, MAX_PAGE_SIZE);
        Invoices.Page found = invoices.list(user.merchantId(), state, p * s, s);
        return new InvoicePage(found.items(), p, s, found.total());
    }

    /** Another merchant's invoice is a plain 404, so ids can't be probed. */
    @GetMapping("/invoices/{id}")
    InvoiceDetail invoice(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id) {
        Invoices.Invoice invoice = own(user, id);
        return new InvoiceDetail(invoice, invoices.payments(id).stream()
                .map(p -> new Payment(p.id(), p.amount(), p.channel(), p.reference(), p.paidOn()))
                .toList(), documents.of(id));
    }

    @GetMapping("/invoices/{id}/pdf")
    ResponseEntity<byte[]> pdf(@AuthenticationPrincipal AppUserDetails user, @PathVariable UUID id,
                               @RequestParam(defaultValue = "false") boolean download) {
        own(user, id);
        return PdfResponses.of(documents, documents.of(id), download);
    }

    /** This month so far, as the invoice it will become. 409 for a merchant that gets no invoices. */
    @GetMapping("/invoice-draft")
    InvoiceDocuments.Document draft(@AuthenticationPrincipal AppUserDetails user) {
        return documents.draft(user.merchantId());
    }

    @GetMapping("/invoice-draft/pdf")
    ResponseEntity<byte[]> draftPdf(@AuthenticationPrincipal AppUserDetails user,
                                    @RequestParam(defaultValue = "false") boolean download) {
        return PdfResponses.of(documents, documents.draft(user.merchantId()), download);
    }

    private Invoices.Invoice own(AppUserDetails user, UUID id) {
        return invoices.get(id).filter(i -> i.merchantId().equals(user.merchantId()))
                .orElseThrow(() -> ApiException.notFound("Invoice"));
    }
}
