package com.mobilemoney.gateway.accounting.fineract;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.mobilemoney.gateway.merchant.AccountMode;

/**
 * What the gateway needs to exist in Fineract, as declared in docs/accounting-design.md: the chart of accounts,
 * the payment types money moves through, the fee charges, and the three merchant savings products (section 10 adds
 * card money).
 * {@link FineractBootstrap} creates whatever is missing, except the GL accounts: the accountant creates those (only
 * local development creates them too). GL accounts are matched by code, the rest by exact name, so renaming one of
 * those here creates a new item in Fineract rather than renaming the old one.
 */
public final class AccountingSetup {

    private AccountingSetup() {}

    public static final String CURRENCY = "UGX";

    /** Fineract GL account types (the {@code type} id of /glaccounts). */
    public enum GlType {
        ASSET(1), LIABILITY(2), EQUITY(3), INCOME(4), EXPENSE(5);

        final int id;

        GlType(int id) {
            this.id = id;
        }
    }

    /** Whether anything is booked to a GL account. */
    public enum Use {
        /** The gateway's bookings reach it, directly or through a savings product. */
        BOOKED,
        /** Fineract's savings products must name it; nothing the gateway does books to it. */
        REQUIRED_BY_FINERACT,
        /** Part of the agreed chart, but nothing books to it yet: optional, set-up never waits for it. */
        RESERVED
    }

