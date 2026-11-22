package com.mobilemoney.gateway.api.v1;

import java.time.Instant;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.MerchantBalances;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.security.CurrentMerchant;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * What the platform owes the merchant: money collected on its behalf as an AGGREGATOR (LIVE payments only), less
 * our fees. Empty for a merchant that was only ever DIRECT, since those are paid into their own accounts.
 */
@RestController
class BalanceController {

    /**
     * {@code balance}: owed now, = {@code booked} (in the books as of {@code asOf}; null before the first read) +
     * {@code pending} (payments not in that figure yet). {@code credits} / {@code debits}: gross collected and fees
     * charged, all time.
     */
    record Balance(String currency, long credits, long debits, long balance, long booked, long pending,
                   Instant asOf) {}

    record BalanceResponse(AccountMode accountMode, List<Balance> balances) {}

    private final MerchantBalances balances;

    BalanceController(MerchantBalances balances) {
        this.balances = balances;
    }

    @GetMapping("/api/v1/balance")
    BalanceResponse balance(@CurrentMerchant MerchantPrincipal merchant) {
        return new BalanceResponse(merchant.accountMode(), balances.settlement(merchant.merchantId()).stream()
                .map(b -> new Balance(b.currency(), b.credits(), b.debits(), b.balance(), b.booked(), b.pending(),
                        b.asOf()))
                .toList());
    }
}
