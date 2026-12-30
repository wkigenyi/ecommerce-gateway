package com.mobilemoney.gateway.billing;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.mobilemoney.gateway.common.id.Ids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.AccountingBookings;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.billing.efris.EfrisClient;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Monthly invoices for DIRECT merchants' platform fees (table {@code invoices}).
 *
 * <p>On the 1st, each merchant with fees in the month before (Africa/Kampala) gets one invoice for that month's
 * fees and VAT, fixed from its accounting entries; the detail is the merchant's statement for the period. It is
 * due {@code invoiceDueDays} later, and unpaid {@code graceDays} after that it blocks new LIVE payments
 * ({@link MerchantBilling}).
 *
 * <p>An admin records what the merchant paid; each payment is booked in Fineract as a deposit to the merchant's
 * billing account. An invoice is PAID once payments cover its total.
 */
@Service
public class Invoices {

    private static final Logger log = LoggerFactory.getLogger(Invoices.class);
    private static final DateTimeFormatter NUMBER_MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    public enum Status { ISSUED, PAID }

    /** Derived from the dates: OPEN until due, OVERDUE in the grace days, then BLOCKING; or PAID. */
    public enum State { OPEN, OVERDUE, BLOCKING, PAID }

    public record Invoice(UUID id, String number, UUID merchantId, String merchantCode, String merchantName,
                          LocalDate periodStart, LocalDate periodEnd, String currency, int paymentCount, long fee,
                          long vat, long total, long amountPaid, long amountDue, Status status, State state,
                          LocalDate issuedOn, LocalDate dueOn, LocalDate graceUntil, Instant paidAt,
                          String efrisFdn, String efrisVerificationCode, Instant createdAt, String efrisStatus,
                          String efrisLastError) {}

    /** {@code bookingStatus}: how far the payment is in Fineract (PENDING, POSTED or DEAD). */
    public record InvoicePayment(UUID id, UUID invoiceId, long amount, PaymentChannel channel, String reference,
                                 LocalDate paidOn, String recordedBy, String bookingKey,
                                 AccountingBookings.Status bookingStatus, Instant createdAt) {}

    public record Page(List<Invoice> items, long total) {}

    /** The channels a merchant can pay us through. */
    public static final List<PaymentChannel> PAYMENT_CHANNELS = List.of(PaymentChannel.BANK_TRANSFER,
            PaymentChannel.MTN_COLLECTION, PaymentChannel.AIRTEL_COLLECTION);

    private static final String SELECT = """
            select i.*, m.code as merchant_code, m.name as merchant_name from invoices i
            join merchants m on m.id = i.merchant_id
            """;

    private final JdbcClient jdbc;
    private final AccountingBookings bookings;
    private final GatewayProperties props;
    private final Clock clock;
    private final ObjectProvider<EfrisClient> efris;

    public Invoices(JdbcClient jdbc, AccountingBookings bookings, GatewayProperties props, Clock clock,
                    ObjectProvider<EfrisClient> efris) {
        this.efris = efris;
        this.jdbc = jdbc;
        this.bookings = bookings;
        this.props = props;
        this.clock = clock;
    }