    /** The texts are shown to accountants (Settings > Fineract), so they are plain sentences. */
    public enum GlAccount {
        MTN_COLLECTION_WALLET("1100", "MTN MoMo collection wallet", GlType.ASSET, Use.BOOKED, true,
                "Money customers paid by MTN MoMo that sits in our MTN collection wallet.",
                "MTN payments for aggregator merchants",
                "Invoices that direct merchants pay by MTN MoMo",
                "MTN statements: provider charges, transfers to the bank and differences"),
        AIRTEL_COLLECTION_WALLET("1110", "Airtel Money collection wallet", GlType.ASSET, Use.BOOKED, true,
                "Money customers paid by Airtel Money that sits in our Airtel collection wallet.",
                "Airtel payments for aggregator merchants",
                "Invoices that direct merchants pay by Airtel Money",
                "Airtel statements: provider charges, transfers to the bank and differences"),
        /** What Flutterwave holds for us: card money collected, until it settles to our bank. */
        CARD_PROCESSOR_RECEIVABLE("1120", "Card processor receivable (Flutterwave)", GlType.ASSET, Use.BOOKED, true,
                "Card money Flutterwave has collected for us and not yet paid to our bank.",
                "Card payments",
                "Card refunds and chargebacks",
                "Card settlements"),
        SETTLEMENT_BANK("1200", "Settlement bank account", GlType.ASSET, Use.BOOKED, true,
                "Our bank account: money arrives here from the wallets and Flutterwave, and leaves as "
                        + "payouts.",
                "Payouts by bank",
                "Invoices that direct merchants pay by bank transfer",
                "Card settlements",
                "Transfers from the wallets, from MTN and Airtel statements"),
        MTN_DISBURSEMENT_WALLET("1210", "MTN MoMo disbursement wallet", GlType.ASSET, Use.BOOKED, false,
                "The MTN MoMo wallet we pay merchants from.",
                "Payouts to MTN wallets"),
        AIRTEL_DISBURSEMENT_WALLET("1220", "Airtel Money disbursement wallet", GlType.ASSET, Use.BOOKED, false,
                "The Airtel Money wallet we pay merchants from.",
                "Payouts to Airtel wallets"),
        DIRECT_FEES_RECEIVABLE("1300", "Direct merchant fees receivable", GlType.ASSET, Use.BOOKED, false,
                "Fees that direct merchants owe us and have not paid yet.",
                "Platform fees and the VAT on them, until paid"),
        /** Overdraft portfolio of the card product: merchants owing us after chargebacks or refunds. */
        MERCHANT_CARD_RECEIVABLE("1310", "Merchant card receivable", GlType.ASSET, Use.BOOKED, false,
                "What merchants owe us when refunds or chargebacks are more than the card money we hold "
                        + "for them.",
                "Card refunds and chargebacks beyond a merchant's card balance",
                "Card write-offs"),
        /** Also the savings reference account: money arriving without a mapped payment type lands here, visibly. */
        ACCOUNTING_SUSPENSE("1900", "Accounting suspense", GlType.ASSET, Use.BOOKED, true,
                "Differences waiting to be explained. It should normally be zero.",
                "MTN and Airtel statement lines that match no payment",
                "Money that arrives in Fineract without a payment type the gateway knows"),
        /** Card money on its way from a card account to a settlement account; 0 once each release is booked. */
        CARD_RELEASE_CLEARING("1950", "Card release clearing", GlType.ASSET, Use.BOOKED, false,
                "Card money on its way from a merchant's card balance to its settlement balance. It "
                        + "returns to zero once each release is fully booked.",
                "Card releases",
                "Settlement money that covers an overdrawn card balance"),
        MERCHANT_SETTLEMENT_PAYABLE("2100", "Merchant settlement payable", GlType.LIABILITY, Use.BOOKED, false,
                "What we owe aggregator merchants: money collected for them, less our fees, until it is "
                        + "paid out.",
                "Payments for aggregator merchants",
                "Collection fees, payout fees and the VAT on them",
                "Card releases",
                "Payouts"),
        DIRECT_PREPAID_BALANCES("2110", "Direct merchant prepaid balances", GlType.LIABILITY, Use.BOOKED, false,
                "Money direct merchants have paid us ahead of their fees.",
                "Invoice payments beyond what is owed",
                "Platform fees taken from a prepaid balance"),
        MERCHANT_CARD_BALANCES("2120", "Merchant card balances held", GlType.LIABILITY, Use.BOOKED, false,
                "Card money we hold for merchants until it is released to their settlement balance.",
                "Card payments",
                "Card fees and the VAT on them",
                "Card refunds and chargebacks",
                "Card releases"),
        VAT_PAYABLE("2200", "VAT payable", GlType.LIABILITY, Use.BOOKED, false,
                "VAT we charged on our fees and owe to the tax authority.",
                "VAT on fees, once a VAT rate is set"),
        EXCISE_DUTY_PAYABLE("2210", "Excise duty payable", GlType.LIABILITY, Use.RESERVED, false,
                "Excise duty on our fees, if it turns out to apply. Kept ready; nothing is booked to it "
                        + "today."),
        /** Fineract requires the transfers suspense account of a savings product to be a liability. */
        TRANSFERS_SUSPENSE("2900", "Transfers suspense", GlType.LIABILITY, Use.REQUIRED_BY_FINERACT, false,
                "Fineract asks for this account on every savings product, for transfers between "
                        + "accounts. The gateway makes no such transfers, so it stays at zero."),
        RETAINED_EARNINGS("3100", "Retained earnings", GlType.EQUITY, Use.RESERVED, false,
                "Profit kept from earlier years, for the accountant's year-end entries. The gateway "
                        + "books nothing to it."),
        COLLECTION_FEE_INCOME("4100", "Collection fee income (aggregator)", GlType.INCOME, Use.BOOKED, false,
                "Fees we earn on mobile money payments collected for aggregator merchants.",
                "Collection fees"),
        CARD_FEE_INCOME("4110", "Card fee income", GlType.INCOME, Use.BOOKED, false,
                "Fees we earn on card payments.",
                "Card fees"),
        PLATFORM_FEE_INCOME("4200", "Platform fee income (direct)", GlType.INCOME, Use.BOOKED, false,
                "Fees we earn from direct merchants, who collect into their own wallets.",
                "Platform fees"),
        PAYOUT_FEE_INCOME("4300", "Payout fee income", GlType.INCOME, Use.BOOKED, false,
                "Fees we charge merchants for paying them out.",
                "Payout fees, when one is set"),
        CHARGEBACK_FEE_INCOME("4310", "Chargeback fee income", GlType.INCOME, Use.BOOKED, false,
                "Fees we charge merchants when a card payment is disputed.",
                "Chargeback fees, when one is charged"),
        /** Required by Fineract's savings mappings (penalties, interest); unused by the gateway. */
        OTHER_INCOME("4900", "Other income", GlType.INCOME, Use.REQUIRED_BY_FINERACT, false,
                "Fineract asks for an income account for penalties and interest on every savings "
                        + "product. The gateway charges neither, so it stays at zero."),
        MTN_PROVIDER_CHARGES("5100", "MTN provider charges", GlType.EXPENSE, Use.BOOKED, true,
                "What MTN charges us for its service.",
                "MTN statements"),
        AIRTEL_PROVIDER_CHARGES("5110", "Airtel provider charges", GlType.EXPENSE, Use.BOOKED, true,
                "What Airtel charges us for its service.",
                "Airtel statements"),
        /** Flutterwave's fee per payment and its chargeback fees. */
        CARD_PROCESSOR_CHARGES("5120", "Card processor charges", GlType.EXPENSE, Use.BOOKED, true,
                "What Flutterwave charges us per card payment and per chargeback.",
                "Card settlements"),
        PAYOUT_CHARGES("5200", "Payout charges", GlType.EXPENSE, Use.RESERVED, false,
                "Bank and wallet charges for payouts that we pay ourselves. Kept ready; the gateway does "
                        + "not book them today."),
        /** Required by Fineract's savings mappings; merchant balances earn no interest. */
        INTEREST_ON_MERCHANT_BALANCES("5300", "Interest on merchant balances (unused)", GlType.EXPENSE, Use.REQUIRED_BY_FINERACT, false,
                "Fineract asks for an interest account on every savings product. Merchant balances earn "
                        + "no interest, so it stays at zero."),
        BAD_DEBTS_WRITTEN_OFF("5900", "Bad debts written off", GlType.EXPENSE, Use.BOOKED, false,
                "Money merchants owe us that we have given up collecting.",
                "Card write-offs");

