package com.mobilemoney.gateway.billing;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.util.Matrix;

/** Draws an invoice on one A4 page: smaller when very long names and addresses would not fit. */
final class InvoicePdf {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);
    private static final Color INK = new Color(0x1a, 0x1a, 0x1a);
    private static final Color GREY = new Color(0x6b, 0x6b, 0x6b);
    private static final Color LINE = new Color(0xd9, 0xd9, 0xd9);
    private static final Color SHADE = new Color(0xf4, 0xf4, 0xf4);
    private static final Color RED = new Color(0xb4, 0x23, 0x18);
    private static final Color GREEN = new Color(0x1c, 0x7a, 0x46);
    private static final float LEFT = 50;
    private static final float RIGHT = PDRectangle.A4.getWidth() - 50;
    private static final float MIDDLE = 320;
    private static final float TOP = 790;
    /** Above the footer. */
    private static final float BOTTOM = 80;

    private final InvoiceDocuments.Document d;
    private final PDDocument pdf;
    private final PDPageContentStream out;
    private final PDFont regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    private final PDFont bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
    private PDFont fallback;

    private InvoicePdf(InvoiceDocuments.Document d, PDDocument pdf, PDPageContentStream out) {
        this.d = d;
        this.pdf = pdf;
        this.out = out;
    }

    static byte[] render(InvoiceDocuments.Document d) {
        Drawn first = draw(d, 1);
        return first.lowest() >= BOTTOM ? first.pdf()
                : draw(d, (TOP - BOTTOM) / (TOP - first.lowest())).pdf();
    }

    private record Drawn(byte[] pdf, float lowest) {}

    private static Drawn draw(InvoiceDocuments.Document d, float scale) {
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            pdf.addPage(page);
            pdf.getDocumentInformation().setTitle(d.draft() ? "Draft invoice" : "Invoice " + d.number());
            pdf.getDocumentCatalog().setLanguage("en-UG");
            float lowest;
            try (PDPageContentStream out = new PDPageContentStream(pdf, page)) {
                InvoicePdf invoice = new InvoicePdf(d, pdf, out);
                invoice.footer();
                // Shrunk towards the top, in the middle of the page.
                out.transform(new Matrix(scale, 0, 0, scale, (1 - scale) * (LEFT + RIGHT) / 2, (1 - scale) * TOP));
                lowest = invoice.body();
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            pdf.save(bytes);
            return new Drawn(bytes.toByteArray(), lowest);
        } catch (IOException e) {
            throw new UncheckedIOException("The invoice's PDF could not be made", e);
        }
    }

    /** Returns the lowest point drawn. */
    private float body() throws IOException {
        float y = TOP;
        String banner = d.draft() ? "DRAFT: this month so far. Not an invoice yet, nothing to pay."
                : d.test() ? "TEST: made from test payments. Do not pay this invoice." : null;
        if (d.draft() && d.test()) {
            banner = "DRAFT from test payments. Not an invoice, nothing to pay.";
        }
        if (banner != null) {
            fill(LEFT, y - 8, RIGHT - LEFT, 24, new Color(0xfd, 0xf0, 0xd5));
            text(banner, LEFT + 10, y, bold, 10, new Color(0x8a, 0x4b, 0x00));
            y -= 42;
        }

        // Who it is from, and which invoice it is.
        BillingIssuer.Details us = d.issuer();
        float from = block(LEFT, y, 250, 15, or(us.legalName(), "[Business name not set]"), lines(
                or(us.address(), "[Address not set]"), us.tin() == null ? "[TIN not set]" : "TIN " + us.tin(),
                us.phone(), us.email()));
        right("INVOICE", RIGHT, y - 4, bold, 24, INK);
        right(d.draft() ? "Draft" : d.number(), RIGHT, y - 24, regular, 11, GREY);
        if (!d.draft() && d.amountDue() == 0) {
            right("PAID", RIGHT, y - 44, bold, 13, GREEN);
        }
        y = Math.min(from, y - 48) - 8;
        rule(y);
        y -= 24;

        // Who it is for, and its dates.
        InvoiceDocuments.Buyer to = d.buyer();
        text("Bill to", LEFT, y, regular, 9, GREY);
        float buyer = block(LEFT, y - 16, 250, 12, to.legalName(), lines(to.address(),
                to.tin() == null ? null : "TIN " + to.tin(), "Merchant code " + to.code()));
        float dates = y;
        dates = fact("Period", DAY.format(d.periodStart()) + " to " + DAY.format(d.periodEnd()), dates);
        dates = fact(d.draft() ? "Will be issued" : "Issued", DAY.format(d.issuedOn()), dates);
        dates = fact(d.draft() ? "Will be due" : "Due", DAY.format(d.dueOn()), dates);
        y = Math.min(buyer, dates) - 26;

        y = table(y);
        y = totals(y) - 30;
        if (d.efrisFdn() != null) {
            text("EFRIS fiscal document number " + d.efrisFdn() + (d.efrisVerificationCode() == null ? ""
                    : "   Verification code " + d.efrisVerificationCode()), LEFT, y, regular, 9, INK);
            y -= 26;
        }
        if (!d.draft() && d.amountDue() > 0) {
            y = howToPay(y);
        }
        return y;
    }

    private void footer() throws IOException {
        BillingIssuer.Details us = d.issuer();
        rule(62);
        String contact = us.email() != null ? us.email() : us.phone();
        text("Fees are charged on successful payments only."
                + (contact == null ? "" : " Questions about this invoice: " + contact), LEFT, 46, regular, 8.5f, GREY);
    }

    private float table(float y) throws IOException {
        fill(LEFT, y - 8, RIGHT - LEFT, 24, SHADE);
        text("Description", LEFT + 10, y, bold, 9.5f, INK);
        right("Payments", 345, y, bold, 9.5f, INK);
        right("Collected (" + d.currency() + ")", 445, y, bold, 9.5f, INK);
        right("Fees (" + d.currency() + ")", RIGHT - 10, y, bold, 9.5f, INK);
        y -= 26;
        List<InvoiceDocuments.Line> rows = d.lines().isEmpty()
                ? List.of(new InvoiceDocuments.Line(null, d.payments(), null, d.fee())) : d.lines();
        for (InvoiceDocuments.Line l : rows) {
            text("Payment service fees" + (l.network() == null ? "" : ", " + network(l.network())), LEFT + 10, y,
                    regular, 10, INK);
            right(number(l.payments()), 345, y, regular, 10, INK);
            right(l.volume() == null ? "" : number(l.volume()), 445, y, regular, 10, INK);
            right(number(l.fee()), RIGHT - 10, y, regular, 10, INK);
            rule(y - 9);
            y -= 24;
        }
        return y - 4;
    }

    private float totals(float y) throws IOException {
        if (d.vat() > 0) {
            y = total("Fees", d.fee(), y, regular, INK);
            y = total("VAT", d.vat(), y, regular, INK);
        }
        y = total("Total", d.total(), y, bold, INK);
        if (d.amountPaid() > 0) {
            y = total("Paid", d.amountPaid(), y, regular, INK);
        }
        if (!d.draft()) {
            y -= 8;
            fill(MIDDLE, y - 9, RIGHT - MIDDLE, 26, SHADE);
            y = total("Amount due", d.amountDue(), y, bold, INK) - 4;
        }
        return y;
    }

    private float howToPay(float y) throws IOException {
        BillingIssuer.Details us = d.issuer();
        text("How to pay", LEFT, y, bold, 11, INK);
        y -= 18;
        if (d.test()) {
            text("This is a test invoice. Please do not pay it.", LEFT, y, regular, 10, RED);
            y -= 16;
        }
        if (us.hasBank()) {
            y = pay("Bank", us.bankName() + (us.bankBranch() == null ? "" : ", " + us.bankBranch()), y);
            y = pay("Account name", us.accountName(), y);
            y = pay("Account number", us.accountNumber(), y);
        }
        if (us.paymentNote() != null) {
            y = pay(us.hasBank() ? "Or" : "Pay by", us.paymentNote(), y);
        }
        if (!us.hasBank() && us.paymentNote() == null) {
            text("[Payment details not set]", LEFT, y, regular, 10, GREY);
            y -= 15;
        }
        y = pay("Reference", d.number(), y) - 8;
        text("If it is still unpaid after " + DAY.format(d.graceUntil()) + ", new payments through the gateway stop "
                + "until it is paid.", LEFT, y, regular, 9, GREY);
        return y;
    }

    // --- drawing ---

    /** A heading and lines under it, wrapped; returns where the next line would go. */
    private float block(float x, float y, float width, float size, String heading, List<String> lines)
            throws IOException {
        for (String part : wrap(heading, bold, size, width)) {
            text(part, x, y, bold, size, INK);
            y -= size + 4;
        }
        for (String line : lines) {
            for (String part : wrap(line, regular, 9.5f, width)) {
                text(part, x, y, regular, 9.5f, GREY);
                y -= 13;
            }
        }
        return y;
    }

    private float fact(String label, String value, float y) throws IOException {
        text(label, MIDDLE, y, regular, 9, GREY);
        right(value, RIGHT, y, regular, 9.5f, INK);
        return y - 17;
    }

    private float pay(String label, String value, float y) throws IOException {
        text(label, LEFT, y, regular, 10, GREY);
        for (String part : wrap(value, regular, 10, RIGHT - LEFT - 100)) {
            text(part, LEFT + 100, y, regular, 10, INK);
            y -= 15;
        }
        return y;
    }

    private float total(String label, long amount, float y, PDFont font, Color color) throws IOException {
        text(label, MIDDLE + 10, y, font, 10.5f, color);
        right(d.currency() + " " + number(amount), RIGHT - 10, y, font, 10.5f, color);
        return y - 20;
    }

    private void text(String s, float x, float y, PDFont font, float size, Color color) throws IOException {
        Run r = run(s, font);
        out.beginText();
        out.setFont(r.font(), size);
        out.setNonStrokingColor(color);
        out.newLineAtOffset(x, y);
        out.showText(r.text());
        out.endText();
    }

    private void right(String s, float x, float y, PDFont font, float size, Color color) throws IOException {
        text(s, x - width(s, font, size), y, font, size, color);
    }

    private void rule(float y) throws IOException {
        out.setStrokingColor(LINE);
        out.setLineWidth(0.7f);
        out.moveTo(LEFT, y);
        out.lineTo(RIGHT, y);
        out.stroke();
    }

    private void fill(float x, float y, float width, float height, Color color) throws IOException {
        out.setNonStrokingColor(color);
        out.addRect(x, y, width, height);
        out.fill();
    }

    private List<String> wrap(String s, PDFont font, float size, float width) throws IOException {
        List<String> lines = new ArrayList<>();
        for (String paragraph : s.split("\\R")) {
            StringBuilder line = new StringBuilder();
            for (String word : paragraph.strip().split("\\s+")) {
                while (width(word, font, size) > width) { // longer than a whole line: cut
                    int n = word.length() - 1;
                    while (n > 1 && width(word.substring(0, n), font, size) > width) {
                        n--;
                    }
                    if (!line.isEmpty()) {
                        lines.add(line.toString());
                        line.setLength(0);
                    }
                    lines.add(word.substring(0, n));
                    word = word.substring(n);
                }
                if (!line.isEmpty() && width(line + " " + word, font, size) > width) {
                    lines.add(line.toString());
                    line.setLength(0);
                }
                line.append(line.isEmpty() ? "" : " ").append(word);
            }
            if (!line.isEmpty()) {
                lines.add(line.toString());
            }
        }
        return lines;
    }

    private float width(String s, PDFont font, float size) throws IOException {
        Run r = run(s, font);
        return r.font().getStringWidth(r.text()) / 1000 * size;
    }

    private record Run(PDFont font, String text) {}

    /** The built-in fonts lack letters such as the Luganda "ŋ": then a font from PDFBox, embedded, "?" for the rest. */
    private Run run(String raw, PDFont font) throws IOException {
        String s = raw.replaceAll("\\s", " ").replaceAll("\\p{Cntrl}", "");
        if (encodable(font, s)) {
            return new Run(font, s);
        }
        if (fallback == null) {
            try (InputStream in = PDFont.class.getResourceAsStream(
                    "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")) {
                fallback = PDType0Font.load(pdf, in);
            }
        }
        StringBuilder b = new StringBuilder();
        s.codePoints().forEach(c -> {
            String letter = Character.toString(c);
            b.append(encodable(fallback, letter) ? letter : "?");
        });
        return new Run(fallback, b.toString());
    }

    private static boolean encodable(PDFont font, String s) {
        try {
            font.encode(s);
            return true;
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException e) {
            return false;
        }
    }

    private static List<String> lines(String... lines) {
        List<String> present = new ArrayList<>();
        for (String l : lines) {
            if (l != null) {
                present.add(l);
            }
        }
        return present;
    }

    private static String or(String s, String otherwise) {
        return s == null ? otherwise : s;
    }

    private static String network(String provider) {
        return switch (provider) {
            case "MTN" -> "MTN MoMo";
            case "AIRTEL" -> "Airtel Money";
            default -> provider;
        };
    }

    private static String number(long n) {
        return NumberFormat.getIntegerInstance(Locale.ENGLISH).format(n);
    }
}
