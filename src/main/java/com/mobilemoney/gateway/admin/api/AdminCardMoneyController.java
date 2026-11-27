package com.mobilemoney.gateway.admin.api;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.CardReleases;
import com.mobilemoney.gateway.accounting.CardTerms;
import com.mobilemoney.gateway.merchant.MerchantService;

/**
 * A merchant's card money (docs/accounting-design.md 10.7): what its card account holds, how much of it must stay
 * (holdback and reserve), what the next daily release would move, and its latest releases and covers; and the
 * terms that decide it. Also served to the web UI under {@code /api/ui/admin/...}.
 */
@RestController
@RequestMapping({"/api/admin/merchants/{id}", "/api/ui/admin/merchants/{id}"})
class AdminCardMoneyController {

    /** Range errors come back per field ({@code fields}). */
    record SetTermsRequest(@NotNull @Min(CardTerms.MIN_HOLDBACK_DAYS) @Max(CardTerms.MAX_HOLDBACK_DAYS) Integer holdbackDays,
                           @NotNull @Min(0) @Max(CardTerms.MAX_RESERVE_BPS) Integer reserveBps,
                           @NotNull @Min(0) @Max(CardTerms.MAX_RESERVE_DAYS) Integer reserveDays) {}

    private final MerchantService merchants;
    private final CardTerms terms;
    private final CardReleases releases;

    AdminCardMoneyController(MerchantService merchants, CardTerms terms, CardReleases releases) {
        this.merchants = merchants;
        this.terms = terms;
        this.releases = releases;
    }

    @GetMapping("/card-money")
    CardReleases.Summary cardMoney(@PathVariable UUID id) {
        merchants.get(id);
        return releases.summary(id, releases.today());
    }

    @GetMapping("/card-terms")
    CardTerms.EffectiveTerms get(@PathVariable UUID id) {
        merchants.get(id);
        return terms.effective(id);
    }

    @PutMapping("/card-terms")
    CardTerms.EffectiveTerms set(@PathVariable UUID id, @Valid @RequestBody SetTermsRequest req) {
        merchants.get(id);
        return terms.setCustom(id, new CardTerms.Terms(req.holdbackDays(), req.reserveBps(), req.reserveDays()));
    }

    /** Back to the platform's terms. */
    @DeleteMapping("/card-terms")
    CardTerms.EffectiveTerms reset(@PathVariable UUID id) {
        merchants.get(id);
        return terms.reset(id);
    }
}
