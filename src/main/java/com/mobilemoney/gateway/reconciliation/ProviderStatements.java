package com.mobilemoney.gateway.reconciliation;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.accounting.AccountingBookings;
import com.mobilemoney.gateway.accounting.JournalPostings;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.FineractJournal.Side;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * MTN and Airtel statements of the platform's collection wallets (docs/accounting-design.md section 7), the third
 * leg of reconciliation: proof that the money the gateway believes it collected reached our wallets.
 *
 * <p>A statement adds up: {@code opening + credits - debits - transfers out - fees = closing}, where a line's
 * {@code amount} is the transaction's gross and its {@code fee} what the provider took from the wallet for it (a fee
 * on a line of its own is kind {@code FEE}). Each line is kept once per provider transaction id, so overlapping
 * statements are fine: lines already imported are skipped.
 *
 * <p>Each new CREDIT is matched to the payment it is: a successful LIVE aggregator mobile money payment of that
 * provider, by the provider's transaction id ({@code payments.provider_transaction_id}) or by the id we sent it (MTN
 * {@code externalId} = the payment id, Airtel {@code id} = our reference without dashes). What the books do not
 * have yet is booked as one journal entry per statement, net per account:
 * <ul>
 *   <li>the provider's fees: Dr 5100 / 5110, Cr wallet;</li>
 *   <li>transfers out to the settlement bank account: Dr 1200, Cr wallet;</li>
 *   <li>money in or out the gateway cannot explain (credits matching nothing, debits, and the difference when a
 *       credit is for another amount than its payment): to suspense 1900 until someone explains it.</li>
 * </ul>
 */
@Service
public class ProviderStatements {

    private static final Logger log = LoggerFactory.getLogger(ProviderStatements.class);

    public enum Kind { CREDIT, DEBIT, TRANSFER_OUT, FEE }

    public enum LineStatus { MATCHED, AMOUNT_DIFFERS, UNMATCHED, BOOKED }

    public record NewLine(String transactionId, String externalId, Kind kind, long amount, long fee,
                          Instant occurredAt, String description) {}

    public record NewStatement(ProviderCode provider, LocalDate periodFrom, LocalDate periodTo, String currency,
                               long openingBalance, long closingBalance, List<NewLine> lines, String source,
                               String fileName) {}

    public record Line(String transactionId, String externalId, Kind kind, long amount, long fee,
                       Instant occurredAt, String description, UUID paymentId, Long paymentAmount,
                       LineStatus status) {}

    /**
     * {@code skipped}: lines already imported with an earlier statement. {@code fees}, {@code transfersOut},
     * {@code unexplainedIn}, {@code unexplainedOut}: what this statement booked.
     */
    public record Statement(UUID id, ProviderCode provider, LocalDate periodFrom, LocalDate periodTo, String currency,
                            long openingBalance, long closingBalance, String source, String fileName,
                            int lineCount, int matched, int unmatched, int amountDiffers, long fees,
                            long transfersOut, long unexplainedIn, long unexplainedOut, String journalReference,
                            String journalStatus, String importedBy, Instant importedAt, List<Line> lines) {}

    /** Import result: the statement, and how many of the given lines were already known. */
    public record Imported(Statement statement, int skipped) {}

    private record Match(UUID paymentId, long paymentAmount, boolean alreadyMatched) {}

    private final JdbcClient jdbc;
    private final JournalPostings journals;
    private final Clock clock;
    private final BookedPayments booked;

    public ProviderStatements(JdbcClient jdbc, JournalPostings journals, Clock clock, BookedPayments booked) {
        this.booked = booked;
        this.jdbc = jdbc;
        this.journals = journals;
        this.clock = clock;
    }

