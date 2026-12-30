package com.mobilemoney.gateway.settlement;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.AccountingBookings;
import com.mobilemoney.gateway.accounting.AccountingEntries;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.provider.mtn.MtnDisbursement;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;

/**
 * Paying AGGREGATOR merchants what we owe them, in settlement batches recorded by hand.
 *
 * <p>An admin proposes a batch (DRAFT): one line per merchant that is due by its schedule and has at least its
 * minimum available. Lines can be changed or removed while DRAFT. Another admin approves it (APPROVED); the money is
 * then sent outside the gateway (bank file or wallet), and each line is recorded as PAID with the bank or wallet
 * reference, which books a withdrawal from the merchant's settlement account in Fineract, or FAILED. The batch is
 * COMPLETED when no line is left PENDING. It can be CANCELLED while nothing in it was paid.
 *
 * <p><b>Available</b> is only what is in the books: the merchant's Fineract settlement balance as last read, less
 * payouts not in that figure yet and less PENDING payout lines. Payments whose day is not booked yet wait for the
 * next payout. A merchant has at most one PENDING line, so money is never put up for payout twice.
 */
@Service
public class SettlementBatches {

    private static final Logger log = LoggerFactory.getLogger(SettlementBatches.class);
    private static final DateTimeFormatter NUMBER_DAY = DateTimeFormatter.BASIC_ISO_DATE;

    public enum BatchStatus { DRAFT, APPROVED, COMPLETED, CANCELLED }

    public enum LineStatus { PENDING, PAID, FAILED, CANCELLED }

    public record Batch(UUID id, String number, BatchStatus status, int lines, long total, long paid,
                        String createdBy, Instant createdAt, String approvedBy, Instant approvedAt,
                        Instant completedAt, String cancelledBy, Instant cancelledAt) {}

    public record Line(UUID id, UUID batchId, UUID merchantId, String merchantCode, String merchantName, long amount,
                       String currency, LineStatus status, PayoutSettings.Method method, String bankName,
                       String bankBranch, String accountName, String accountNumber, String msisdn, String reference,
                       LocalDate paidOn, String recordedBy, String failureReason, String bookingKey,
                       AccountingBookings.Status bookingStatus, Instant createdAt, Instant updatedAt, long fee,
                       long netAmount, SendStatus sendStatus, String providerStatus, String lastSendError) {}

    /**
     * Sending by the gateway (MTN wallets with MTN Disbursements on); null when the line is paid by hand.
     * QUEUED: approved, not sent; SENT: MTN has it; UNKNOWN: the answer to a send was lost, the status check
     * decides; DONE: MTN answered, the line is PAID or FAILED.
     */
    public enum SendStatus { QUEUED, SENT, UNKNOWN, DONE }

    public record BatchDetail(Batch batch, List<Line> lines) {}

    /**
     * A merchant that could be paid. {@code due}: by its schedule; {@code reason} says why it would not be in a new
     * batch (no payout details, under the minimum, not due, already in one), null when it would.
     */
    public record Candidate(UUID merchantId, String merchantCode, String merchantName, long available,
                            long minimumPayout, PayoutSettings.Schedule schedule, LocalDate lastPaidOn, boolean due,
                            boolean hasPayoutDetails, boolean inOpenBatch, String reason) {}

    public record Page<T>(List<T> items, long total) {}

    private static final String BATCH_SELECT = """
            select b.*,
                   (select count(*) from payout_lines l where l.batch_id = b.id and l.status <> 'CANCELLED') as n,
                   (select coalesce(sum(l.amount), 0) from payout_lines l
                     where l.batch_id = b.id and l.status <> 'CANCELLED') as total,
                   (select coalesce(sum(l.amount), 0) from payout_lines l
                     where l.batch_id = b.id and l.status = 'PAID') as paid
            from settlement_batches b
            """;

    private static final String LINE_SELECT = """
            select l.*, m.code as merchant_code, m.name as merchant_name, bk.booking_key, bk.status as booking_status
            from payout_lines l
            join merchants m on m.id = l.merchant_id
            left join accounting_bookings bk on bk.id = l.booking_id
            """;

