package com.mobilemoney.gateway.ui.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.AccountingEntries;
import com.mobilemoney.gateway.accounting.BookingLines;
import com.mobilemoney.gateway.accounting.CardDisputes;
import com.mobilemoney.gateway.accounting.CardReleases;
import com.mobilemoney.gateway.accounting.MerchantAccounts;
import com.mobilemoney.gateway.accounting.MerchantBalances;
import com.mobilemoney.gateway.accounting.MerchantBalances.AccountBalance;
import com.mobilemoney.gateway.accounting.MerchantStatements;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.accounting.fineract.FineractAccounts;
import com.mobilemoney.gateway.accounting.fineract.FineractException;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.user.AppUserDetails;

/**
 * Balances and statements for the web UI. Admins see any merchant (and its Fineract transactions); merchant users
 * their own, without Fineract internals.
 */
@RestController
@RequestMapping("/api/ui")
class UiBalancesController {

    private static final int MAX_PAGE_SIZE = 200;

    record BalancesView(List<AccountBalance> accounts) {}

    /** For merchant users: without which admin opened or resolved each. */
    record DisputesView(List<CardDisputes.Dispute> items) {}

    record StatementView(List<MerchantStatements.Line> items, int page, int size, long total,
                         MerchantStatements.Totals totals) {}

    record FineractTransactionsView(SavingsProduct product, String fineractAccountNo,
                                    List<FineractLine> items, int page, int size, long total) {}

    /**
     * A line as Fineract has it, and where it comes from. {@code bookingKey}, {@code bookingKind} and {@code part}
     * only when {@code origin} is GATEWAY.
     */
    record FineractLine(long id, LocalDate date, String type, long amount, long runningBalance, String externalId,
                        String paymentType, String receiptNumber, boolean reversed, BookingLines.Origin origin,
                        String bookingKey, AccountingEntries.Kind bookingKind, BookingLines.Part part) {
        static FineractLine of(FineractAccounts.Transaction t, BookingLines.Source s) {
            return new FineractLine(t.id(), t.date(), t.type(), t.amount(), t.runningBalance(), t.externalId(),
                    t.paymentType(), t.receiptNumber(), t.reversed(), s.origin(), s.bookingKey(), s.kind(), s.part());
        }
    }

    private final MerchantBalances balances;
    private final MerchantStatements statements;
    private final MerchantAccounts accounts;
    private final MerchantService merchants;
    private final ObjectProvider<FineractAccounts> fineract;
    private final BookingLines bookingLines;
    private final CardReleases cardReleases;
    private final CardDisputes cardDisputes;

    UiBalancesController(MerchantBalances balances, MerchantStatements statements, MerchantAccounts accounts,
                         MerchantService merchants, ObjectProvider<FineractAccounts> fineract,
                         CardReleases cardReleases, CardDisputes cardDisputes, BookingLines bookingLines) {
        this.bookingLines = bookingLines;
        this.cardReleases = cardReleases;
        this.cardDisputes = cardDisputes;
        this.balances = balances;
        this.statements = statements;
        this.accounts = accounts;
        this.merchants = merchants;
        this.fineract = fineract;
    }

    @GetMapping("/admin/merchants/{id}/balances")
    BalancesView adminBalances(@PathVariable UUID id) {
        merchants.get(id); // 404 for unknown merchants
        return new BalancesView(balances.forMerchant(id));
    }

    /**
     * The merchant's own card money: what is held, the holdback and reserve, and the latest releases. The terms are
     * shown, as they say when money becomes available.
     */
    @GetMapping("/portal/card-money")
    CardReleases.Summary portalCardMoney(@AuthenticationPrincipal AppUserDetails user) {
        return cardReleases.summary(user.merchantId(), cardReleases.today());
    }

