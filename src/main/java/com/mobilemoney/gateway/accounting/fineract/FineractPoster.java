package com.mobilemoney.gateway.accounting.fineract;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.FineractClient.BatchRequest;
import com.mobilemoney.gateway.accounting.fineract.FineractClient.BatchResponse;

/**
 * Books one financial event on a merchant's savings account as a single Fineract batch, all or nothing:
 * an optional deposit (money collected for the merchant), then the fee and the VAT on it as paid charges.
 *
 * <p>Repeating a booking is safe, as verified against Fineract 1.16.1: the deposit carries the booking key as its
 * {@code externalId}, which Fineract refuses to use twice (the whole batch then rolls back and the existing
 * deposit is looked up instead), and every request carries its own {@code Idempotency-Key}, which makes Fineract
 * answer a repeat of a fee-only booking from its cache.
 */
public class FineractPoster {

    private static final Logger log = LoggerFactory.getLogger(FineractPoster.class);
    /** Fineract's unique constraint on savings transaction external ids. */
    private static final String DUPLICATE_EXTERNAL_ID = "uk_m_sat_external_id";
    /**
     * What Fineract answers when maker-checker holds a request of a batch (seen on Micropay's Fineract 1.17): not
     * that it is held, but a lock conflict, or a broken reference when the held request is one a later request
     * refers to. The batch rolls back with the held request in it, so there is nothing to approve. A real lock
     * conflict looks the same, so these are retried as any refusal is, and the message names both causes.
     */
    private static final List<String> MAYBE_HELD = List.of("error.msg.platform.service.lock.conflict",
            "error.msg.invalid.json.path");

    /**
     * What to book. {@code deposit} 0 books fees only; {@code channel} is then unused. With {@code withdrawal} the
     * {@code deposit} amount is taken out instead (a payout). Amounts are whole UGX.
     */
    public record Booking(String key, long accountId, long deposit, PaymentChannel channel, String receiptNumber,
                          FeeCharge feeCharge, long fee, long vat, LocalDate date, boolean withdrawal) {
        public Booking(String key, long accountId, long deposit, PaymentChannel channel, String receiptNumber,
                       FeeCharge feeCharge, long fee, long vat, LocalDate date) {
            this(key, accountId, deposit, channel, receiptNumber, feeCharge, fee, vat, date, false);
        }
    }

    /**
     * The Fineract transactions a booking made. {@code transactionId}: the deposit or withdrawal, or the last fee
     * payment of a fee-only booking. {@code feeTransactionId} and {@code vatTransactionId}: the charge payments; null
     * when there was none, or when Fineract did not say (an earlier attempt booked it and its answer was lost).
     */
    public record Posted(Long transactionId, Long feeTransactionId, Long vatTransactionId) {}

    static final int MAX_KEY = 42;
    private static final String TURN_OFF = "Turn maker-checker off in Fineract for savings deposits, withdrawals and "
            + "charges, then retry";

    private final FineractClient fineract;

    public FineractPoster(FineractClient fineract) {
        this.fineract = fineract;
    }