    private final JdbcClient jdbc;
    private final PayoutSettings settings;
    private final AccountingBookings bookings;
    private final GatewayProperties props;
    private final Clock clock;
    private final ObjectProvider<MtnDisbursement> disbursement;

    public SettlementBatches(JdbcClient jdbc, PayoutSettings settings, AccountingBookings bookings,
                             GatewayProperties props, Clock clock, ObjectProvider<MtnDisbursement> disbursement) {
        this.disbursement = disbursement;
        this.jdbc = jdbc;
        this.settings = settings;
        this.bookings = bookings;
        this.props = props;
        this.clock = clock;
    }

    public LocalDate today() {
        GatewayProperties.Fineract f = props.fineract();
        ZoneId zone = f == null || f.tenantZone() == null ? ZoneId.of("Africa/Kampala") : f.tenantZone();
        return LocalDate.now(clock.withZone(zone));
    }

    // --- what can be paid ---

    /** What the merchant can be paid now (see the class comment); 0 without an open settlement account. */
    @Transactional(readOnly = true)
    public long available(UUID merchantId) {
        return availableExcept(merchantId, null);
    }

    private long availableExcept(UUID merchantId, UUID lineId) {
        long unconfirmed = props.settlement().requireStatement() ? unconfirmed(merchantId) : 0;
        Long value = jdbc.sql("""
                        select coalesce(a.fineract_balance, 0)
                               - coalesce((select sum(b.amount + b.fee) from accounting_bookings b
                                           -- payouts and their fees, and covers of an overdrawn card account, not in
                                           -- the balance read yet; released card money only counts once it is
                                           where b.merchant_id = a.merchant_id
                                             and b.kind in ('PAYOUT', 'PAYOUT_FEE', 'CARD_COVER')
                                             and (b.status <> 'POSTED' or a.balance_synced_at is null
                                                  or b.posted_at > a.balance_synced_at)), 0)
                               - coalesce((select sum(l.amount) from payout_lines l
                                           where l.merchant_id = a.merchant_id and l.status = 'PENDING'
                                             and (cast(:line as uuid) is null or l.id <> :line)), 0)
                        from fineract_merchant_accounts a
                        where a.merchant_id = :m and a.product = 'MERCHANT_SETTLEMENT' and a.status = 'OPEN'
                        """)
                .param("m", merchantId).param("line", lineId)
                .query(Long.class).optional().orElse(0L);
        return Math.max(0, value - unconfirmed);
    }

    /** Mobile money not yet seen on a provider statement (net of fees): it waits, with require-statement. */
    private long unconfirmed(UUID merchantId) {
        return jdbc.sql("""
                        select coalesce(sum(e.amount - e.fee - e.vat), 0) from accounting_entries e
                        where e.merchant_id = :m and e.kind = 'AGGREGATOR_PAYMENT'
                          and not exists (select 1 from provider_statement_lines l
                                          where l.payment_id = e.payment_id
                                            and l.status in ('MATCHED', 'AMOUNT_DIFFERS'))
                        """)
                .param("m", merchantId).query(Long.class).single();
    }

