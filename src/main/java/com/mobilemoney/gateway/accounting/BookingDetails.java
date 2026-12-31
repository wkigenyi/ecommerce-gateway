package com.mobilemoney.gateway.accounting;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.BookingLines.Part;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * One booking and what is behind it, for tracing a line of a merchant's Fineract account to the payments (or the
 * payout, invoice payment, refund...) it stands for.
 */
@Service
public class BookingDetails {

    /** {@code net}: what the booking did to the account's balance. {@code linesUnclear}: see {@link BookingLines}. */
    public record Detail(String key, AccountingEntries.Kind kind, UUID merchantId, String merchantCode,
                         String merchantName, SavingsProduct product, String fineractAccountNo, ProviderCode provider,
                         LocalDate valueDate, int payments, long amount, long fee, long vat, long net, String currency,
                         AccountingBookings.Status status, int attempts, Instant nextAttemptAt, String lastError,
                         Instant createdAt, Instant postedAt, Instant verifiedAt, String receipt, List<Line> lines,
                         boolean linesUnclear, Source source) {}

    /** A line in Fineract, {@code amount} signed as there. {@code transactionId}: null until posted, or not known. */
    public record Line(Part part, long amount, Long transactionId) {}

    public enum SourceType { PAYMENTS, PAYOUT, INVOICE_PAYMENT, CARD_TRANSFER, CARD_REFUND, CARD_DISPUTE, CARD_WRITE_OFF }

    /**
     * What the booking is for. PAYMENTS: its payments are listed separately. PAYOUT: {@code batchId}. INVOICE_PAYMENT:
     * {@code invoiceId}. CARD_REFUND, CARD_DISPUTE: {@code paymentId}. CARD_TRANSFER: {@code otherBookingKey}, the
     * other half of the release or cover. {@code reference}: the batch or invoice number.
     */
    public record Source(SourceType type, UUID batchId, UUID invoiceId, UUID paymentId, String reference,
                         String otherBookingKey) {}

    /** {@code providerRef}: the network's own transaction id. {@code net}: as on the merchant's statement. */
    public record Payment(UUID paymentId, String merchantReference, ProviderCode provider, String providerRef,
                          Instant completedAt, long amount, long fee, long vat, long net) {}

    /** What a search finds. {@code part}: which line of the booking matched, or null for its key. */
    public record Hit(String key, AccountingEntries.Kind kind, UUID merchantId, String merchantCode,
                      String merchantName, LocalDate valueDate, long amount, long fee, long vat, String currency,
                      AccountingBookings.Status status, Part part) {}

    /** A Fineract savings transaction id, also as its journal entries show it ("S4242"). */
    private static final Pattern TRANSACTION = Pattern.compile("[Ss]?(\\d{1,18})");

    private final JdbcClient jdbc;