        public final String code;
        public final String title;
        public final GlType type;
        public final Use use;
        /**
         * The gateway sends journal entries to it ({@link FineractJournal}), which Fineract refuses on an account
         * that is disabled or does not allow manual entries. Bookings on merchant accounts have no such rule.
         */
        public final boolean journalEntries;
        public final String purpose;
        /** What books to it; empty unless {@link Use#BOOKED}. */
        public final List<String> usedBy;

        GlAccount(String code, String title, GlType type, Use use, boolean journalEntries, String purpose,
                  String... usedBy) {
            this.code = code;
            this.title = title;
            this.type = type;
            this.use = use;
            this.journalEntries = journalEntries;
            this.purpose = purpose;
            this.usedBy = List.of(usedBy);
        }

        /** Whether the gateway can work without it in Fineract. */
        public boolean required() {
            return use != Use.RESERVED;
        }
    }

    /** Payment types, each mapped to the asset account the money moves in or out of. */
    public enum PaymentChannel {
        MTN_COLLECTION("MTN collection", "MTN MoMo collection into the platform wallet", GlAccount.MTN_COLLECTION_WALLET),
        AIRTEL_COLLECTION("Airtel collection", "Airtel Money collection into the platform wallet",
                GlAccount.AIRTEL_COLLECTION_WALLET),
        BANK_TRANSFER("Bank transfer", "Transfer through the settlement bank account", GlAccount.SETTLEMENT_BANK),
        MTN_DISBURSEMENT("MTN disbursement", "MTN MoMo payout from the disbursement wallet",
                GlAccount.MTN_DISBURSEMENT_WALLET),
        AIRTEL_DISBURSEMENT("Airtel disbursement", "Airtel Money payout from the disbursement wallet",
                GlAccount.AIRTEL_DISBURSEMENT_WALLET),
        /** Card payments collected by Flutterwave, and refunds and chargebacks it takes back. */
        FLUTTERWAVE_CARD("Flutterwave card", "Card money held by Flutterwave until it settles",
                GlAccount.CARD_PROCESSOR_RECEIVABLE),
        /** Card money released from a merchant's card account to its settlement account (and back, to cover). */
        CARD_RELEASE("Card release", "Card money moving between a merchant's card and settlement accounts",
                GlAccount.CARD_RELEASE_CLEARING),
        /**
         * What an overdrawn card account owes and will not be recovered: a deposit that clears the overdraft
         * (receivable 1310) against bad debts (5900).
         */
        CARD_WRITE_OFF("Card write-off", "Uncollectable card money owed by a merchant, written off",
                GlAccount.BAD_DEBTS_WRITTEN_OFF);

        public final String title;
        public final String description;
        public final GlAccount fundSource;

        PaymentChannel(String title, String description, GlAccount fundSource) {
            this.title = title;
            this.description = description;
            this.fundSource = fundSource;
        }
    }

    /** Savings charges with a flat amount the gateway passes on each use (it computes fees itself). */
    public enum FeeCharge {
        COLLECTION_FEE("Collection fee"),
        PLATFORM_FEE("Platform fee"),
        PAYOUT_FEE("Payout fee"),
        VAT_ON_FEES("VAT on fees"),
        CARD_FEE("Card fee"),
        CHARGEBACK_FEE("Chargeback fee");

        public final String title;

        FeeCharge(String title) {
            this.title = title;
        }
    }

