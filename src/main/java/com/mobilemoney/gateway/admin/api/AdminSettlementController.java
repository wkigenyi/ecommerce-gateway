package com.mobilemoney.gateway.admin.api;

import java.security.Principal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.settlement.PayoutSettings;
import com.mobilemoney.gateway.settlement.SettlementBatches;

/** Payouts to AGGREGATOR merchants: payout details, and settlement batches. Also under {@code /api/ui/admin}. */
@RestController
class AdminSettlementController {

    private static final int MAX_PAGE_SIZE = 200;

    /** {@code settings} is omitted until the merchant has payout details. */
    record PayoutSettingsResponse(PayoutSettings.Settings settings, long available, long platformMinimumPayout,
                                  PayoutSettings.Schedule platformSchedule) {}

    record PayoutSettingsRequest(@NotNull PayoutSettings.Method method, @Size(max = 100) String bankName,
                                 @Size(max = 100) String bankBranch, @NotBlank @Size(max = 150) String accountName,
                                 @Size(max = 40) String accountNumber, @Size(max = 20) String msisdn,
                                 PayoutSettings.Schedule schedule, @Min(0) Long minimumPayout) {}

    record CreateBatchRequest(List<UUID> merchantIds) {}

    record BatchPage(List<SettlementBatches.Batch> items, int page, int size, long total) {}

    record AmountRequest(@NotNull @Min(1) Long amount) {}

    record PaidRequest(@NotBlank @Size(max = 100) String reference, @NotNull LocalDate paidOn) {}

    record FailedRequest(@NotBlank @Size(max = 300) String reason) {}

    private final PayoutSettings settings;
    private final SettlementBatches batches;
    private final MerchantService merchants;

    AdminSettlementController(PayoutSettings settings, SettlementBatches batches, MerchantService merchants) {
        this.settings = settings;
        this.batches = batches;
        this.merchants = merchants;
    }

    @GetMapping({"/api/admin/merchants/{id}/payout-settings", "/api/ui/admin/merchants/{id}/payout-settings"})
    PayoutSettingsResponse payoutSettings(@PathVariable UUID id) {
        merchants.get(id); // 404 for unknown merchants
        return new PayoutSettingsResponse(settings.get(id).orElse(null), batches.available(id),
                settings.platformMinimum(), settings.platformSchedule());
    }

    /** Where the merchant is paid. Every change is recorded with who made it. */
    @PutMapping({"/api/admin/merchants/{id}/payout-settings", "/api/ui/admin/merchants/{id}/payout-settings"})
    PayoutSettingsResponse savePayoutSettings(@PathVariable UUID id, @Valid @RequestBody PayoutSettingsRequest req,
                                              Principal who) {
        merchants.get(id);
        settings.save(id, new PayoutSettings.Update(req.method(), req.bankName(), req.bankBranch(), req.accountName(),
                req.accountNumber(), req.msisdn(), req.schedule(), req.minimumPayout()), who.getName());
        return payoutSettings(id);
    }

    /** Every merchant with a settlement account, and whether a new batch would pay it (and why not). */
    @GetMapping({"/api/admin/payouts/candidates", "/api/ui/admin/payouts/candidates"})
    List<SettlementBatches.Candidate> candidates() {
        return batches.candidates();
    }

    @GetMapping({"/api/admin/settlement-batches", "/api/ui/admin/settlement-batches"})
    BatchPage list(@RequestParam(required = false) SettlementBatches.BatchStatus status,
                   @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        int p = Math.max(page, 0);
        int s = Math.clamp(size, 1, MAX_PAGE_SIZE);
        SettlementBatches.Page<SettlementBatches.Batch> found = batches.list(status, p * s, s);
        return new BatchPage(found.items(), p, s, found.total());
    }

    /** Proposes a DRAFT batch: every merchant due, or just {@code merchantIds}. */
    @PostMapping({"/api/admin/settlement-batches", "/api/ui/admin/settlement-batches"})
    @ResponseStatus(HttpStatus.CREATED)
    SettlementBatches.BatchDetail create(@RequestBody(required = false) CreateBatchRequest req, Principal who) {
        return batches.create(req == null ? null : req.merchantIds(), who.getName());
    }

    @GetMapping({"/api/admin/settlement-batches/{id}", "/api/ui/admin/settlement-batches/{id}"})
    SettlementBatches.BatchDetail get(@PathVariable UUID id) {
        return batches.detail(id);
    }

    @GetMapping({"/api/admin/settlement-batches/{id}/export.csv", "/api/ui/admin/settlement-batches/{id}/export.csv"})
    ResponseEntity<String> export(@PathVariable UUID id) {
        String number = batches.detail(id).batch().number();
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + number + ".csv\"")
                .body(batches.csv(id));
    }

    @PatchMapping({"/api/admin/settlement-batches/{id}/lines/{lineId}",
            "/api/ui/admin/settlement-batches/{id}/lines/{lineId}"})
    SettlementBatches.BatchDetail setAmount(@PathVariable UUID id, @PathVariable UUID lineId,
                                            @Valid @RequestBody AmountRequest req) {
        return batches.setAmount(id, lineId, req.amount());
    }

    @DeleteMapping({"/api/admin/settlement-batches/{id}/lines/{lineId}",
            "/api/ui/admin/settlement-batches/{id}/lines/{lineId}"})
    SettlementBatches.BatchDetail removeLine(@PathVariable UUID id, @PathVariable UUID lineId) {
        return batches.removeLine(id, lineId);
    }

    @PostMapping({"/api/admin/settlement-batches/{id}/approve", "/api/ui/admin/settlement-batches/{id}/approve"})
    SettlementBatches.BatchDetail approve(@PathVariable UUID id, Principal who) {
        return batches.approve(id, who.getName());
    }

    @PostMapping({"/api/admin/settlement-batches/{id}/cancel", "/api/ui/admin/settlement-batches/{id}/cancel"})
    SettlementBatches.BatchDetail cancel(@PathVariable UUID id, Principal who) {
        return batches.cancel(id, who.getName());
    }

    @PostMapping({"/api/admin/settlement-batches/{id}/lines/{lineId}/paid",
            "/api/ui/admin/settlement-batches/{id}/lines/{lineId}/paid"})
    SettlementBatches.BatchDetail paid(@PathVariable UUID id, @PathVariable UUID lineId,
                                       @Valid @RequestBody PaidRequest req, Principal who) {
        return batches.markPaid(id, lineId, req.reference(), req.paidOn(), who.getName());
    }

    @PostMapping({"/api/admin/settlement-batches/{id}/lines/{lineId}/failed",
            "/api/ui/admin/settlement-batches/{id}/lines/{lineId}/failed"})
    SettlementBatches.BatchDetail failed(@PathVariable UUID id, @PathVariable UUID lineId,
                                         @Valid @RequestBody FailedRequest req, Principal who) {
        return batches.markFailed(id, lineId, req.reason(), who.getName());
    }
}
