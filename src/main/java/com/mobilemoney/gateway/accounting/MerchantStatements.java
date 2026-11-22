package com.mobilemoney.gateway.accounting;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * A merchant's statement, one line per payment (Fineract has one line per day and provider; this is the detail
 * behind it). Newest first.
 */
@Service
public class MerchantStatements {

    /** {@code AWAITING_DAY_END}: the payment's day is not booked yet; otherwise its booking's status. */
    public static final String AWAITING_DAY_END = "AWAITING_DAY_END";

    /**
     * {@code net}: what the payment did to the account balance (settlement: amount less fee and VAT; billing: minus
     * fee and VAT).
     */
    public record Line(UUID paymentId, String merchantReference, ProviderCode provider, SavingsProduct product,
                       AccountingEntries.Kind kind, LocalDate valueDate, long amount, long fee, long vat, long net,
                       String status, String bookingKey) {}

    public record Totals(long payments, long amount, long fee, long vat, long net) {}

    public record Statement(List<Line> items, long total, Totals totals) {}

    private final JdbcClient jdbc;

    public MerchantStatements(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The retired ledger's entry shape (settlement credits), for the UI until it reads statements. */
    @Deprecated(forRemoval = true)
    public record LedgerEntry(long id, UUID merchantId, UUID paymentId, String entryType, long amount, String currency,
                              String description, java.time.Instant createdAt) {}

    /** Settlement payments as the retired {@code /ledger} endpoint listed them, newest first. */
    @Deprecated(forRemoval = true)
    @Transactional(readOnly = true)
    public List<LedgerEntry> ledgerEntries(UUID merchantId, int offset, int limit) {
        return jdbc.sql("""
                        select e.id, e.merchant_id, e.payment_id, e.amount, e.currency, e.created_at,
                               p.merchant_reference
                        from accounting_entries e join payments p on p.id = e.payment_id
                        where e.merchant_id = :m and e.product = 'MERCHANT_SETTLEMENT'
                        order by e.id desc limit :limit offset :offset
                        """)
                .param("m", merchantId).param("limit", limit).param("offset", offset)
                .query((rs, n) -> new LedgerEntry(rs.getLong("id"), rs.getObject("merchant_id", UUID.class),
                        rs.getObject("payment_id", UUID.class), "CREDIT", rs.getLong("amount"), rs.getString("currency"),
                        "Payment " + rs.getString("merchant_reference"), rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    /** {@code product}, {@code from} and {@code to} (value dates, inclusive) are optional. */
    @Transactional(readOnly = true)
    public Statement statement(UUID merchantId, SavingsProduct product, LocalDate from, LocalDate to, int offset,
                               int limit) {
        String where = """
                where e.merchant_id = :m
                  and (cast(:product as varchar) is null or e.product = :product)
                  and (cast(:from as date) is null or e.value_date >= :from)
                  and (cast(:to as date) is null or e.value_date <= :to)
                """;
        String productName = product == null ? null : product.name();
        Date fromDate = from == null ? null : Date.valueOf(from);
        Date toDate = to == null ? null : Date.valueOf(to);
        List<Line> items = jdbc.sql("""
                        select e.payment_id, p.merchant_reference, e.provider, e.product, e.kind, e.value_date,
                               e.amount, e.fee, e.vat, b.status as booking_status, b.booking_key
                        from accounting_entries e
                        join payments p on p.id = e.payment_id
                        left join accounting_bookings b on b.id = e.booking_id
                        """ + where + """
                        order by e.value_date desc, e.id desc
                        limit :limit offset :offset
                        """)
                .param("m", merchantId).param("product", productName).param("from", fromDate).param("to", toDate)
                .param("limit", limit).param("offset", offset)
                .query((rs, n) -> {
                    long amount = rs.getLong("amount");
                    long fee = rs.getLong("fee");
                    long vat = rs.getLong("vat");
                    String status = rs.getString("booking_status");
                    return new Line(rs.getObject("payment_id", UUID.class), rs.getString("merchant_reference"),
                            ProviderCode.valueOf(rs.getString("provider")),
                            SavingsProduct.valueOf(rs.getString("product")),
                            AccountingEntries.Kind.valueOf(rs.getString("kind")),
                            rs.getDate("value_date").toLocalDate(), amount, fee, vat, amount - fee - vat,
                            status == null ? AWAITING_DAY_END : status, rs.getString("booking_key"));
                })
                .list();
        Totals totals = jdbc.sql("""
                        select count(*) as n, coalesce(sum(e.amount), 0) as amount, coalesce(sum(e.fee), 0) as fee,
                               coalesce(sum(e.vat), 0) as vat
                        from accounting_entries e
                        """ + where)
                .param("m", merchantId).param("product", productName).param("from", fromDate).param("to", toDate)
                .query((rs, n) -> {
                    long amount = rs.getLong("amount");
                    long fee = rs.getLong("fee");
                    long vat = rs.getLong("vat");
                    return new Totals(rs.getLong("n"), amount, fee, vat, amount - fee - vat);
                })
                .single();
        return new Statement(items, totals.payments(), totals);
    }
}
