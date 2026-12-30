package com.mobilemoney.gateway.billing;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/** The invoice as drawn. The samples are left in build/invoice-samples, to look at. */
class InvoicePdfTest {

    static final BillingIssuer.Details US = new BillingIssuer.Details("Example Payments Ltd",
            "Plot 1, Example Road\nKampala, Uganda", "1000000001", "billing@example.com", "+256 700 000000",
            "Example Bank", "Main branch", "Example Payments Ltd", "0000000000", "MTN MoMo to 0770 000000");
    static final InvoiceDocuments.Buyer SHOP = new InvoiceDocuments.Buyer("Kampala Books Ltd", "Plot 2, Shop Street",
            "1000000002", "kampala-books");

    @Test
    void anUnpaidInvoiceSaysWhoWhatAndHowToPay() throws IOException {
        String text = text("unpaid", document(US, SHOP, "INV-202611-0001", 468, 1_000, false));
        assertThat(text).contains("INVOICE", "INV-202611-0001", "Example Payments Ltd", "TIN 1000000001",
                "Plot 1, Example Road", "Kampala Books Ltd", "TIN 1000000002", "1 November 2026 to 30 November 2026",
                "15 December 2026", "MTN MoMo", "Airtel Money", "UGX 2,600", "UGX 468", "UGX 3,068", "Amount due",
                "UGX 2,068", "Example Bank, Main branch", "0000000000", "MTN MoMo to 0770 000000",
                "after 22 December 2026");
        assertThat(text).doesNotContain("DRAFT", "TEST", "PAID", "not set");
    }

    @Test
    void aPaidOneAsksForNothing() throws IOException {
        String text = text("paid", document(US, SHOP, "INV-202611-0002", 0, 2_600, false));
        assertThat(text).contains("PAID", "UGX 0").doesNotContain("How to pay", "VAT");
    }

    @Test
    void aDraftIsMarkedAndMissingDetailsAreShown() throws IOException {
        String text = text("draft", document(BillingIssuer.Details.NONE,
                new InvoiceDocuments.Buyer("Kampala Books", null, null, "kampala-books"), null, 0, 0, true));
        assertThat(text).contains("DRAFT", "nothing to pay", "[Business name not set]", "[TIN not set]",
                "Will be issued").doesNotContain("How to pay", "Amount due");
    }

    @Test
    void aMaskedTinIsEnoughOnlyOnATestInstallation() {
        BillingIssuer.Details masked = new BillingIssuer.Details("Example Payments Ltd", "Plot 1", "XXXXXXXXXX", null,
                null, null, null, null, null, "MTN MoMo to 0770 000000");
        assertThat(masked.missing(true)).isEmpty();
        assertThat(masked.missing(false)).containsExactly("tin");
        assertThat(US.missing(false)).isEmpty();
    }

    @Test
    void longTextAndLettersOutsideTheBasicFontsFit() throws IOException {
        String longName = "Ŋŋoma n’Abaana Café & Sons 图 " + "Enterprises ".repeat(12);
        BillingIssuer.Details us = new BillingIssuer.Details(longName, "x".repeat(300), "1000000001", null, null, "Bank",
                null, "Name", "123", "word ".repeat(60));
        String text = text("long", document(us, new InvoiceDocuments.Buyer(longName, "y".repeat(300), null, "m"),
                "INV-202611-0003", 468, 500, false));
        assertThat(text).contains("Ŋŋoma", "Café", "?", "Reference");
    }

    private static InvoiceDocuments.Document document(BillingIssuer.Details us, InvoiceDocuments.Buyer buyer,
                                                      String number, long vat, long paid, boolean test) {
        LocalDate start = LocalDate.of(2026, 11, 1);
        long total = 2_600 + vat;
        return new InvoiceDocuments.Document(number, UUID.randomUUID(), us, us.missing(test), buyer, false, number == null,
                test, start, LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 15),
                LocalDate.of(2026, 12, 22), "UGX", List.of(new InvoiceDocuments.Line("MTN", 12, 420_000L, 2_100),
                        new InvoiceDocuments.Line("AIRTEL", 3, 100_000L, 500)), 15, 2_600, vat, total, paid,
                total - paid, null, null);
    }

    private static String text(String name, InvoiceDocuments.Document d) throws IOException {
        byte[] pdf = InvoicePdf.render(d);
        Path dir = Files.createDirectories(Path.of("build", "invoice-samples"));
        Files.write(dir.resolve(name + ".pdf"), pdf);
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isEqualTo(1);
            return new PDFTextStripper().getText(doc);
        }
    }
}
