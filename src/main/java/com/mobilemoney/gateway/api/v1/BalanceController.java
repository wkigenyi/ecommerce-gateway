package com.mobilemoney.gateway.api.v1;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.ledger.LedgerService;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * Collected funds the platform holds for an AGGREGATOR merchant (LIVE payments only). DIRECT merchants are paid
 * into their own provider accounts, so their list is always empty.
 */
@RestController
class BalanceController {

    record BalanceResponse(AccountMode accountMode, List<LedgerService.Balance> balances) {}

    private final LedgerService ledger;

    BalanceController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @GetMapping("/api/v1/balance")
    BalanceResponse balance(@CurrentMerchant MerchantPrincipal merchant) {
        return new BalanceResponse(merchant.accountMode(), ledger.balances(merchant.merchantId()));
    }
}