    /** Today in the billing zone (Africa/Kampala). */
    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone()));
    }

    /**
     * Issues the invoices for {@code month} that do not exist yet; returns their ids. Only a month that is over can
     * be invoiced.
     */
    @Transactional
    public List<UUID> issueFor(YearMonth month) {
        LocalDate today = today();
        if (!month.isBefore(YearMonth.from(today))) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Only a month that is over can be invoiced");
        }
        // One issuer at a time, so numbers stay in sequence.
        jdbc.sql("select pg_advisory_xact_lock(hashtext('invoice-numbers'))").query().listOfRows();
        LocalDate start = month.atDay(1);
        LocalDate end = month.atEndOfMonth();
        GatewayProperties.Billing billing = props.billing();
        LocalDate due = today.plusDays(billing.invoiceDueDays());
        LocalDate grace = due.plusDays(billing.graceDays());
        int next = jdbc.sql("select count(*) from invoices where period_start = :s")
                .param("s", Date.valueOf(start)).query(Integer.class).single() + 1;
        record Fees(UUID merchantId, String currency, int n, long fee, long vat) {}
        List<Fees> due_ = jdbc.sql("""
                        select e.merchant_id, e.currency, count(*) as n, sum(e.fee) as fee, sum(e.vat) as vat
                        from accounting_entries e
                        where e.kind = 'DIRECT_PAYMENT_FEE' and e.value_date between :s and :e
                          and not exists (select 1 from invoices i
                                          where i.merchant_id = e.merchant_id and i.period_start = :s)
                        group by e.merchant_id, e.currency
                        having sum(e.fee) + sum(e.vat) > 0
                        order by e.merchant_id
                        """)
                .param("s", Date.valueOf(start)).param("e", Date.valueOf(end))
                .query((rs, i) -> new Fees(rs.getObject("merchant_id", UUID.class), rs.getString("currency"),
                        rs.getInt("n"), rs.getLong("fee"), rs.getLong("vat")))
                .list();
        Timestamp now = Timestamp.from(clock.instant());
        List<UUID> issued = new ArrayList<>();
        for (Fees f : due_) {
            UUID id = Ids.newId();
            issued.add(id);
            String number = "INV-" + NUMBER_MONTH.format(start) + "-" + String.format("%04d", next++);
            jdbc.sql("""
                            insert into invoices (id, number, merchant_id, period_start, period_end, currency,
                                                  payment_count, fee, vat, total, status, issued_on, due_on,
                                                  grace_until, created_at, efris_status, efris_next_attempt_at)
                            values (:id, :number, :m, :s, :e, :currency, :n, :fee, :vat, :total, 'ISSUED', :today,
                                    :due, :grace, :now, :efris, :efrisAt)
                            """)
                    // Submitted to EFRIS by EfrisSubmissions, when an EFRIS client is set up.
                    .param("efris", efris.getIfAvailable() == null ? null : "PENDING")
                    .param("efrisAt", efris.getIfAvailable() == null ? null : now)
                    .param("id", id).param("number", number)
                    .param("m", f.merchantId()).param("s", Date.valueOf(start)).param("e", Date.valueOf(end))
                    .param("currency", f.currency()).param("n", f.n()).param("fee", f.fee()).param("vat", f.vat())
                    .param("total", f.fee() + f.vat()).param("today", Date.valueOf(today))
                    .param("due", Date.valueOf(due)).param("grace", Date.valueOf(grace)).param("now", now)
                    .update();
            log.info("Issued invoice {} to merchant {}: {} {} for {} payments", number, f.merchantId(),
                    f.fee() + f.vat(), f.currency(), f.n());
        }
        return issued;
    }

    /** {@code merchantId} and {@code state} are optional. Newest first. */
    @Transactional(readOnly = true)
    public Page list(UUID merchantId, State state, int offset, int limit) {
        LocalDate today = today();
        String where = """
                where (cast(:m as uuid) is null or i.merchant_id = :m)
                  and (cast(:state as varchar) is null
                       or (:state = 'PAID' and i.status = 'PAID')
                       or (:state = 'OPEN' and i.status = 'ISSUED' and i.due_on >= :today)
                       or (:state = 'OVERDUE' and i.status = 'ISSUED' and i.due_on < :today
                           and i.grace_until >= :today)
                       or (:state = 'BLOCKING' and i.status = 'ISSUED' and i.grace_until < :today))
                """;
        String stateName = state == null ? null : state.name();
        List<Invoice> items = jdbc.sql(SELECT + where + " order by i.period_start desc, i.number desc "
                        + "limit :limit offset :offset")
                .param("m", merchantId).param("state", stateName).param("today", Date.valueOf(today))
                .param("limit", limit).param("offset", offset)
                .query((rs, n) -> row(rs, today))
                .list();
        long total = jdbc.sql("select count(*) from invoices i " + where)
                .param("m", merchantId).param("state", stateName).param("today", Date.valueOf(today))
                .query(Long.class).single();
        return new Page(items, total);
    }

    @Transactional(readOnly = true)
    public Optional<Invoice> get(UUID id) {
        LocalDate today = today();
        return jdbc.sql(SELECT + " where i.id = :id").param("id", id)
                .query((rs, n) -> row(rs, today)).optional();
    }

    /** Unpaid invoices of a merchant, oldest first. */
    @Transactional(readOnly = true)
    public List<Invoice> unpaid(UUID merchantId) {
        LocalDate today = today();
        return jdbc.sql(SELECT + " where i.merchant_id = :m and i.status = 'ISSUED' order by i.period_start")
                .param("m", merchantId)
                .query((rs, n) -> row(rs, today)).list();
    }

    @Transactional(readOnly = true)
    public List<InvoicePayment> payments(UUID invoiceId) {
        return jdbc.sql("""
                        select p.*, b.booking_key, b.status as booking_status from invoice_payments p
                        left join accounting_bookings b on b.id = p.booking_id
                        where p.invoice_id = :i order by p.paid_on, p.created_at
                        """)
                .param("i", invoiceId)
                .query((rs, n) -> {
                    String bookingStatus = rs.getString("booking_status");
                    return new InvoicePayment(rs.getObject("id", UUID.class), invoiceId, rs.getLong("amount"),
                            PaymentChannel.valueOf(rs.getString("channel")), rs.getString("reference"),
                            rs.getDate("paid_on").toLocalDate(), rs.getString("recorded_by"),
                            rs.getString("booking_key"),
                            bookingStatus == null ? null : AccountingBookings.Status.valueOf(bookingStatus),
                            rs.getTimestamp("created_at").toInstant());
                })
                .list();
    }

    /**
     * Records money the merchant paid towards an invoice and queues it for Fineract. More than is due is allowed:
     * the rest stays in the merchant's billing account as credit.
     */
    @Transactional
    public InvoicePayment recordPayment(UUID invoiceId, long amount, PaymentChannel channel, String reference,
                                        LocalDate paidOn, String recordedBy) {
        record Locked(UUID merchantId, String currency, long total, long paid, String status) {}
        Locked inv = jdbc.sql("select merchant_id, currency, total, amount_paid, status from invoices "
                        + "where id = :id for update")
                .param("id", invoiceId)
                .query((rs, n) -> new Locked(rs.getObject("merchant_id", UUID.class), rs.getString("currency"),
                        rs.getLong("total"), rs.getLong("amount_paid"), rs.getString("status")))
                .optional()
                .orElseThrow(() -> ApiException.notFound("Invoice"));
        if (Status.PAID.name().equals(inv.status())) {
            throw new ApiException(ErrorCode.CONFLICT, "The invoice is already paid");
        }
        if (!PAYMENT_CHANNELS.contains(channel)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "channel must be one of " + PAYMENT_CHANNELS);
        }
        if (paidOn.isAfter(today())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "paidOn cannot be in the future");
        }
        UUID id = Ids.newId();
        String ref = reference.trim();
        long bookingId = bookings.queueInvoicePayment(id, inv.merchantId(), amount, inv.currency(), channel, ref,
                paidOn);
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.sql("""
                        insert into invoice_payments (id, invoice_id, amount, channel, reference, paid_on,
                                                      recorded_by, booking_id, created_at)
                        values (:id, :invoice, :amount, :channel, :ref, :paidOn, :by, :booking, :now)
                        """)
                .param("id", id).param("invoice", invoiceId).param("amount", amount).param("channel", channel.name())
                .param("ref", ref).param("paidOn", Date.valueOf(paidOn)).param("by", recordedBy)
                .param("booking", bookingId).param("now", now)
                .update();
        boolean paid = inv.paid() + amount >= inv.total();
        jdbc.sql("""
                        update invoices set amount_paid = amount_paid + :amount,
                            status = case when :paid then 'PAID' else status end,
                            paid_at = case when :paid then :now else paid_at end
                        where id = :id
                        """)
                .param("amount", amount).param("paid", paid).param("now", now).param("id", invoiceId)
                .update();
        log.info("Recorded {} {} paid towards invoice {} ({}){}", amount, inv.currency(), invoiceId, channel,
                paid ? ": now PAID" : "");
        return payments(invoiceId).stream().filter(p -> p.id().equals(id)).findFirst().orElseThrow();
    }

    /** The URA EFRIS fiscal document number and verification code, once the invoice is fiscalised there. */
    @Transactional
    public void setEfris(UUID id, String fdn, String verificationCode) {
        int updated = jdbc.sql("""
                        update invoices set efris_fdn = :fdn, efris_verification_code = :code, efris_last_error = null,
                                            efris_status = case when cast(:fdn as varchar) is null then null
                                                                else 'SUBMITTED' end
                        where id = :id
                        """)
                .param("fdn", blankToNull(fdn)).param("code", blankToNull(verificationCode)).param("id", id)
                .update();
        if (updated == 0) {
            throw ApiException.notFound("Invoice");
        }
    }

    private ZoneId zone() {
        GatewayProperties.Fineract f = props.fineract();
        return f == null || f.tenantZone() == null ? ZoneId.of("Africa/Kampala") : f.tenantZone();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    static State state(Status status, LocalDate dueOn, LocalDate graceUntil, LocalDate today) {
        if (status == Status.PAID) {
            return State.PAID;
        }
        if (!today.isAfter(dueOn)) {
            return State.OPEN;
        }
        return today.isAfter(graceUntil) ? State.BLOCKING : State.OVERDUE;
    }

    private static Invoice row(ResultSet rs, LocalDate today) throws SQLException {
        Status status = Status.valueOf(rs.getString("status"));
        LocalDate due = rs.getDate("due_on").toLocalDate();
        LocalDate grace = rs.getDate("grace_until").toLocalDate();
        Timestamp paidAt = rs.getTimestamp("paid_at");
        long total = rs.getLong("total");
        long paid = rs.getLong("amount_paid");
        return new Invoice(rs.getObject("id", UUID.class), rs.getString("number"),
                rs.getObject("merchant_id", UUID.class), rs.getString("merchant_code"), rs.getString("merchant_name"),
                rs.getDate("period_start").toLocalDate(), rs.getDate("period_end").toLocalDate(),
                rs.getString("currency"), rs.getInt("payment_count"), rs.getLong("fee"), rs.getLong("vat"), total,
                paid, Math.max(0, total - paid), status, state(status, due, grace, today),
                rs.getDate("issued_on").toLocalDate(), due, grace, paidAt == null ? null : paidAt.toInstant(),
                rs.getString("efris_fdn"), rs.getString("efris_verification_code"),
                rs.getTimestamp("created_at").toInstant(), rs.getString("efris_status"),
                rs.getString("efris_last_error"));
    }
}