    /** Every merchant with an open settlement account, with whether a new batch would pay it. */
    @Transactional(readOnly = true)
    public List<Candidate> candidates() {
        record Row(UUID id, String code, String name, LocalDate lastPaid, boolean open) {}
        List<Row> rows = jdbc.sql("""
                        select m.id, m.code, m.name,
                               (select max(l.paid_on) from payout_lines l
                                where l.merchant_id = m.id and l.status = 'PAID') as last_paid,
                               exists (select 1 from payout_lines l
                                       where l.merchant_id = m.id and l.status = 'PENDING') as open
                        from merchants m
                        join fineract_merchant_accounts a on a.merchant_id = m.id
                        where a.product = 'MERCHANT_SETTLEMENT' and a.status = 'OPEN'
                        order by m.code
                        """)
                .query((rs, n) -> {
                    Date last = rs.getDate("last_paid");
                    return new Row(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"),
                            last == null ? null : last.toLocalDate(), rs.getBoolean("open"));
                })
                .list();
        LocalDate today = today();
        List<Candidate> out = new ArrayList<>();
        for (Row r : rows) {
            Optional<PayoutSettings.Settings> s = settings.get(r.id());
            long fee = s.map(x -> props.settlement().payoutFee(x.method().name())).orElse(0L);
            // A payout must be more than its fee.
            long minimum = Math.max(s.map(PayoutSettings.Settings::minimumPayout).orElse(settings.platformMinimum()),
                    fee + 1);
            PayoutSettings.Schedule schedule = s.map(PayoutSettings.Settings::schedule)
                    .orElse(settings.platformSchedule());
            long available = available(r.id());
            boolean due = due(schedule, r.lastPaid(), today);
            String reason = r.open() ? "Already in an open batch"
                    : s.isEmpty() ? "No payout details"
                    : available == 0 ? "Nothing available"
                    : available < minimum ? "Under the minimum payout"
                    : !due ? "Not due yet (" + schedule.name().toLowerCase() + ")"
                    : null;
            out.add(new Candidate(r.id(), r.code(), r.name(), available, minimum, schedule, r.lastPaid(), due,
                    s.isPresent(), r.open(), reason));
        }
        return out;
    }

    static boolean due(PayoutSettings.Schedule schedule, LocalDate lastPaid, LocalDate today) {
        if (lastPaid == null) {
            return true;
        }
        return switch (schedule) {
            case DAILY -> lastPaid.isBefore(today);
            case WEEKLY -> ChronoUnit.DAYS.between(lastPaid, today) >= 7;
            case MONTHLY -> lastPaid.withDayOfMonth(1).isBefore(today.withDayOfMonth(1));
        };
    }

    // --- batches ---

