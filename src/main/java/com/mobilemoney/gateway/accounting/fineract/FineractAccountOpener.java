package com.mobilemoney.gateway.accounting.fineract;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;

/**
 * Opens a merchant's account in Fineract, step by step, each step safe to repeat: the merchant's client
 * ({@code externalId} = merchant id) is found or created, then the savings account ({@code externalId} =
 * {@code settle-<id>} or {@code bill-<id>}) is found or created, approved and activated. A retry after any
 * failure picks up where the last attempt stopped.
 */
public class FineractAccountOpener {

    private static final Logger log = LoggerFactory.getLogger(FineractAccountOpener.class);

    /** Fineract legal form for a company or organisation (as opposed to a person). */
    private static final int LEGAL_FORM_ENTITY = 2;
    private static final int MAX_CLIENT_NAME = 100;

    /** Savings account status ids. */
    private static final int SUBMITTED = 100;
    private static final int APPROVED = 200;
    private static final int ACTIVE = 300;

    public record Opened(long clientId, long accountId, String accountNo) {}

    /** The account exists in a state the gateway cannot use or fix (for example closed); a person must look. */
    public static class AccountUnusable extends RuntimeException {
        AccountUnusable(String message) {
            super(message);
        }
    }

    private final FineractClient fineract;

    public FineractAccountOpener(FineractClient fineract) {
        this.fineract = fineract;
    }

    public Opened open(UUID merchantId, String merchantName, SavingsProduct product, FineractCatalog catalog,
                       LocalDate today) {
        long clientId = findClient(merchantId).orElseGet(() -> createClient(merchantId, merchantName, catalog, today));
        String externalId = product.accountExternalId(merchantId);
        JsonNode account = findAccount(externalId).orElseGet(() -> {
            createAccount(clientId, product, catalog, externalId, today);
            return findAccount(externalId).orElseThrow(
                    () -> new AccountUnusable("Savings account " + externalId + " not found after creating it"));
        });
        long accountId = account.path("id").asLong();
        if (account.path("clientId").asLong() != clientId) {
            throw new AccountUnusable("Savings account " + externalId + " belongs to client "
                    + account.path("clientId").asLong() + ", not the merchant's client " + clientId);
        }
        int status = account.path("status").path("id").asInt();
        if (status == SUBMITTED) {
            command(accountId, "approve", "approvedOnDate", today);
            status = APPROVED;
        }
        if (status == APPROVED) {
            command(accountId, "activate", "activatedOnDate", today);
            status = ACTIVE;
        }
        if (status != ACTIVE) {
            throw new AccountUnusable("Savings account " + externalId + " is "
                    + account.path("status").path("value").asString("in status " + status) + ", not active");
        }
        return new Opened(clientId, accountId, account.path("accountNo").asString());
    }

    private Optional<Long> findClient(UUID merchantId) {
        return find("/clients/external-id/" + merchantId).map(c -> c.path("id").asLong());
    }

    private long createClient(UUID merchantId, String merchantName, FineractCatalog catalog, LocalDate today) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("officeId", catalog.headOfficeId());
        body.put("legalFormId", LEGAL_FORM_ENTITY);
        body.put("fullname", merchantName.length() <= MAX_CLIENT_NAME ? merchantName
                : merchantName.substring(0, MAX_CLIENT_NAME));
        body.put("externalId", merchantId.toString());
        body.put("active", true);
        body.put("activationDate", FineractClient.date(today));
        body.put("dateFormat", FineractClient.DATE_FORMAT);
        body.put("locale", FineractClient.LOCALE);
        long id = fineract.post("/clients", body).path("clientId").asLong();
        log.info("Fineract: created client {} for merchant {}", id, merchantId);
        return id;
    }

    private Optional<JsonNode> findAccount(String externalId) {
        return find("/savingsaccounts/external-id/" + externalId);
    }

    private void createAccount(long clientId, SavingsProduct product, FineractCatalog catalog, String externalId,
                               LocalDate today) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clientId", clientId);
        body.put("productId", catalog.product(product));
        body.put("externalId", externalId);
        body.put("submittedOnDate", FineractClient.date(today));
        body.put("dateFormat", FineractClient.DATE_FORMAT);
        body.put("locale", FineractClient.LOCALE);
        fineract.post("/savingsaccounts", body);
        log.info("Fineract: created {} account {}", product, externalId);
    }

    private void command(long accountId, String command, String dateField, LocalDate today) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(dateField, FineractClient.date(today));
        body.put("dateFormat", FineractClient.DATE_FORMAT);
        body.put("locale", FineractClient.LOCALE);
        fineract.post("/savingsaccounts/" + accountId + "?command=" + command, body);
    }

    private Optional<JsonNode> find(String path) {
        try {
            return Optional.of(fineract.get(path));
        } catch (FineractException e) {
            if (e.status() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }
}
