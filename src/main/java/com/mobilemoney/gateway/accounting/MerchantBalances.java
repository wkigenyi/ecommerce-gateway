package com.mobilemoney.gateway.accounting;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;

/**
 * A merchant's balances, live. Fineract is the books, but it is booked once a day (and may be down), so a balance
 * is the last balance read from the Fineract account ({@code booked}, as of {@code asOf}) plus the payments not in
 * that figure yet ({@code pending}): entries whose day is not booked, or was posted after the read.
 *
 * <ul>
 *   <li>MERCHANT_SETTLEMENT (aggregator): what we owe the merchant, each payment adding its amount less fee and
 *       VAT.</li>
 *   <li>MERCHANT_BILLING (direct): fees, each payment taking its fee and VAT and each invoice payment adding its
 *       amount; negative = owed to us.</li>
 * </ul>
 * Without Fineract (disabled, or the account not open yet) {@code booked} is 0 and everything is pending.
 */
@Service
public class MerchantBalances {

    /**
     * {@code credits} / {@code debits}: the gateway's totals for the account: money in (gross amounts collected;
     * invoice payments received) and money out (fees and VAT; payouts). {@code pendingPayments} counts payments,
     * invoice payments and payouts not in the books yet. {@code balance} = {@code booked} + {@code pending}; it also
     * reflects anything booked in Fineract by hand (adjustments), which the gateway totals do not.
     */
    public record AccountBalance(SavingsProduct product, String currency, long balance, long booked, long pending,
                                 int pendingPayments, long credits, long debits, Instant asOf,
                                 MerchantAccounts.Status accountStatus, String fineractAccountNo) {
        /** For merchant users: without the Fineract account number and opening status. */
        public AccountBalance withoutInternals() {
            return new AccountBalance(product, currency, balance, booked, pending, pendingPayments, credits, debits,
                    asOf, null, null);
        }
    }

    private final JdbcClient jdbc;

    public MerchantBalances(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Every account the merchant has (or has payments for), settlement first. */
    @Transactional(readOnly = true)
    public List<AccountBalance> forMerchant(UUID merchantId) {
        return jdbc.sql("""
                        with accts as (
                            select product, status, fineract_account_no, fineract_balance, balance_synced_at
                            from fineract_merchant_accounts where merchant_id = :m
                        ), e as (
                            select en.product, en.amount, en.fee, en.vat, en.currency,
                                   (b.id is null or b.status <> 'POSTED' or a.balance_synced_at is null
                                    or b.posted_at > a.balance_synced_at) as pending
                            from accounting_entries en
                            left join accounting_bookings b on b.id = en.booking_id
                            left join accts a on a.product = en.product
                            where en.merchant_id = :m
                            union all
                            -- money a merchant paid towards its fees (in), payouts (out, as a debit), and card
                            -- money moving between the card and settlement accounts (out of one, into the other)
                            -- (and refunds, chargebacks with their fees and reversals, write-offs on the card account)
                            select ip.product,
                                   case when ip.kind in ('PAYOUT', 'CARD_RELEASE', 'CARD_COVER', 'CARD_REFUND',
                                                         'CHARGEBACK', 'CHARGEBACK_FEE', 'PAYOUT_FEE') then 0
                                        else ip.amount end,
                                   case when ip.kind in ('PAYOUT', 'CARD_RELEASE', 'CARD_COVER', 'CARD_REFUND',
                                                         'CHARGEBACK') then ip.amount
                                        else 0 end + ip.fee + ip.vat, 0, ip.currency,
                                   (ip.status <> 'POSTED' or a.balance_synced_at is null
                                    or ip.posted_at > a.balance_synced_at) as pending
                            from accounting_bookings ip
                            left join accts a on a.product = ip.product
                            where ip.merchant_id = :m
                              and ip.kind in ('INVOICE_PAYMENT', 'PAYOUT', 'CARD_RELEASE', 'CARD_RELEASE_IN',
                                              'CARD_COVER', 'CARD_COVER_IN', 'CARD_REFUND',
                                              'CARD_REFUND_REVERSAL', 'CHARGEBACK',
                                              'CHARGEBACK_FEE', 'CHARGEBACK_REVERSAL', 'CARD_WRITE_OFF',
                                              'PAYOUT_FEE')
                        )
                        select p.product, a.status, a.fineract_account_no, a.fineract_balance, a.balance_synced_at,
                               coalesce(sum(e.amount - e.fee - e.vat) filter (where e.pending), 0) as pending,
                               count(e.product) filter (where e.pending) as pending_payments,
                               coalesce(sum(e.amount), 0) as credits,
                               coalesce(sum(e.fee + e.vat), 0) as debits,
                               max(e.currency) as currency
                        from (select product from accts union select product from e) p
                        left join accts a on a.product = p.product
                        left join e on e.product = p.product
                        group by p.product, a.status, a.fineract_account_no, a.fineract_balance, a.balance_synced_at
                        """)
                .param("m", merchantId)
                .query((rs, n) -> {
                    long booked = rs.getLong("fineract_balance"); // 0 when never read
                    long pending = rs.getLong("pending");
                    Timestamp asOf = rs.getTimestamp("balance_synced_at");
                    String status = rs.getString("status");
                    String currency = rs.getString("currency");
                    return new AccountBalance(SavingsProduct.valueOf(rs.getString("product")),
                            currency == null ? "UGX" : currency, booked + pending, booked, pending,
                            rs.getInt("pending_payments"), rs.getLong("credits"), rs.getLong("debits"),
                            asOf == null ? null : asOf.toInstant(),
                            status == null ? null : MerchantAccounts.Status.valueOf(status),
                            rs.getString("fineract_account_no"));
                })
                .list()
                .stream()
                .sorted(Comparator.comparing(AccountBalance::product))
                .toList();
    }

    /** What we owe the merchant (their settlement account), if they have one. */
    public List<AccountBalance> settlement(UUID merchantId) {
        return forMerchant(merchantId).stream()
                .filter(b -> b.product() == SavingsProduct.MERCHANT_SETTLEMENT)
                .toList();
    }
}
