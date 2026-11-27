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

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.CardDisputes;
import com.mobilemoney.gateway.accounting.CardWriteOffs;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.provider.card.flutterwave.FlutterwaveSync;

/**
 * Card refunds, disputes (chargebacks) and write-offs, recorded by admins (docs/accounting-design.md 10.6). Each
 * path is also served to the web UI under {@code /api/ui/admin/...}.
 */
@RestController
class AdminCardDisputesController {

    private static final int MAX_LIST = 500;

    /** {@code sendToProcessor}: ask the processor to refund (default); false records one made on its dashboard. */
    record RefundRequest(@NotNull @Min(1) Long amount, @NotBlank @Size(max = 500) String reason,
                         @Size(max = 128) String processorReference, Boolean sendToProcessor) {}

    /** {@code accept}: concede it at the processor; false contests it (send the evidence on the dashboard). */
    record RespondRequest(@NotNull Boolean accept, @Size(max = 500) String comment) {}

    /** {@code chargebackFee}: omit for the platform's default. */
    record DisputeRequest(@NotNull @Min(1) Long amount, @Min(0) Long chargebackFee,
                          @NotBlank @Size(max = 500) String reason, @Size(max = 128) String processorReference,
                          LocalDate respondBy) {}

    record ResolveRequest(@NotNull CardDisputes.DisputeStatus outcome, @Size(max = 500) String note) {}

    record WriteOffRequest(@NotNull @Min(1) Long amount, @NotBlank @Size(max = 500) String reason) {}

    record DisputeList(List<CardDisputes.Dispute> items) {}

    record WriteOffList(List<CardWriteOffs.WriteOff> items) {}

    private final CardDisputes disputes;
    private final CardWriteOffs writeOffs;
    private final MerchantService merchants;
    private final ObjectProvider<FlutterwaveSync> flutterwave;

    AdminCardDisputesController(CardDisputes disputes, CardWriteOffs writeOffs, MerchantService merchants,
                                ObjectProvider<FlutterwaveSync> flutterwave) {
        this.flutterwave = flutterwave;
        this.disputes = disputes;
        this.writeOffs = writeOffs;
        this.merchants = merchants;
    }

    /** A card payment's refunds and disputes, and what is left to refund or dispute. */
    @GetMapping({"/api/admin/payments/{id}/card-adjustments", "/api/ui/admin/payments/{id}/card-adjustments"})
    CardDisputes.PaymentAdjustments adjustments(@PathVariable UUID id) {
        return disputes.forPayment(id);
    }

    /** Records a refund made at Flutterwave. */
    @PostMapping({"/api/admin/payments/{id}/refunds", "/api/ui/admin/payments/{id}/refunds"})
    @ResponseStatus(HttpStatus.CREATED)
    CardDisputes.Refund refund(@PathVariable UUID id, @Valid @RequestBody RefundRequest req, Principal who) {
        return disputes.refund(id, req.amount(), req.reason(), req.processorReference(),
                req.sendToProcessor() == null || req.sendToProcessor(), who.getName());
    }

    /** Records a chargeback Flutterwave reported: the amount leaves the card account at once. */
    @PostMapping({"/api/admin/payments/{id}/disputes", "/api/ui/admin/payments/{id}/disputes"})
    @ResponseStatus(HttpStatus.CREATED)
    CardDisputes.Dispute open(@PathVariable UUID id, @Valid @RequestBody DisputeRequest req, Principal who) {
        return disputes.open(id, req.amount(), req.chargebackFee(), req.reason(), req.processorReference(),
                req.respondBy(), who.getName());
    }

    @GetMapping({"/api/admin/disputes", "/api/ui/admin/disputes"})
    DisputeList list(@RequestParam(required = false) CardDisputes.DisputeStatus status,
                     @RequestParam(required = false) UUID merchantId) {
        return new DisputeList(disputes.disputes(status, merchantId, MAX_LIST));
    }

    @GetMapping({"/api/admin/disputes/{id}", "/api/ui/admin/disputes/{id}"})
    CardDisputes.Dispute get(@PathVariable UUID id) {
        return disputes.disputeById(id);
    }

    /** WON puts the amount back on the card account; LOST and ACCEPTED leave it out. */
    @PostMapping({"/api/admin/disputes/{id}/resolve", "/api/ui/admin/disputes/{id}/resolve"})
    CardDisputes.Dispute resolve(@PathVariable UUID id, @Valid @RequestBody ResolveRequest req, Principal who) {
        return disputes.resolve(id, req.outcome(), req.note(), who.getName());
    }

    /**
     * Answers the chargeback at Flutterwave: accept (the dispute is then ACCEPTED here) or decline (it stays OPEN
     * until Flutterwave decides). 409 without the Flutterwave adapter.
     */
    @PostMapping({"/api/admin/disputes/{id}/respond", "/api/ui/admin/disputes/{id}/respond"})
    CardDisputes.Dispute respond(@PathVariable UUID id, @Valid @RequestBody RespondRequest req, Principal who) {
        FlutterwaveSync sync = flutterwave.getIfAvailable();
        if (sync == null) {
            throw new ApiException(ErrorCode.CONFLICT, "Flutterwave is not enabled on this gateway");
        }
        return sync.respond(id, req.accept(), req.comment(), who.getName());
    }

    @GetMapping({"/api/admin/merchants/{id}/card-write-offs", "/api/ui/admin/merchants/{id}/card-write-offs"})
    WriteOffList writeOffs(@PathVariable UUID id) {
        merchants.get(id);
        return new WriteOffList(writeOffs.forMerchant(id));
    }

    /** Asks to write off what the card account owes; another admin approves. */
    @PostMapping({"/api/admin/merchants/{id}/card-write-offs", "/api/ui/admin/merchants/{id}/card-write-offs"})
    @ResponseStatus(HttpStatus.CREATED)
    CardWriteOffs.WriteOff requestWriteOff(@PathVariable UUID id, @Valid @RequestBody WriteOffRequest req,
                                           Principal who) {
        merchants.get(id);
        return writeOffs.request(id, req.amount(), req.reason(), who.getName());
    }

    @PostMapping({"/api/admin/card-write-offs/{id}/approve", "/api/ui/admin/card-write-offs/{id}/approve"})
    CardWriteOffs.WriteOff approve(@PathVariable UUID id, Principal who) {
        return writeOffs.approve(id, who.getName());
    }

    @PostMapping({"/api/admin/card-write-offs/{id}/reject", "/api/ui/admin/card-write-offs/{id}/reject"})
    CardWriteOffs.WriteOff reject(@PathVariable UUID id, Principal who) {
        return writeOffs.reject(id, who.getName());
    }
}
