package com.mobilemoney.gateway.admin.api;

import java.security.Principal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.CardSettlements;
import com.mobilemoney.gateway.accounting.JournalPostings;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Flutterwave's settlements to our bank, recorded from its settlement report (docs/accounting-design.md 10.9), and
 * the GL journal entries the gateway sends to Fineract for them. Also served to the web UI under
 * {@code /api/ui/admin/...}.
 */
@RestController
class AdminCardSettlementsController {

    private static final int MAX_LIST = 500;

    record LineRequest(@NotBlank @Size(max = 128) String reference, @Size(max = 128) String processorTransactionId,
                       @NotNull @Min(1) Long amount, @NotNull @Min(0) Long fee) {}

    /**
     * One settlement as Flutterwave reports it: the payments it paid ({@code lines}, each with Flutterwave's fee),
     * what else it deducted, and the net that reached the bank. {@code unsettledBalance}: what it said it still
     * held for us afterwards, if known.
     */
    record SettlementRequest(@NotBlank @Size(max = 128) String processorSettlementId, @NotNull LocalDate settledOn,
                             @NotEmpty List<@Valid LineRequest> lines, @Min(0) Long chargebackFees,
                             @Min(0) Long refunds, @Min(0) Long chargebacks, @NotNull @Min(0) Long net,
                             @Size(max = 128) String bankReference, @Min(0) Long unsettledBalance) {}

    record SettlementList(List<CardSettlements.Settlement> items) {}

    record JournalList(List<JournalPostings.Posting> items) {}

    private final CardSettlements settlements;
    private final JournalPostings journals;

    AdminCardSettlementsController(CardSettlements settlements, JournalPostings journals) {
        this.settlements = settlements;
        this.journals = journals;
    }

    @PostMapping({"/api/admin/card-settlements", "/api/ui/admin/card-settlements"})
    @ResponseStatus(HttpStatus.CREATED)
    CardSettlements.Settlement record(@Valid @RequestBody SettlementRequest req, Principal who) {
        return settlements.record(ProviderCode.FLUTTERWAVE, new CardSettlements.NewSettlement(
                req.processorSettlementId(), req.settledOn(), "UGX",
                req.lines().stream().map(l -> new CardSettlements.NewLine(l.reference(), l.processorTransactionId(),
                        l.amount(), l.fee())).toList(),
                zero(req.chargebackFees()), zero(req.refunds()), zero(req.chargebacks()), req.net(),
                req.bankReference(), req.unsettledBalance()), who.getName());
    }

    @GetMapping({"/api/admin/card-settlements", "/api/ui/admin/card-settlements"})
    SettlementList list() {
        return new SettlementList(settlements.list(MAX_LIST));
    }

    /** With its lines and the payment each one matched (null: none). */
    @GetMapping({"/api/admin/card-settlements/{id}", "/api/ui/admin/card-settlements/{id}"})
    CardSettlements.Settlement get(@PathVariable UUID id) {
        return settlements.byId(id);
    }

    @GetMapping({"/api/admin/journal-postings", "/api/ui/admin/journal-postings"})
    JournalList journalPostings(@RequestParam(required = false) JournalPostings.Status status) {
        return new JournalList(journals.list(status, MAX_LIST));
    }

    /** Puts a DEAD journal entry back in the queue. 409 when it is not DEAD. */
    @PostMapping({"/api/admin/journal-postings/{id}/retry", "/api/ui/admin/journal-postings/{id}/retry"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void retry(@PathVariable long id) {
        if (!journals.retryDead(id)) {
            throw new ApiException(ErrorCode.CONFLICT, "Only a DEAD journal entry can be retried");
        }
    }

    private static long zero(Long v) {
        return v == null ? 0 : v;
    }
}