    @Transactional
    public Imported importStatement(NewStatement s, String by) {
        if (s.provider() != ProviderCode.MTN && s.provider() != ProviderCode.AIRTEL) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Statements are for MTN or AIRTEL collection wallets");
        }
        if (s.periodFrom() == null || s.periodTo() == null || s.periodTo().isBefore(s.periodFrom())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "periodFrom and periodTo are required, in order");
        }
        long in = 0;
        long out = 0;
        for (NewLine l : s.lines()) {
            if (l.transactionId() == null || l.transactionId().isBlank() || l.kind() == null || l.amount() < 0
                    || l.fee() < 0 || l.occurredAt() == null) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED,
                        "Each line needs a transaction id, a kind, an amount and fee of 0 or more, and a time");
            }
            if (l.kind() == Kind.CREDIT) {
                in += l.amount();
            } else {
                out += l.amount();
            }
            out += l.fee();
        }
        if (s.openingBalance() + in - out != s.closingBalance()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The statement does not add up: opening "
                    + s.openingBalance() + " + in " + in + " - out " + out + " = " + (s.openingBalance() + in - out)
                    + ", not the closing " + s.closingBalance());
        }

        UUID id = Ids.newId();
        String currency = s.currency() == null ? "UGX" : s.currency();
        jdbc.sql("""
                        insert into provider_statements (id, provider, period_from, period_to, currency, opening_balance,
                                                         closing_balance, source, file_name, imported_by, imported_at)
                        values (:id, :p, :from, :to, :currency, :opening, :closing, :source, :file, :by, :now)
                        """)
                .param("id", id).param("p", s.provider().name()).param("from", Date.valueOf(s.periodFrom()))
                .param("to", Date.valueOf(s.periodTo())).param("currency", currency)
                .param("opening", s.openingBalance()).param("closing", s.closingBalance())
                .param("source", s.source() == null ? "JSON" : s.source()).param("file", s.fileName())
                .param("by", by).param("now", Timestamp.from(clock.instant()))
                .update();

        int skipped = 0;
        long fees = 0;
        long transfers = 0;
        long unexplainedIn = 0;
        long unexplainedOut = 0;
        for (NewLine l : s.lines()) {
            Match m = l.kind() == Kind.CREDIT ? match(s.provider(), l) : null;
            LineStatus status = switch (l.kind()) {
                case CREDIT -> m == null || m.alreadyMatched() ? LineStatus.UNMATCHED
                        : m.paymentAmount() == l.amount() ? LineStatus.MATCHED : LineStatus.AMOUNT_DIFFERS;
                case DEBIT -> LineStatus.UNMATCHED;
                case TRANSFER_OUT, FEE -> LineStatus.BOOKED;
            };
            int inserted = jdbc.sql("""
                            insert into provider_statement_lines (statement_id, provider, transaction_id, external_id,
                                                                  kind, amount, fee, occurred_at, description, payment_id,
                                                                  status)
                            values (:s, :p, :tx, :ext, :kind, :amount, :fee, :at, :desc, :payment, :status)
                            on conflict (provider, transaction_id) do nothing
                            """)
                    .param("s", id).param("p", s.provider().name()).param("tx", l.transactionId().trim())
                    .param("ext", blankToNull(l.externalId())).param("kind", l.kind().name())
                    .param("amount", l.amount()).param("fee", l.fee()).param("at", Timestamp.from(l.occurredAt()))
                    .param("desc", truncate(l.description(), 300))
                    .param("payment", m == null || m.alreadyMatched() ? null : m.paymentId())
                    .param("status", status.name())
                    .update();
            if (inserted == 0) {
                skipped++;
                continue;
            }
            fees += l.fee() + (l.kind() == Kind.FEE ? l.amount() : 0);
            switch (status) {
                case UNMATCHED -> {
                    if (l.kind() == Kind.CREDIT) {
                        unexplainedIn += l.amount();
                    } else {
                        unexplainedOut += l.amount();
                    }
                }
                case AMOUNT_DIFFERS -> {
                    long diff = l.amount() - m.paymentAmount();
                    if (diff > 0) {
                        unexplainedIn += diff;
                    } else {
                        unexplainedOut -= diff;
                    }
                }
                case BOOKED -> {
                    if (l.kind() == Kind.TRANSFER_OUT) {
                        transfers += l.amount();
                    }
                }
                case MATCHED -> { }
            }
        }

        List<JeLine> je = journalLines(s.provider(), fees, transfers, unexplainedIn, unexplainedOut);
        if (!je.isEmpty()) {
            long posting = journals.queue("ps-" + AccountingBookings.shortId(id), JournalPostings.Kind.PROVIDER_STATEMENT,
                    s.periodTo(), currency, s.provider() + " statement " + s.periodFrom() + " to " + s.periodTo()
                            + ": fees " + fees + ", transfers " + transfers + ", to suspense " + unexplainedIn
                            + " in / " + unexplainedOut + " out",
                    je.stream().map(x -> new com.mobilemoney.gateway.accounting.fineract.FineractJournal.Line(
                            x.account, x.side, x.amount)).toList());
            jdbc.sql("update provider_statements set journal_posting_id = :j where id = :id")
                    .param("j", posting).param("id", id).update();
        }
        Statement saved = byId(id);
        log.info("{} statement {} to {} imported by {}: {} new line(s) ({} matched, {} unmatched), {} skipped",
                s.provider(), s.periodFrom(), s.periodTo(), by, saved.lineCount(), saved.matched(), saved.unmatched(),
                skipped);
        return new Imported(saved, skipped);
    }

    private record JeLine(GlAccount account, Side side, long amount) {}

    /** Net per account, so no account is on both sides. Empty when there is nothing to book. */
    private static List<JeLine> journalLines(ProviderCode provider, long fees, long transfers, long in, long out) {
        GlAccount wallet = provider == ProviderCode.MTN ? GlAccount.MTN_COLLECTION_WALLET
                : GlAccount.AIRTEL_COLLECTION_WALLET;
        GlAccount charges = provider == ProviderCode.MTN ? GlAccount.MTN_PROVIDER_CHARGES
                : GlAccount.AIRTEL_PROVIDER_CHARGES;
        long suspense = in - out;
        long walletNet = suspense - fees - transfers;
        List<JeLine> lines = new ArrayList<>();
        add(lines, wallet, walletNet);
        add(lines, GlAccount.ACCOUNTING_SUSPENSE, -suspense);
        add(lines, charges, fees);
        add(lines, GlAccount.SETTLEMENT_BANK, transfers);
        return lines;
    }

    /** {@code debit} positive: a debit; negative: a credit of its size; 0: nothing. */
    private static void add(List<JeLine> lines, GlAccount account, long debit) {
        if (debit > 0) {
            lines.add(new JeLine(account, Side.DEBIT, debit));
        } else if (debit < 0) {
            lines.add(new JeLine(account, Side.CREDIT, -debit));
        }
    }

    private Match match(ProviderCode provider, NewLine l) {
        return jdbc.sql("""
                        select p.id, p.amount,
                               exists (select 1 from provider_statement_lines x where x.payment_id = p.id) as matched
                        from payments p
                        where p.provider = :provider and p.method = 'MOBILE_MONEY' and p.account_mode = 'AGGREGATOR'
                          and p.status = 'SUCCESSFUL' and
                        """ + " " + booked.sql("p") + " " + """
                          and (p.provider_transaction_id = :tx
                               or (cast(:ext as varchar) is not null
                                   and (p.id::text = :ext or p.provider_ref = :ext
                                        or replace(p.provider_ref, '-', '') = :ext)))
                        order by (p.provider_transaction_id = :tx) desc
                        limit 1
                        """)
                .param("provider", provider.name()).param("tx", l.transactionId().trim())
                .param("ext", blankToNull(l.externalId()))
                .query((rs, n) -> new Match(rs.getObject("id", UUID.class), rs.getLong("amount"),
                        rs.getBoolean("matched")))
                .optional().orElse(null);
    }

    @Transactional(readOnly = true)
    public List<Statement> list(int limit) {
        return jdbc.sql(SELECT + " order by s.period_to desc, s.imported_at desc limit :l")
                .param("l", limit).query((rs, n) -> row(rs, List.of())).list();
    }

    @Transactional(readOnly = true)
    public Statement byId(UUID id) {
        List<Line> lines = jdbc.sql("""
                        select l.*, p.amount as payment_amount from provider_statement_lines l
                        left join payments p on p.id = l.payment_id
                        where l.statement_id = :id order by l.occurred_at, l.id
                        """)
                .param("id", id)
                .query((rs, n) -> new Line(rs.getString("transaction_id"), rs.getString("external_id"),
                        Kind.valueOf(rs.getString("kind")), rs.getLong("amount"), rs.getLong("fee"),
                        rs.getTimestamp("occurred_at").toInstant(), rs.getString("description"),
                        rs.getObject("payment_id", UUID.class), (Long) rs.getObject("payment_amount"),
                        LineStatus.valueOf(rs.getString("status"))))
                .list();
        return jdbc.sql(SELECT + " where s.id = :id").param("id", id).query((rs, n) -> row(rs, lines)).optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such statement"));
    }

    private static final String SELECT = """
            select s.*, j.reference as journal_reference, j.status as journal_status,
                   (select count(*) from provider_statement_lines l where l.statement_id = s.id) as line_count,
                   (select count(*) from provider_statement_lines l where l.statement_id = s.id
                                                                    and l.status = 'MATCHED') as matched,
                   (select count(*) from provider_statement_lines l where l.statement_id = s.id
                                                                    and l.status = 'UNMATCHED') as unmatched,
                   (select count(*) from provider_statement_lines l where l.statement_id = s.id
                                                                    and l.status = 'AMOUNT_DIFFERS') as differs,
                   coalesce((select sum(l.fee + case when l.kind = 'FEE' then l.amount else 0 end)
                             from provider_statement_lines l where l.statement_id = s.id), 0) as fees,
                   coalesce((select sum(l.amount) from provider_statement_lines l
                             where l.statement_id = s.id and l.kind = 'TRANSFER_OUT'), 0) as transfers,
                   coalesce((select sum(case when l.status = 'UNMATCHED' and l.kind = 'CREDIT' then l.amount
                                             when l.status = 'AMOUNT_DIFFERS' and l.amount > p.amount
                                                 then l.amount - p.amount else 0 end)
                             from provider_statement_lines l left join payments p on p.id = l.payment_id
                             where l.statement_id = s.id), 0) as unexplained_in,
                   coalesce((select sum(case when l.status = 'UNMATCHED' and l.kind = 'DEBIT' then l.amount
                                             when l.status = 'AMOUNT_DIFFERS' and l.amount < p.amount
                                                 then p.amount - l.amount else 0 end)
                             from provider_statement_lines l left join payments p on p.id = l.payment_id
                             where l.statement_id = s.id), 0) as unexplained_out
            from provider_statements s left join journal_postings j on j.id = s.journal_posting_id
            """;

    private static Statement row(ResultSet rs, List<Line> lines) throws SQLException {
        return new Statement(rs.getObject("id", UUID.class), ProviderCode.valueOf(rs.getString("provider")),
                rs.getDate("period_from").toLocalDate(), rs.getDate("period_to").toLocalDate(),
                rs.getString("currency"), rs.getLong("opening_balance"), rs.getLong("closing_balance"),
                rs.getString("source"), rs.getString("file_name"), rs.getInt("line_count"), rs.getInt("matched"),
                rs.getInt("unmatched"), rs.getInt("differs"), rs.getLong("fees"), rs.getLong("transfers"),
                rs.getLong("unexplained_in"), rs.getLong("unexplained_out"), rs.getString("journal_reference"),
                rs.getString("journal_status"), rs.getString("imported_by"), rs.getTimestamp("imported_at").toInstant(),
                lines);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max);
    }
}
