package com.mobilemoney.gateway.admin.api;

import java.util.List;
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

import com.mobilemoney.gateway.accounting.FeePlans;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.MerchantService;

/**
 * A merchant's fee plans, one per account mode: the platform default unless an admin set the merchant's own.
 * A payment's fee is fixed when it succeeds, under the plan for the mode it was made in; changing a plan never
 * changes past fees. Also served to the web UI under {@code /api/ui/admin/...}.
 */
@RestController
@RequestMapping({"/api/admin/merchants/{id}/fee-plan", "/api/ui/admin/merchants/{id}/fee-plan"})
class AdminFeePlanController {

    /**
     * {@code vatRateBps}: VAT added on top of each fee (0 = not charged). {@code plans}: mobile money, the merchant's
     * current mode first. {@code card}: the card fee, for every card payment whatever the mode (card money is always
     * aggregated), deducted from the card money.
     */
    record FeePlanResponse(AccountMode currentMode, int vatRateBps, List<PlanResponse> plans, PlanResponse card) {}

    /**
     * {@code percentBps} in basis points of the gross amount (50 = 0.50%); {@code maxFee} null = no cap.
     * {@code custom} false: the platform default, shown again in {@code platformDefault}.
     */
    record PlanResponse(AccountMode mode, int percentBps, long minFee, Long maxFee, boolean custom,
                        PlanValues platformDefault) {
        static PlanResponse of(FeePlans.EffectivePlan e) {
            FeePlans.Plan p = e.plan();
            FeePlans.Plan d = e.platformDefault();
            return new PlanResponse(p.mode(), p.percentBps(), p.minFee(), p.maxFee(), e.custom(),
                    new PlanValues(d.percentBps(), d.minFee(), d.maxFee()));
        }
    }

    record PlanValues(int percentBps, long minFee, Long maxFee) {}

    /** Range errors come back per field ({@code fields}); "maxFee below minFee" is a form-level error. */
    record SetPlanRequest(@NotNull @Min(0) @Max(FeePlans.MAX_PERCENT_BPS) Integer percentBps,
                          @NotNull @Min(0) Long minFee,
                          @Min(0) Long maxFee) {}

    private final MerchantService merchants;
    private final FeePlans fees;

    AdminFeePlanController(MerchantService merchants, FeePlans fees) {
        this.merchants = merchants;
        this.fees = fees;
    }

    @GetMapping
    FeePlanResponse get(@PathVariable UUID id) {
        return response(id);
    }

    /** Sets the merchant's own plan for {@code mode}. */
    @PutMapping("/{mode}")
    FeePlanResponse set(@PathVariable UUID id, @PathVariable AccountMode mode,
                        @Valid @RequestBody SetPlanRequest req) {
        merchants.get(id);
        fees.setCustom(id, mode, req.percentBps(), req.minFee(), req.maxFee());
        return response(id);
    }

    /** Sets the merchant's own card plan. A literal path, so it wins over {@code /{mode}}. */
    @PutMapping("/card")
    FeePlanResponse setCard(@PathVariable UUID id, @Valid @RequestBody SetPlanRequest req) {
        merchants.get(id);
        fees.setCustomCard(id, req.percentBps(), req.minFee(), req.maxFee());
        return response(id);
    }

    /** The card plan back to the platform default. */
    @DeleteMapping("/card")
    FeePlanResponse resetCard(@PathVariable UUID id) {
        merchants.get(id);
        fees.resetCard(id);
        return response(id);
    }

    /** Back to the platform default for {@code mode}. */
    @DeleteMapping("/{mode}")
    FeePlanResponse reset(@PathVariable UUID id, @PathVariable AccountMode mode) {
        merchants.get(id);
        fees.reset(id, mode);
        return response(id);
    }

    private FeePlanResponse response(UUID id) {
        AccountMode current = merchants.get(id).getAccountMode();
        List<PlanResponse> plans = fees.effectiveAll(id).stream()
                .sorted((a, b) -> a.plan().mode() == current ? -1 : b.plan().mode() == current ? 1 : 0)
                .map(PlanResponse::of)
                .toList();
        return new FeePlanResponse(current, fees.vatRateBps(), plans, PlanResponse.of(fees.effectiveCard(id)));
    }
}
