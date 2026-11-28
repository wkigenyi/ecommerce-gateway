package com.mobilemoney.gateway.accounting.fineract;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.mobilemoney.gateway.merchant.AccountMode;

/**
 * What the gateway needs to exist in Fineract, as declared in docs/accounting-design.md: the chart of accounts,
 * the payment types money moves through, the fee charges, and the three merchant savings products (section 10 adds
 * card money).
 * {@link FineractBootstrap} creates whatever is missing. Codes and names are matched exactly, so renaming one here
 * creates a new item in Fineract rather than renaming the old one.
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

    public enum GlAccount {
        MTN_COLLECTION_WALLET("1100", "MTN MoMo collection wallet", GlType.ASSET),
        AIRTEL_COLLECTION_WALLET("1110", "Airtel Money collection wallet", GlType.ASSET),
        /** What Flutterwave holds for us: card money collected, until it settles to our bank. */
        CARD_PROCESSOR_RECEIVABLE("1120", "Card processor receivable (Flutterwave)", GlType.ASSET),
        SETTLEMENT_BANK("1200", "Settlement bank account", GlType.ASSET),
        MTN_DISBURSEMENT_WALLET("1210", "MTN MoMo disbursement wallet", GlType.ASSET),
        AIRTEL_DISBURSEMENT_WALLET("1220", "Airtel Money disbursement wallet", GlType.ASSET),
        DIRECT_FEES_RECEIVABLE("1300", "Direct merchant fees receivable", GlType.ASSET),
        /** Overdraft portfolio of the card product: merchants owing us after chargebacks or refunds. */
        MERCHANT_CARD_RECEIVABLE("1310", "Merchant card receivable", GlType.ASSET),
        /** Also the savings reference account: money arriving without a mapped payment type lands here, visibly. */
        ACCOUNTING_SUSPENSE("1900", "Accounting suspense", GlType.ASSET),
        /** Card money on its way from a card account to a settlement account; 0 once each release is booked. */
        CARD_RELEASE_CLEARING("1950", "Card release clearing", GlType.ASSET),
        MERCHANT_SETTLEMENT_PAYABLE("2100", "Merchant settlement payable", GlType.LIABILITY),
        DIRECT_PREPAID_BALANCES("2110", "Direct merchant prepaid balances", GlType.LIABILITY),
        MERCHANT_CARD_BALANCES("2120", "Merchant card balances held", GlType.LIABILITY),
        VAT_PAYABLE("2200", "VAT payable", GlType.LIABILITY),
        EXCISE_DUTY_PAYABLE("2210", "Excise duty payable", GlType.LIABILITY),
        /** Fineract requires the transfers suspense account of a savings product to be a liability. */
        TRANSFERS_SUSPENSE("2900", "Transfers suspense", GlType.LIABILITY),
        RETAINED_EARNINGS("3100", "Retained earnings", GlType.EQUITY),
        COLLECTION_FEE_INCOME("4100", "Collection fee income (aggregator)", GlType.INCOME),
        CARD_FEE_INCOME("4110", "Card fee income", GlType.INCOME),
        PLATFORM_FEE_INCOME("4200", "Platform fee income (direct)", GlType.INCOME),
        PAYOUT_FEE_INCOME("4300", "Payout fee income", GlType.INCOME),
        CHARGEBACK_FEE_INCOME("4310", "Chargeback fee income", GlType.INCOME),
        /** Required by Fineract's savings mappings (penalties, interest); unused by the gateway. */
        OTHER_INCOME("4900", "Other income", GlType.INCOME),
        MTN_PROVIDER_CHARGES("5100", "MTN provider charges", GlType.EXPENSE),
        AIRTEL_PROVIDER_CHARGES("5110", "Airtel provider charges", GlType.EXPENSE),
        /** Flutterwave's fee per payment and its chargeback fees. */
        CARD_PROCESSOR_CHARGES("5120", "Card processor charges", GlType.EXPENSE),
        PAYOUT_CHARGES("5200", "Payout charges", GlType.EXPENSE),
        /** Required by Fineract's savings mappings; merchant balances earn no interest. */
        INTEREST_ON_MERCHANT_BALANCES("5300", "Interest on merchant balances (unused)", GlType.EXPENSE),
        BAD_DEBTS_WRITTEN_OFF("5900", "Bad debts written off", GlType.EXPENSE);

        public final String code;
        public final String title;
        public final GlType type;

        GlAccount(String code, String title, GlType type) {
            this.code = code;
            this.title = title;
            this.type = type;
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