    public enum SavingsProduct {
        /** Aggregator merchants: what we owe them. Never overdrawn. */
        MERCHANT_SETTLEMENT("Merchant settlement", "MSET", "settle-", AccountMode.AGGREGATOR,
                "Aggregator merchants: money collected on their behalf, less fees, until paid out.",
                false, 0, GlAccount.MERCHANT_SETTLEMENT_PAYABLE, GlAccount.COLLECTION_FEE_INCOME,
                GlAccount.DIRECT_FEES_RECEIVABLE,
                Map.of(FeeCharge.PAYOUT_FEE, GlAccount.PAYOUT_FEE_INCOME, FeeCharge.VAT_ON_FEES, GlAccount.VAT_PAYABLE)),
        /**
         * Direct merchants: fees they owe us. Overdrawn = receivable (1300). The overdraft limit is only a backstop:
         * fees are owed whatever the balance, so Fineract must never refuse one. The gateway enforces each
         * merchant's credit limit itself, by refusing new payments.
         */
        MERCHANT_BILLING("Merchant billing", "MBIL", "bill-", AccountMode.DIRECT,
                "Direct merchants: platform fees owed (overdrawn) or prepaid (in credit).",
                true, 1_000_000_000, GlAccount.DIRECT_PREPAID_BALANCES, GlAccount.PLATFORM_FEE_INCOME,
                GlAccount.DIRECT_FEES_RECEIVABLE,
                Map.of(FeeCharge.VAT_ON_FEES, GlAccount.VAT_PAYABLE)),
        /**
         * Card money, for every merchant taking cards whatever its mode (card money is always aggregated): held here
         * after a holdback and a reserve, then released to the merchant's settlement account. A chargeback or
         * refund is booked whatever the balance, so it may be overdrawn: the overdrawn part is a receivable (1310).
         * As for billing, the overdraft limit is only a backstop; the gateway never releases or pays out into it.
         */
        MERCHANT_CARD("Merchant card", "MCRD", "card-", AccountMode.AGGREGATOR,
                "Card money held for a merchant (holdback and reserve) until it is released to settlement.",
                true, 1_000_000_000, GlAccount.MERCHANT_CARD_BALANCES, GlAccount.CARD_FEE_INCOME,
                GlAccount.MERCHANT_CARD_RECEIVABLE,
                Map.of(FeeCharge.CHARGEBACK_FEE, GlAccount.CHARGEBACK_FEE_INCOME,
                        FeeCharge.VAT_ON_FEES, GlAccount.VAT_PAYABLE));

        public final String title;
        public final String shortName;
        /** Account externalId = prefix + merchant id, e.g. {@code settle-<uuid>}. */
        public final String externalIdPrefix;
        /** The mode whose payments post to this product (card payments are always AGGREGATOR). */
        public final AccountMode mode;
        public final String description;
        public final boolean allowOverdraft;
        /** Fineract overdraft cap (a backstop, see MERCHANT_BILLING). */
        public final long overdraftLimit;
        public final GlAccount control;
        public final GlAccount feeIncome;
        /** Where an overdrawn balance sits (a receivable). Fineract requires one even without overdraft. */
        public final GlAccount overdraftPortfolio;
        /** Charges whose amounts go to another account than {@link #feeIncome}. */
        public final Map<FeeCharge, GlAccount> chargeAccounts;

        SavingsProduct(String title, String shortName, String externalIdPrefix, AccountMode mode, String description,
                       boolean allowOverdraft,
                       long overdraftLimit, GlAccount control, GlAccount feeIncome, GlAccount overdraftPortfolio,
                       Map<FeeCharge, GlAccount> chargeAccounts) {
            this.title = title;
            this.shortName = shortName;
            this.externalIdPrefix = externalIdPrefix;
            this.mode = mode;
            this.description = description;
            this.allowOverdraft = allowOverdraft;
            this.overdraftLimit = overdraftLimit;
            this.control = control;
            this.feeIncome = feeIncome;
            this.overdraftPortfolio = overdraftPortfolio;
            this.chargeAccounts = chargeAccounts;
        }

        public String accountExternalId(UUID merchantId) {
            return externalIdPrefix + merchantId;
        }

        public static SavingsProduct forMode(AccountMode mode) {
            return mode == AccountMode.DIRECT ? MERCHANT_BILLING : MERCHANT_SETTLEMENT;
        }

        /** Every product accepts every payment channel; the channel decides the asset account. */
        public List<PaymentChannel> channels() {
            return List.of(PaymentChannel.values());
        }
    }
}
