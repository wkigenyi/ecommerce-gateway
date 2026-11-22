package com.mobilemoney.gateway.accounting.fineract;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.mobilemoney.gateway.merchant.AccountMode;

/**
 * What the gateway needs to exist in Fineract, as declared in docs/accounting-design.md: the chart of accounts,
 * the payment types money moves through, the fee charges, and the two merchant savings products.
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
        SETTLEMENT_BANK("1200", "Settlement bank account", GlType.ASSET),
        MTN_DISBURSEMENT_WALLET("1210", "MTN MoMo disbursement wallet", GlType.ASSET),
        DIRECT_FEES_RECEIVABLE("1300", "Direct merchant fees receivable", GlType.ASSET),
        /** Also the savings reference account: money arriving without a mapped payment type lands here, visibly. */
        ACCOUNTING_SUSPENSE("1900", "Accounting suspense", GlType.ASSET),
        MERCHANT_SETTLEMENT_PAYABLE("2100", "Merchant settlement payable", GlType.LIABILITY),
        DIRECT_PREPAID_BALANCES("2110", "Direct merchant prepaid balances", GlType.LIABILITY),
        VAT_PAYABLE("2200", "VAT payable", GlType.LIABILITY),
        EXCISE_DUTY_PAYABLE("2210", "Excise duty payable", GlType.LIABILITY),
        /** Fineract requires the transfers suspense account of a savings product to be a liability. */
        TRANSFERS_SUSPENSE("2900", "Transfers suspense", GlType.LIABILITY),
        RETAINED_EARNINGS("3100", "Retained earnings", GlType.EQUITY),
        COLLECTION_FEE_INCOME("4100", "Collection fee income (aggregator)", GlType.INCOME),
        PLATFORM_FEE_INCOME("4200", "Platform fee income (direct)", GlType.INCOME),
        PAYOUT_FEE_INCOME("4300", "Payout fee income", GlType.INCOME),
        /** Required by Fineract's savings mappings (penalties, interest); unused by the gateway. */
        OTHER_INCOME("4900", "Other income", GlType.INCOME),
        MTN_PROVIDER_CHARGES("5100", "MTN provider charges", GlType.EXPENSE),
        AIRTEL_PROVIDER_CHARGES("5110", "Airtel provider charges", GlType.EXPENSE),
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
                GlAccount.MTN_DISBURSEMENT_WALLET);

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
        VAT_ON_FEES("VAT on fees");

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
                Map.of(FeeCharge.PAYOUT_FEE, GlAccount.PAYOUT_FEE_INCOME, FeeCharge.VAT_ON_FEES, GlAccount.VAT_PAYABLE)),
        /**
         * Direct merchants: fees they owe us. Overdrawn = receivable (1300). The overdraft limit is only a backstop:
         * fees are owed whatever the balance, so Fineract must never refuse one. The gateway enforces each
         * merchant's credit limit itself, by refusing new payments.
         */
        MERCHANT_BILLING("Merchant billing", "MBIL", "bill-", AccountMode.DIRECT,
                "Direct merchants: platform fees owed (overdrawn) or prepaid (in credit).",
                true, 1_000_000_000, GlAccount.DIRECT_PREPAID_BALANCES, GlAccount.PLATFORM_FEE_INCOME,
                Map.of(FeeCharge.VAT_ON_FEES, GlAccount.VAT_PAYABLE));

        public final String title;
        public final String shortName;
        /** Account externalId = prefix + merchant id, e.g. {@code settle-<uuid>}. */
        public final String externalIdPrefix;
        /** The mode whose payments post to this product. */
        public final AccountMode mode;
        public final String description;
        public final boolean allowOverdraft;
        /** Fineract overdraft cap (a backstop, see MERCHANT_BILLING). */
        public final long overdraftLimit;
        public final GlAccount control;
        public final GlAccount feeIncome;
        /** Charges whose amounts go to another account than {@link #feeIncome}. */
        public final Map<FeeCharge, GlAccount> chargeAccounts;

        SavingsProduct(String title, String shortName, String externalIdPrefix, AccountMode mode, String description,
                       boolean allowOverdraft,
                       long overdraftLimit, GlAccount control, GlAccount feeIncome,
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
