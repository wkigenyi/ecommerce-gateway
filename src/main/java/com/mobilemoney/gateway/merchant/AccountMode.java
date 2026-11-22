package com.mobilemoney.gateway.merchant;

public enum AccountMode {
    /** Funds go to the platform's own provider accounts; what we owe the merchant is its Fineract settlement account. */
    AGGREGATOR,
    /** Requests use the merchant's own provider credentials; funds go straight to the merchant. */
    DIRECT
}
