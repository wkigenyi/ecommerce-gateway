package com.mobilemoney.gateway.accounting;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal.Line;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal.Side;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Flutterwave's settlements to our bank (docs/accounting-design.md 10.9), each with the payments it paid. Recorded
 * from Flutterwave's settlement report: by an admin for now, by the Flutterwave adapter once it exists (same call).
 *
 * <p>The payments' gross less Flutterwave's fees, the chargeback fees it charged us, and what it held back for
 * refunds and chargebacks is what reached the bank: {@code gross - processorFees - chargebackFees - refunds -
 * chargebacks = net}. The refunds and chargebacks were booked on the merchants' card accounts already (Cr 1120),
 * so the journal entry is: Dr 1200 net, Dr 5120 fees, Cr 1120 net + fees. Each line is matched to the card payment
 * whose reference ({@code payments.provider_ref}, Flutterwave's {@code tx_ref}) it carries; what does not match is
 * reported by {@link CardReconciliation}, and does not stop the settlement being recorded: the money did arrive.
 */
@Service
public class CardSettlements {

    private static final Logger log = LoggerFactory.getLogger(CardSettlements.class);

    public record NewLine(String reference, String processorTransactionId, long amount, long fee) {}

    public record NewSettlement(String processorSettlementId, LocalDate settledOn, String currency,
                                List<NewLine> lines, long chargebackFees, long refunds, long chargebacks, long net,
                                String bankReference, Long unsettledBalance) {}

    public record SettlementLine(String reference, String processorTransactionId, long amount, long fee,
                                 UUID paymentId, UUID merchantId) {}

    public record Settlement(UUID id, ProviderCode processor, String processorSettlementId, LocalDate settledOn,
                             String currency, long gross, long processorFees, long chargebackFees, long refunds,
                             long chargebacks, long net, String bankReference, Long unsettledBalance,
                             int lineCount, int unmatchedLines, String journalReference, String journalStatus,
                             String recordedBy, Instant recordedAt, List<SettlementLine> lines) {}

    private final JdbcClient jdbc;
    private final JournalPostings journals;
    private final Clock clock;

    public CardSettlements(JdbcClient jdbc, JournalPostings journals, Clock clock) {
        this.jdbc = jdbc;
        this.journals = journals;
        this.clock = clock;
    }

    @Transactional
    public Settlement record(ProviderCode processor, NewSettlement s, String by) {
        if (s.lines() == null || s.lines().isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "A settlement lists the payments it paid (lines)");
        }
        if (s.settledOn() == null || s.processorSettlementId() == null || s.processorSettlementId().isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "processorSettlementId and settledOn are required");
        }
        Set<String> seen = new HashSet<>();
        long gross = 0;
        long fees = 0;
        for (NewLine l : s.lines()) {
            if (l.reference() == null || l.reference().isBlank() || l.amount() <= 0 || l.fee() < 0) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED,
                        "Each line needs a reference, an amount over 0 and a fee of 0 or more");
            }
            if (!seen.add(l.reference().trim())) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "Reference " + l.reference() + " is listed twice");
            }
            gross += l.amount();
            fees += l.fee();
        }
        if (s.chargebackFees() < 0 || s.refunds() < 0 || s.chargebacks() < 0 || s.net() < 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Amounts must be 0 or more");
        }
        long expectedNet = gross - fees - s.chargebackFees() - s.refunds() - s.chargebacks();
        if (expectedNet != s.net()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The lines come to " + gross + " less fees " + fees
                    + ", chargeback fees " + s.chargebackFees() + ", refunds " + s.refunds() + " and chargebacks "
                    + s.chargebacks() + " = " + expectedNet + ", not the net " + s.net());
        }
        String currency = s.currency() == null ? "UGX" : s.currency();
        UUID id = Ids.newId();
        String reference = "fs-" + AccountingBookings.shortId(id);
        Long journal = null;
        long fromProcessor = s.net() + fees + s.chargebackFees();
        if (fromProcessor > 0) {
            journal = journals.queue(reference, JournalPostings.Kind.CARD_SETTLEMENT, s.settledOn(), currency,
                    processor + " settlement " + s.processorSettlementId().trim() + " (" + s.lines().size()
                            + " payments)",
                    List.of(new Line(GlAccount.SETTLEMENT_BANK, Side.DEBIT, s.net()),
                            new Line(GlAccount.CARD_PROCESSOR_CHARGES, Side.DEBIT, fees + s.chargebackFees()),
                            new Line(GlAccount.CARD_PROCESSOR_RECEIVABLE, Side.CREDIT, fromProcessor)));
        }
        try {
            jdbc.sql("""
                            insert into card_settlements (id, processor, processor_settlement_id, settled_on, currency,
                                                          gross, processor_fees, chargeback_fees, refunds, chargebacks,
                                                          net, bank_reference, unsettled_balance, journal_posting_id,
                                                          recorded_by, recorded_at)
                            values (:id, :processor, :psid, :on, :currency, :gross, :fees, :cbFees, :refunds, :cbs,
                                    :net, :bank, :unsettled, :journal, :by, :now)
                            """)
                    .param("id", id).param("processor", processor.name()).param("psid", s.processorSettlementId().trim())
                    .param("on", Date.valueOf(s.settledOn())).param("currency", currency).param("gross", gross)
                    .param("fees", fees).param("cbFees", s.chargebackFees()).param("refunds", s.refunds())
                    .param("cbs", s.chargebacks()).param("net", s.net()).param("bank", blankToNull(s.bankReference()))
                    .param("unsettled", s.unsettledBalance()).param("journal", journal).param("by", by)
                    .param("now", Timestamp.from(clock.instant()))
                    .update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.CONFLICT, processor + " settlement " + s.processorSettlementId()
                    + " is already recorded");
        }
        for (NewLine l : s.lines()) {
            jdbc.sql("""
                            insert into card_settlement_lines (settlement_id, reference, processor_transaction_id, amount,
                                                               fee, payment_id)
                            values (:s, :ref, :ptx, :amount, :fee,
                                    (select p.id from payments p
                                     where p.provider_ref = :ref and p.method = 'CARD' and p.provider = :processor
                                     limit 1))
                            """)
                    .param("s", id).param("ref", l.reference().trim())
                    .param("ptx", blankToNull(l.processorTransactionId())).param("amount", l.amount())
                    .param("fee", l.fee()).param("processor", processor.name())
                    .update();
        }
        Settlement saved = byId(id);
        log.info("{} settlement {} recorded by {}: {} payments, net {} ({} not matched)", processor,
                s.processorSettlementId(), by, saved.lineCount(), saved.net(), saved.unmatchedLines());
        return saved;
    }

    @Transactional(readOnly = true)
    public List<Settlement> list(int limit) {
        return jdbc.sql(SELECT + " order by s.settled_on desc, s.recorded_at desc limit :l")
                .param("l", limit).query((rs, n) -> row(rs, List.of())).list();
    }

    @Transactional(readOnly = true)
    public Settlement byId(UUID id) {
        List<SettlementLine> lines = jdbc.sql("""
                        select l.*, p.merchant_id from card_settlement_lines l left join payments p on p.id = l.payment_id
                        where l.settlement_id = :id order by l.id
                        """)
                .param("id", id)
                .query((rs, n) -> new SettlementLine(rs.getString("reference"), rs.getString("processor_transaction_id"),
                        rs.getLong("amount"), rs.getLong("fee"), rs.getObject("payment_id", UUID.class),
                        rs.getObject("merchant_id", UUID.class)))
                .list();
        return jdbc.sql(SELECT + " where s.id = :id").param("id", id).query((rs, n) -> row(rs, lines)).optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such settlement"));
    }

    private static final String SELECT = """
            select s.*, j.reference as journal_reference, j.status as journal_status,
                   (select count(*) from card_settlement_lines l where l.settlement_id = s.id) as line_count,
                   (select count(*) from card_settlement_lines l where l.settlement_id = s.id and l.payment_id is null)
                       as unmatched
            from card_settlements s left join journal_postings j on j.id = s.journal_posting_id
            """;

    private static Settlement row(ResultSet rs, List<SettlementLine> lines) throws SQLException {
        return new Settlement(rs.getObject("id", UUID.class), ProviderCode.valueOf(rs.getString("processor")),
                rs.getString("processor_settlement_id"), rs.getDate("settled_on").toLocalDate(),
                rs.getString("currency"), rs.getLong("gross"), rs.getLong("processor_fees"),
                rs.getLong("chargeback_fees"), rs.getLong("refunds"), rs.getLong("chargebacks"), rs.getLong("net"),
                rs.getString("bank_reference"), (Long) rs.getObject("unsettled_balance"), rs.getInt("line_count"),
                rs.getInt("unmatched"), rs.getString("journal_reference"), rs.getString("journal_status"),
                rs.getString("recorded_by"), rs.getTimestamp("recorded_at").toInstant(), lines);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