    /**
     * Proposes a batch. Without {@code merchantIds}, every candidate a new batch would pay (due, at least the
     * minimum, with payout details). With them, just those merchants, whatever the schedule and minimum, as long as
     * they have payout details and something available. 409 when that leaves nobody.
     */
    @Transactional
    public BatchDetail create(List<UUID> merchantIds, String by) {
        List<Candidate> chosen;
        if (merchantIds == null || merchantIds.isEmpty()) {
            chosen = candidates().stream().filter(c -> c.reason() == null).toList();
        } else {
            List<Candidate> all = candidates();
            chosen = new ArrayList<>();
            for (UUID id : merchantIds) {
                Candidate c = all.stream().filter(x -> x.merchantId().equals(id)).findFirst()
                        .orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED,
                                "Merchant " + id + " has no open settlement account"));
                if (c.inOpenBatch() || !c.hasPayoutDetails() || c.available() == 0) {
                    throw new ApiException(ErrorCode.CONFLICT, c.merchantCode() + ": " + c.reason());
                }
                chosen.add(c);
            }
        }
        if (chosen.isEmpty()) {
            throw new ApiException(ErrorCode.CONFLICT, "No merchant is due a payout");
        }
        jdbc.sql("select pg_advisory_xact_lock(hashtext('settlement-batch-numbers'))").query().listOfRows();
        LocalDate today = today();
        int seq = jdbc.sql("select count(*) from settlement_batches where number like :p")
                .param("p", "SB-" + NUMBER_DAY.format(today) + "-%").query(Integer.class).single() + 1;
        String number = "SB-" + NUMBER_DAY.format(today) + "-" + String.format("%02d", seq);
        UUID batchId = Ids.newId();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.sql("""
                        insert into settlement_batches (id, number, status, created_by, created_at)
                        values (:id, :number, 'DRAFT', :by, :now)
                        """)
                .param("id", batchId).param("number", number).param("by", by).param("now", now)
                .update();
        for (Candidate c : chosen) {
            PayoutSettings.Settings s = settings.get(c.merchantId()).orElseThrow();
            jdbc.sql("""
                            insert into payout_lines (id, batch_id, merchant_id, amount, fee, currency, status, method,
                                                      bank_name, bank_branch, account_name, account_number, msisdn,
                                                      created_at, updated_at)
                            values (:id, :batch, :m, :amount, :fee, 'UGX', 'PENDING', :method, :bank, :branch, :name,
                                    :number, :msisdn, :now, :now)
                            """)
                    .param("id", Ids.newId()).param("batch", batchId).param("m", c.merchantId())
                    .param("fee", feeFor(s.method(), c.available()))
                    .param("amount", c.available()).param("method", s.method().name()).param("bank", s.bankName())
                    .param("branch", s.bankBranch()).param("name", s.accountName())
                    .param("number", s.accountNumber()).param("msisdn", s.msisdn()).param("now", now)
                    .update();
        }
        log.info("Proposed settlement batch {} with {} payout(s), by {}", number, chosen.size(), by);
        return detail(batchId);
    }

    @Transactional(readOnly = true)
    public Page<Batch> list(BatchStatus status, int offset, int limit) {
        String where = " where (cast(:s as varchar) is null or b.status = :s) ";
        String s = status == null ? null : status.name();
        return new Page<>(jdbc.sql(BATCH_SELECT + where + "order by b.created_at desc limit :limit offset :offset")
                .param("s", s).param("limit", limit).param("offset", offset)
                .query(SettlementBatches::batch).list(),
                jdbc.sql("select count(*) from settlement_batches b" + where).param("s", s)
                        .query(Long.class).single());
    }

    @Transactional(readOnly = true)
    public BatchDetail detail(UUID batchId) {
        Batch b = jdbc.sql(BATCH_SELECT + " where b.id = :id").param("id", batchId)
                .query(SettlementBatches::batch).optional()
                .orElseThrow(() -> ApiException.notFound("Settlement batch"));
        return new BatchDetail(b, jdbc.sql(LINE_SELECT + " where l.batch_id = :b order by m.code")
                .param("b", batchId).query(SettlementBatches::line).list());
    }

    /** A merchant's payouts, newest first. */
    @Transactional(readOnly = true)
    public Page<Line> forMerchant(UUID merchantId, int offset, int limit) {
        return new Page<>(jdbc.sql(LINE_SELECT + """
                         join settlement_batches sb on sb.id = l.batch_id
                         where l.merchant_id = :m and sb.status <> 'DRAFT' and l.status <> 'CANCELLED'
                         order by l.created_at desc limit :limit offset :offset
                        """)
                .param("m", merchantId).param("limit", limit).param("offset", offset)
                .query(SettlementBatches::line).list(),
                jdbc.sql("""
                                select count(*) from payout_lines l join settlement_batches sb on sb.id = l.batch_id
                                where l.merchant_id = :m and sb.status <> 'DRAFT' and l.status <> 'CANCELLED'
                                """)
                        .param("m", merchantId).query(Long.class).single());
    }

    /** DRAFT only: a line's amount, at most what the merchant has available. */
    @Transactional
    public BatchDetail setAmount(UUID batchId, UUID lineId, long amount) {
        requireStatus(lockBatch(batchId), BatchStatus.DRAFT, "change its lines");
        Line l = line(batchId, lineId);
        long max = availableExcept(l.merchantId(), lineId);
        if (amount <= l.fee() || amount > max) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "amount must be more than the payout fee of "
                    + l.fee() + " and at most " + max + " (what " + l.merchantCode() + " has available)");
        }
        jdbc.sql("update payout_lines set amount = :a, updated_at = :now where id = :id")
                .param("a", amount).param("now", Timestamp.from(clock.instant())).param("id", lineId).update();
        return detail(batchId);
    }

    /** DRAFT only: takes a merchant out of the batch. */
    @Transactional
    public BatchDetail removeLine(UUID batchId, UUID lineId) {
        requireStatus(lockBatch(batchId), BatchStatus.DRAFT, "change its lines");
        line(batchId, lineId);
        jdbc.sql("delete from payout_lines where id = :id").param("id", lineId).update();
        return detail(batchId);
    }

    /**
     * DRAFT -> APPROVED. With {@code require-second-approver}, not by whoever proposed it. Each line must still be
     * covered by what the merchant has in the books.
     */
    @Transactional
    public BatchDetail approve(UUID batchId, String by) {
        Batch b = lockBatch(batchId);
        requireStatus(b, BatchStatus.DRAFT, "approve it");
        if (props.settlement().requireSecondApprover() && by.equals(b.createdBy())) {
            throw new ApiException(ErrorCode.CONFLICT, "Another admin must approve a batch than the one who made it");
        }
        List<Line> lines = detail(batchId).lines();
        if (lines.isEmpty()) {
            throw new ApiException(ErrorCode.CONFLICT, "The batch has no payouts");
        }
        for (Line l : lines) {
            long max = availableExcept(l.merchantId(), l.id());
            if (l.amount() > max) {
                throw new ApiException(ErrorCode.CONFLICT, l.merchantCode() + " now has only " + max
                        + " available, less than its payout of " + l.amount() + ". Change or remove the line.");
            }
        }
        jdbc.sql("update settlement_batches set status = 'APPROVED', approved_by = :by, approved_at = :now "
                        + "where id = :id")
                .param("by", by).param("now", Timestamp.from(clock.instant())).param("id", batchId).update();
        if (disbursement.getIfAvailable() != null) {
            // The gateway sends these itself (PayoutSender); the reference is fixed now, before any send. Version 4:
            // MTN answers 400 to any other UUID version.
            for (Line l : lines) {
                if (l.method() == PayoutSettings.Method.MTN_WALLET) {
                    jdbc.sql("""
                                    update payout_lines set send_status = 'QUEUED', disbursement_ref = :ref,
                                                            next_send_at = :now
                                    where id = :id
                                    """)
                            .param("ref", UUID.randomUUID()).param("now", Timestamp.from(clock.instant()))
                            .param("id", l.id()).update();
                }
            }
        }
        log.info("Settlement batch {} approved by {}", b.number(), by);
        return detail(batchId);
    }

    /** APPROVED only: the money was sent. Books the withdrawal in Fineract. */
    @Transactional
    public BatchDetail markPaid(UUID batchId, UUID lineId, String reference, LocalDate paidOn, String by) {
        requireStatus(lockBatch(batchId), BatchStatus.APPROVED, "record payouts");
        Line l = pendingLine(batchId, lineId);
        requireNotSending(l);
        if (paidOn.isAfter(today())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "paidOn cannot be in the future");
        }
        paid(batchId, l, reference.trim(), paidOn, by);
        return detail(batchId);
    }

    /**
     * Books the payout: a withdrawal of what the merchant received, then, if there is one, the payout fee as a
     * booking of its own (Fineract does not roll back a withdrawal in a batch).
     */
    private void paid(UUID batchId, Line l, String ref, LocalDate paidOn, String by) {
        long bookingId = bookings.queuePayout(l.id(), l.merchantId(), l.amount() - l.fee(), l.currency(),
                l.method().channel, ref, paidOn);
        Long feeBooking = l.fee() > 0 ? bookings.queueSingle("pf-" + AccountingBookings.shortId(l.id()),
                AccountingEntries.Kind.PAYOUT_FEE, l.merchantId(), SavingsProduct.MERCHANT_SETTLEMENT, 0, l.fee(),
                l.currency(), null, ref, paidOn, bookingId) : null;
        jdbc.sql("""
                        update payout_lines set status = 'PAID', reference = :ref, paid_on = :paidOn, recorded_by = :by,
                            booking_id = :booking, fee_booking_id = :feeBooking, updated_at = :now,
                            send_status = case when send_status is null then null else 'DONE' end
                        where id = :id
                        """)
                .param("ref", ref).param("paidOn", Date.valueOf(paidOn)).param("by", by).param("booking", bookingId)
                .param("feeBooking", feeBooking).param("now", Timestamp.from(clock.instant())).param("id", l.id())
                .update();
        log.info("Payout of {} {} (fee {}) to {} recorded as paid ({}), by {}", l.amount(), l.currency(), l.fee(),
                l.merchantCode(), ref, by);
        completeIfDone(batchId);
    }

    /** For the sender: MTN paid the line. */
    @Transactional
    public void sentAndPaid(UUID batchId, UUID lineId, String providerReference) {
        lockBatch(batchId);
        Line l = pendingLine(batchId, lineId);
        paid(batchId, l, providerReference == null ? "MTN " + lineId : providerReference, today(), SENDER);
    }

    /** For the sender: MTN did not pay the line; the amount is available again. */
    @Transactional
    public void sentAndFailed(UUID batchId, UUID lineId, String reason) {
        lockBatch(batchId);
        pendingLine(batchId, lineId);
        failed(batchId, lineId, reason, SENDER);
        jdbc.sql("update payout_lines set send_status = 'DONE' where id = :id").param("id", lineId).update();
    }

    /** The payout fee for a line of {@code amount} paid by {@code method}; a payout must be more than its fee. */
    private long feeFor(PayoutSettings.Method method, long amount) {
        long fee = props.settlement().payoutFee(method.name());
        if (fee >= amount) {
            throw new ApiException(ErrorCode.CONFLICT, "A payout of " + amount + " is not more than its fee of " + fee);
        }
        return fee;
    }

    /** Who records the lines the gateway sends itself. */
    public static final String SENDER = "mtn-disbursement";

    private static void requireNotSending(Line l) {
        if (l.sendStatus() != null && l.sendStatus() != SendStatus.DONE) {
            throw new ApiException(ErrorCode.CONFLICT, "The gateway is sending this payout to MTN ("
                    + l.sendStatus() + "); its result is recorded automatically");
        }
    }

    /** APPROVED only: the money could not be sent (e.g. the bank rejected it). The amount is available again. */
    @Transactional
    public BatchDetail markFailed(UUID batchId, UUID lineId, String reason, String by) {
        requireStatus(lockBatch(batchId), BatchStatus.APPROVED, "record payouts");
        requireNotSending(pendingLine(batchId, lineId));
        failed(batchId, lineId, reason, by);
        return detail(batchId);
    }

    private void failed(UUID batchId, UUID lineId, String reason, String by) {
        jdbc.sql("""
                        update payout_lines set status = 'FAILED', failure_reason = :reason, recorded_by = :by,
                            updated_at = :now
                        where id = :id
                        """)
                .param("reason", reason.trim()).param("by", by).param("now", Timestamp.from(clock.instant()))
                .param("id", lineId).update();
        completeIfDone(batchId);
    }

    /** DRAFT, or APPROVED with nothing paid yet. */
    @Transactional
    public BatchDetail cancel(UUID batchId, String by) {
        Batch b = lockBatch(batchId);
        if (b.status() != BatchStatus.DRAFT && b.status() != BatchStatus.APPROVED) {
            throw new ApiException(ErrorCode.CONFLICT, "The batch is " + b.status() + "; it can't be cancelled");
        }
        if (b.paid() > 0) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Some payouts are recorded as paid; mark the others FAILED instead of cancelling");
        }
        if (detail(batchId).lines().stream().anyMatch(l -> l.status() == LineStatus.PENDING
                && (l.sendStatus() == SendStatus.SENT || l.sendStatus() == SendStatus.UNKNOWN))) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Some payouts have been sent to MTN; wait for their result instead of cancelling");
        }
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.sql("update payout_lines set status = 'CANCELLED', updated_at = :now where batch_id = :b "
                        + "and status = 'PENDING'")
                .param("now", now).param("b", batchId).update();
        jdbc.sql("update settlement_batches set status = 'CANCELLED', cancelled_by = :by, cancelled_at = :now "
                        + "where id = :id")
                .param("by", by).param("now", now).param("id", batchId).update();
        return detail(batchId);
    }

    /** The batch as a CSV for the bank or a bulk wallet upload. */
    @Transactional(readOnly = true)
    public String csv(UUID batchId) {
        BatchDetail d = detail(batchId);
        StringBuilder sb = new StringBuilder(
                "merchant_code,method,bank_name,bank_branch,account_name,account_number,msisdn,amount,currency,"
                        + "narrative,status\n");
        for (Line l : d.lines()) {
            if (l.status() == LineStatus.CANCELLED) {
                continue;
            }
            sb.append(String.join(",", csv(l.merchantCode()), l.method().name(), csv(l.bankName()),
                    csv(l.bankBranch()), csv(l.accountName()), csv(l.accountNumber()), csv(l.msisdn()),
                    String.valueOf(l.netAmount()), l.currency(), csv(d.batch().number() + " " + l.merchantCode()),
                    l.status().name())).append('\n');
        }
        return sb.toString();
    }

    private void completeIfDone(UUID batchId) {
        jdbc.sql("""
                        update settlement_batches set status = 'COMPLETED', completed_at = :now
                        where id = :id and status = 'APPROVED'
                          and not exists (select 1 from payout_lines where batch_id = :id and status = 'PENDING')
                        """)
                .param("now", Timestamp.from(clock.instant())).param("id", batchId).update();
    }

    private Batch lockBatch(UUID batchId) {
        jdbc.sql("select id from settlement_batches where id = :id for update").param("id", batchId)
                .query(UUID.class).optional().orElseThrow(() -> ApiException.notFound("Settlement batch"));
        return detail(batchId).batch();
    }

    private Line line(UUID batchId, UUID lineId) {
        return detail(batchId).lines().stream().filter(l -> l.id().equals(lineId)).findFirst()
                .orElseThrow(() -> ApiException.notFound("Payout line"));
    }

    private Line pendingLine(UUID batchId, UUID lineId) {
        Line l = line(batchId, lineId);
        if (l.status() != LineStatus.PENDING) {
            throw new ApiException(ErrorCode.CONFLICT, "The payout is already " + l.status());
        }
        return l;
    }

    private static void requireStatus(Batch b, BatchStatus status, String what) {
        if (b.status() != status) {
            throw new ApiException(ErrorCode.CONFLICT, "The batch is " + b.status() + "; only a " + status
                    + " batch can " + what);
        }
    }

    private static String csv(String s) {
        if (s == null) {
            return "";
        }
        return s.contains(",") || s.contains("\"") || s.contains("\n") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    private static Batch batch(ResultSet rs, int n) throws SQLException {
        return new Batch(rs.getObject("id", UUID.class), rs.getString("number"),
                BatchStatus.valueOf(rs.getString("status")), rs.getInt("n"), rs.getLong("total"), rs.getLong("paid"),
                rs.getString("created_by"), instant(rs, "created_at"), rs.getString("approved_by"),
                instant(rs, "approved_at"), instant(rs, "completed_at"), rs.getString("cancelled_by"),
                instant(rs, "cancelled_at"));
    }

    private static Line line(ResultSet rs, int n) throws SQLException {
        Date paidOn = rs.getDate("paid_on");
        String bookingStatus = rs.getString("booking_status");
        return new Line(rs.getObject("id", UUID.class), rs.getObject("batch_id", UUID.class),
                rs.getObject("merchant_id", UUID.class), rs.getString("merchant_code"), rs.getString("merchant_name"),
                rs.getLong("amount"), rs.getString("currency"), LineStatus.valueOf(rs.getString("status")),
                PayoutSettings.Method.valueOf(rs.getString("method")), rs.getString("bank_name"),
                rs.getString("bank_branch"), rs.getString("account_name"), rs.getString("account_number"),
                rs.getString("msisdn"), rs.getString("reference"), paidOn == null ? null : paidOn.toLocalDate(),
                rs.getString("recorded_by"), rs.getString("failure_reason"), rs.getString("booking_key"),
                bookingStatus == null ? null : AccountingBookings.Status.valueOf(bookingStatus),
                instant(rs, "created_at"), instant(rs, "updated_at"), rs.getLong("fee"),
                rs.getLong("amount") - rs.getLong("fee"),
                rs.getString("send_status") == null ? null : SendStatus.valueOf(rs.getString("send_status")),
                rs.getString("provider_status"), rs.getString("last_send_error"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }
}
