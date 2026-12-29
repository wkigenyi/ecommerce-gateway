package com.mobilemoney.gateway.accounting.fineract;

import java.util.Map;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;

/**
 * Fineract ids of everything {@link AccountingSetup} declares, as found or created by the bootstrap. Optional GL
 * accounts ({@link GlAccount#required()} false) are absent when Fineract does not have them.
 */
public record FineractCatalog(long headOfficeId, Map<GlAccount, Long> glAccounts,
                              Map<PaymentChannel, Long> paymentTypes, Map<FeeCharge, Long> charges,
                              Map<SavingsProduct, Long> products) {

    public long glAccount(GlAccount a) {
        Long id = glAccounts.get(a);
        if (id == null) {
            throw new IllegalStateException("GL account " + a.code + " is not in Fineract");
        }
        return id;
    }

    public long paymentType(PaymentChannel c) {
        return paymentTypes.get(c);
    }

    public long charge(FeeCharge c) {
        return charges.get(c);
    }

    public long product(SavingsProduct p) {
        return products.get(p);
    }
}