    /**
     * Books it. Returns the Fineract transactions it made, all null when there was nothing to book. Throws
     * {@link FineractException} when Fineract refuses or cannot be reached ({@link FineractException#retryable()} says
     * which).
     */
    public Posted post(Booking b, FineractCatalog catalog) {
        if (b.key().length() > (b.withdrawal() ? MAX_KEY - 3 : MAX_KEY)) {
            // Fineract stores an Idempotency-Key (key + ":deposit" etc.) in 50 characters.
            throw new IllegalArgumentException("Booking key longer than " + MAX_KEY + " characters: " + b.key());
        }
        List<BatchRequest> requests = new ArrayList<>();
        String account = "savingsaccounts/" + b.accountId();
        String date = FineractClient.date(b.date());
        Integer depositRequest = null;
        if (b.deposit() > 0) {
            Map<String, Object> body = dated(date, "transactionDate");
            body.put("transactionAmount", b.deposit());
            body.put("paymentTypeId", catalog.paymentType(b.channel()));
            body.put("externalId", b.key());
            if (b.receiptNumber() != null) {
                body.put("receiptNumber", b.receiptNumber());
            }
            depositRequest = requests.size() + 1;
            String command = b.withdrawal() ? "withdrawal" : "deposit";
            requests.add(new BatchRequest(depositRequest, null, "POST", account + "/transactions?command=" + command,
                    body, b.key() + ":" + command));
        }
        Integer feeRequest = addCharge(requests, account, catalog.charge(b.feeCharge()), b.fee(), date,
                b.key() + ":fee");
        Integer vatRequest = addCharge(requests, account, catalog.charge(FeeCharge.VAT_ON_FEES), b.vat(), date,
                b.key() + ":vat");
        if (requests.isEmpty()) {
            return new Posted(null, null, null);
        }

        List<BatchResponse> responses = fineract.batch(requests);
        for (BatchResponse r : responses) {
            if (r.ok()) {
                if (FineractClient.held(r.body())) {
                    throw FineractException.held("Fineract is holding booking " + b.key() + " for a second approver. "
                            + TURN_OFF, r.status(), r.body().toString());
                }
                continue;
            }
            String message = FineractClient.errorMessage(r.body());
            if (r.body() != null && MAYBE_HELD.contains(r.body().path("userMessageGlobalisationCode").asString(""))) {
                message = message.replaceAll("\\.$", "") + ". If this repeats, Fineract is probably holding bookings "
                        + "for a second approver, which can't be approved there. " + TURN_OFF;
            }
            if (depositRequest != null && r.body() != null && r.body().toString().contains(DUPLICATE_EXTERNAL_ID)) {
                // Booked by an earlier attempt whose response was lost; the batch rolled back, nothing doubled.
                JsonNode existing = fineract.get("/" + account + "/transactions/external-id/" + b.key());
                log.info("Fineract: {} was already booked (transaction {})", b.key(), existing.path("id").asLong());
                return new Posted(existing.path("id").asLong(), null, null);
            }
            throw new FineractException("Fineract refused booking " + b.key() + " (request " + r.requestId() + "): "
                    + message, r.status(), r.body() == null ? "" : r.body().toString());
        }
        if (responses.size() < requests.size()) {
            throw new FineractException("Fineract answered " + responses.size() + " of " + requests.size()
                    + " requests for booking " + b.key(), 500, "");
        }
        Long fee = chargeTransaction(responses, feeRequest);
        Long vat = chargeTransaction(responses, vatRequest);
        if (depositRequest != null) {
            return new Posted(responseFor(responses, depositRequest).path("resourceId").asLong(), fee, vat);
        }
        return new Posted(vatRequest != null ? vat : fee, fee, vat);
    }

    /**
     * Adds a charge of {@code amount} and pays it at once (two requests, the second referring to the first). Returns
     * the id of the paying request, or null when there is nothing to charge.
     */
    private static Integer addCharge(List<BatchRequest> requests, String account, long chargeId, long amount,
                                     String date, String key) {
        if (amount <= 0) {
            return null;
        }
        Map<String, Object> add = dated(date, "dueDate");
        add.put("chargeId", chargeId);
        add.put("amount", amount);
        int addId = requests.size() + 1;
        requests.add(new BatchRequest(addId, null, "POST", account + "/charges", add, key + "-add"));
        Map<String, Object> pay = dated(date, "dueDate");
        pay.put("amount", amount);
        requests.add(new BatchRequest(addId + 1, addId, "POST", account + "/charges/$.resourceId?command=paycharge",
                pay, key + "-pay"));
        return addId + 1;
    }

    /** The savings transaction a charge payment made, or null if there was none or Fineract did not name it. */
    private static Long chargeTransaction(List<BatchResponse> responses, Integer payRequest) {
        if (payRequest == null) {
            return null;
        }
        String id = responseFor(responses, payRequest).path("transactionId").asString("");
        return id.isBlank() ? null : Long.valueOf(id);
    }

    private static Map<String, Object> dated(String date, String field) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(field, date);
        body.put("dateFormat", FineractClient.DATE_FORMAT);
        body.put("locale", FineractClient.LOCALE);
        return body;
    }

    private static JsonNode responseFor(List<BatchResponse> responses, int requestId) {
        for (BatchResponse r : responses) {
            if (r.requestId() == requestId && r.body() != null) {
                return r.body();
            }
        }
        throw new FineractException("Fineract sent no response for request " + requestId, 500, "");
    }
}