    /** The merchant's own disputes (chargebacks), newest first. */
    @GetMapping("/portal/disputes")
    DisputesView portalDisputes(@AuthenticationPrincipal AppUserDetails user) {
        return new DisputesView(cardDisputes.disputes(null, user.merchantId(), 200).stream()
                .map(d -> new CardDisputes.Dispute(d.id(), d.paymentId(), d.merchantId(), d.merchantReference(),
                        d.amount(), d.chargebackFee(), d.currency(), d.reason(), d.processorReference(),
                        d.respondBy(), d.status(), d.note(), d.booked(), null, d.openedAt(), null, d.resolvedAt(),
                        d.environment()))
                .toList());
    }

    @GetMapping("/portal/balances")
    BalancesView portalBalances(@AuthenticationPrincipal AppUserDetails user) {
        return new BalancesView(balances.forMerchant(user.merchantId()).stream().map(AccountBalance::withoutInternals)
                .toList());
    }

    /** {@code from} / {@code to}: value dates (Africa/Kampala), inclusive. */
    @GetMapping("/admin/merchants/{id}/statement")
    StatementView adminStatement(@PathVariable UUID id, @RequestParam(required = false) SavingsProduct product,
                                 @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                 LocalDate from,
                                 @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                 LocalDate to,
                                 @RequestParam(defaultValue = "0") int page,
                                 @RequestParam(defaultValue = "50") int size) {
        merchants.get(id);
        return statement(id, product, from, to, page, size, true);
    }

    @GetMapping("/portal/statement")
    StatementView portalStatement(@AuthenticationPrincipal AppUserDetails user,
                                  @RequestParam(required = false) SavingsProduct product,
                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                  LocalDate from,
                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                  LocalDate to,
                                  @RequestParam(defaultValue = "0") int page,
                                  @RequestParam(defaultValue = "50") int size) {
        return statement(user.merchantId(), product, from, to, page, size, false);
    }

    /** The account's transactions as Fineract has them, newest first, each with the booking that made it. */
    @GetMapping("/admin/merchants/{id}/fineract-transactions")
    FineractTransactionsView fineractTransactions(@PathVariable UUID id,
                                                  @RequestParam(defaultValue = "MERCHANT_SETTLEMENT")
                                                  SavingsProduct product,
                                                  @RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "50") int size) {
        merchants.get(id);
        FineractAccounts reader = fineract.getIfAvailable();
        if (reader == null) {
            throw new ApiException(ErrorCode.CONFLICT, "Fineract is not enabled on this gateway");
        }
        MerchantAccounts.Row account = accounts.forMerchant(id).stream()
                .filter(a -> a.product() == product)
                .findFirst()
                .filter(a -> a.status() == MerchantAccounts.Status.OPEN)
                .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT,
                        "The merchant has no open " + product + " account in Fineract"));
        int p = Math.max(page, 0);
        int s = Math.clamp(size, 1, MAX_PAGE_SIZE);
        try {
            FineractAccounts.TransactionPage found = reader.transactions(account.fineractAccountId(), p * s, s);
            Map<Long, BookingLines.Source> sources = bookingLines.sources(id, product, found.items());
            return new FineractTransactionsView(product, account.fineractAccountNo(), found.items().stream()
                    .map(t -> FineractLine.of(t, sources.get(t.id()))).toList(), p, s, found.total());
        } catch (FineractException e) {
            throw new ApiException(ErrorCode.ACCOUNTING_UNAVAILABLE, "Fineract did not answer: " + e.getMessage());
        }
    }

    private StatementView statement(UUID merchantId, SavingsProduct product, LocalDate from, LocalDate to,
                                    int page, int size, boolean admin) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "to must not be before from");
        }
        int p = Math.max(page, 0);
        int s = Math.clamp(size, 1, MAX_PAGE_SIZE);
        MerchantStatements.Statement st = statements.statement(merchantId, product, from, to, p * s, s);
        List<MerchantStatements.Line> items = admin ? st.items() : st.items().stream()
                .map(l -> new MerchantStatements.Line(l.paymentId(), l.merchantReference(), l.provider(), l.product(),
                        l.kind(), l.valueDate(), l.amount(), l.fee(), l.vat(), l.net(), l.status(), null))
                .toList();
        return new StatementView(items, p, s, st.total(), st.totals());
    }
}