    public BookingDetails(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 404 when there is no such booking. */
    @Transactional(readOnly = true)
    public Detail byKey(String key) {
        return jdbc.sql("""
                        select b.*, m.code as merchant_code, m.name as merchant_name, a.fineract_account_no
                        from accounting_bookings b
                        join merchants m on m.id = b.merchant_id
                        left join fineract_merchant_accounts a on a.merchant_id = b.merchant_id
                                                               and a.product = b.product
                        where b.booking_key = :key
                        """)
                .param("key", key)
                .query(this::detail)
                .optional().orElseThrow(() -> ApiException.notFound("Booking"));
    }

    /** By booking key (a deposit's external id in Fineract) or Fineract transaction id. */
    @Transactional(readOnly = true)
    public List<Hit> search(String query) {
        String q = query.strip();
        Matcher m = TRANSACTION.matcher(q);
        Long tx = m.matches() ? Long.valueOf(m.group(1)) : null;
        return jdbc.sql("""
                        select b.*, m.code as merchant_code, m.name as merchant_name
                        from accounting_bookings b join merchants m on m.id = b.merchant_id
                        where b.booking_key = :q or b.fineract_transaction_id = :tx or b.fee_transaction_id = :tx
                           or b.vat_transaction_id = :tx
                        order by b.id
                        """)
                .param("q", q).param("tx", tx, java.sql.Types.BIGINT)
                .query((rs, n) -> new Hit(rs.getString("booking_key"),
                        AccountingEntries.Kind.valueOf(rs.getString("kind")), rs.getObject("merchant_id", UUID.class),
                        rs.getString("merchant_code"), rs.getString("merchant_name"),
                        rs.getDate("value_date").toLocalDate(), rs.getLong("amount"), rs.getLong("fee"),
                        rs.getLong("vat"), rs.getString("currency"),
                        AccountingBookings.Status.valueOf(rs.getString("status")), tx == null ? null
                                : tx.equals(rs.getObject("fee_transaction_id")) ? Part.FEE
                                : tx.equals(rs.getObject("vat_transaction_id")) ? Part.VAT : Part.AMOUNT))
                .list();
    }

    /** The booking's payments, in the order they were made. Empty for a booking that is not of payments. */
    @Transactional(readOnly = true)
    public List<Payment> payments(String key, int offset, int limit) {
        return jdbc.sql("""
                        select e.payment_id, p.merchant_reference, e.provider,
                               coalesce(p.provider_ref, e.provider_ref) as provider_ref, p.completed_at, e.amount,
                               e.fee, e.vat
                        from accounting_entries e
                        join accounting_bookings b on b.id = e.booking_id
                        join payments p on p.id = e.payment_id
                        where b.booking_key = :key
                        order by p.completed_at, e.id
                        limit :limit offset :offset
                        """)
                .param("key", key).param("limit", limit).param("offset", offset)
                .query((rs, n) -> new Payment(rs.getObject("payment_id", UUID.class),
                        rs.getString("merchant_reference"), ProviderCode.valueOf(rs.getString("provider")),
                        rs.getString("provider_ref"), instant(rs, "completed_at"), rs.getLong("amount"),
                        rs.getLong("fee"), rs.getLong("vat"),
                        rs.getLong("amount") - rs.getLong("fee") - rs.getLong("vat")))
                .list();
    }

    /** Every payment of the booking, for a spreadsheet. */
    @Transactional(readOnly = true)
    public String csv(String key) {
        Detail d = byKey(key);
        StringBuilder sb = new StringBuilder("booking_key,value_date,payment_id,merchant_reference,provider,"
                + "provider_reference,completed_at,amount,fee,vat,net,currency\n");
        for (Payment p : payments(key, 0, Integer.MAX_VALUE)) {
            sb.append(String.join(",", d.key(), d.valueDate().toString(), p.paymentId().toString(),
                    csvText(p.merchantReference()), p.provider().name(), csvText(p.providerRef()),
                    p.completedAt() == null ? "" : p.completedAt().toString(), String.valueOf(p.amount()),
                    String.valueOf(p.fee()), String.valueOf(p.vat()), String.valueOf(p.net()), d.currency()))
                    .append('\n');
        }
        return sb.toString();
    }

    /** Quoted when needed. The merchant chose its reference, so one a spreadsheet would run as a formula is text. */
    static String csvText(String s) {
        if (s == null) {
            return "";
        }
        String t = !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 ? "'" + s : s;
        return t.contains(",") || t.contains("\"") || t.contains("\n") || t.contains("\r")
                ? "\"" + t.replace("\"", "\"\"") + "\"" : t;
    }

    private Detail detail(ResultSet rs, int n) throws SQLException {
        AccountingEntries.Kind kind = AccountingEntries.Kind.valueOf(rs.getString("kind"));
        long amount = rs.getLong("amount");
        long fee = rs.getLong("fee");
        long vat = rs.getLong("vat");
        long moved = kind.withdrawal() ? -amount : amount;
        List<Line> lines = new ArrayList<>();
        if (!kind.feeOnly() && amount > 0) {
            lines.add(new Line(Part.AMOUNT, moved, (Long) rs.getObject("fineract_transaction_id")));
        }
        if (fee > 0) {
            lines.add(new Line(Part.FEE, -fee, (Long) rs.getObject("fee_transaction_id")));
        }
        if (vat > 0) {
            lines.add(new Line(Part.VAT, -vat, (Long) rs.getObject("vat_transaction_id")));
        }
        String provider = rs.getString("provider");
        AccountingBookings.Status status = AccountingBookings.Status.valueOf(rs.getString("status"));
        return new Detail(rs.getString("booking_key"), kind, rs.getObject("merchant_id", UUID.class),
                rs.getString("merchant_code"), rs.getString("merchant_name"),
                SavingsProduct.valueOf(rs.getString("product")), rs.getString("fineract_account_no"),
                provider == null ? null : ProviderCode.valueOf(provider), rs.getDate("value_date").toLocalDate(),
                rs.getInt("payment_count"), amount, fee, vat, moved - fee - vat, rs.getString("currency"), status,
                rs.getInt("attempts"),
                status == AccountingBookings.Status.PENDING ? instant(rs, "next_attempt_at") : null,
                rs.getString("last_error"), instant(rs, "created_at"), instant(rs, "posted_at"),
                instant(rs, "verified_at"), rs.getString("receipt"), lines, rs.getBoolean("lines_unclear"),
                source(kind, rs.getLong("id"), (Long) rs.getObject("after_booking_id")));
    }

    private Source source(AccountingEntries.Kind kind, long id, Long after) {
        return switch (kind) {
            case AGGREGATOR_PAYMENT, DIRECT_PAYMENT_FEE, CARD_PAYMENT ->
                    new Source(SourceType.PAYMENTS, null, null, null, null, null);
            case PAYOUT, PAYOUT_FEE -> jdbc.sql("""
                            select s.id, s.number from payout_lines l join settlement_batches s on s.id = l.batch_id
                            where l.booking_id = :id or l.fee_booking_id = :id
                            """)
                    .param("id", id)
                    .query((rs, n) -> new Source(SourceType.PAYOUT, rs.getObject("id", UUID.class), null, null,
                            rs.getString("number"), null))
                    .optional().orElse(null);
            case INVOICE_PAYMENT -> jdbc.sql("""
                            select i.id, i.number from invoice_payments p join invoices i on i.id = p.invoice_id
                            where p.booking_id = :id
                            """)
                    .param("id", id)
                    .query((rs, n) -> new Source(SourceType.INVOICE_PAYMENT, null, rs.getObject("id", UUID.class),
                            null, rs.getString("number"), null))
                    .optional().orElse(null);
            case CARD_RELEASE, CARD_COVER, CARD_RELEASE_IN, CARD_COVER_IN -> new Source(SourceType.CARD_TRANSFER, null,
                    null, null, null, jdbc.sql("""
                            select booking_key from accounting_bookings where id = :after or after_booking_id = :id
                            """)
                    .param("after", after, java.sql.Types.BIGINT).param("id", id)
                    .query(String.class).optional().orElse(null));
            case CARD_REFUND, CARD_REFUND_REVERSAL -> onPayment(SourceType.CARD_REFUND, id, """
                    select payment_id from card_refunds where booking_id = :id or reversal_booking_id = :id
                    """);
            case CHARGEBACK, CHARGEBACK_FEE, CHARGEBACK_REVERSAL -> onPayment(SourceType.CARD_DISPUTE, id, """
                    select payment_id from card_disputes
                    where booking_id = :id or fee_booking_id = :id or reversal_booking_id = :id
                    """);
            case CARD_WRITE_OFF -> new Source(SourceType.CARD_WRITE_OFF, null, null, null, null, null);
        };
    }

    private Source onPayment(SourceType type, long bookingId, String sql) {
        return jdbc.sql(sql).param("id", bookingId).query(UUID.class).optional()
                .map(p -> new Source(type, null, null, p, null, null)).orElse(null);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }
}
