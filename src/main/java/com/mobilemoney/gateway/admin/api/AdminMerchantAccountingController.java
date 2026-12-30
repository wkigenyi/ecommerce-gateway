package com.mobilemoney.gateway.admin.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.MerchantAccounts;
import com.mobilemoney.gateway.accounting.fineract.FineractSetup;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.MerchantService;

/**
 * A merchant's accounts in Fineract, the accounting system: which exist, and whether opening them worked. Also
 * served to the web UI under {@code /api/ui/admin/...}.
 */
@RestController
@RequestMapping({"/api/admin/merchants/{id}/accounting", "/api/ui/admin/merchants/{id}/accounting"})
class AdminMerchantAccountingController {

    /**
     * {@code fineractEnabled} false: the gateway is not connected to Fineract, so accounts stay PENDING.
     * {@code setupReady} false: connected, but the chart of accounts is not set up yet ({@code setupError} says why).
     */
    record AccountingResponse(boolean fineractEnabled, boolean setupReady, String setupError,
                              List<AccountResponse> accounts) {}

    /** {@code product} MERCHANT_SETTLEMENT holds what we owe the merchant; MERCHANT_BILLING what it owes us. */
    record AccountResponse(String product, AccountMode mode, MerchantAccounts.Status status, Long fineractClientId,
                           Long fineractAccountId, String accountNo, int attempts, Instant nextAttemptAt,
                           String lastError, Instant createdAt, Instant openedAt) {
        static AccountResponse of(MerchantAccounts.Row r) {
            return new AccountResponse(r.product().name(), r.product().mode, r.status(), r.fineractClientId(),
                    r.fineractAccountId(), r.fineractAccountNo(), r.attempts(),
                    r.status() == MerchantAccounts.Status.PENDING ? r.nextAttemptAt() : null, r.lastError(),
                    r.createdAt(), r.openedAt());
        }
    }

    private final MerchantService merchants;
    private final MerchantAccounts accounts;
    private final ObjectProvider<FineractSetup> setup;

    AdminMerchantAccountingController(MerchantService merchants, MerchantAccounts accounts,
                                      ObjectProvider<FineractSetup> setup) {
        this.merchants = merchants;
        this.accounts = accounts;
        this.setup = setup;
    }

    @GetMapping
    AccountingResponse get(@PathVariable UUID id) {
        merchants.get(id);
        return response(id);
    }

    /** Tries the merchant's FAILED and PENDING accounts again now. Harmless when all are open. */
    @PostMapping("/retry")
    AccountingResponse retry(@PathVariable UUID id) {
        merchants.get(id);
        accounts.retry(id);
        return response(id);
    }

    private AccountingResponse response(UUID id) {
        FineractSetup s = setup.getIfAvailable();
        List<AccountResponse> rows = accounts.forMerchant(id).stream().map(AccountResponse::of).toList();
        return new AccountingResponse(s != null, s != null && s.catalog().isPresent(),
                s == null ? null : s.lastError(), rows);
    }
}
