package com.mobilemoney.gateway.accounting.fineract;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

    /** The merchant the account is for. {@code phone} (256XXXXXXXXX) and {@code email} may be null. */
    public record Holder(UUID id, String name, String phone, String email) {}

    public record Opened(long clientId, long accountId, String accountNo) {}

    /** The gateway cannot use or fix the account (for example closed), or cannot open it as things are; a person must look. */
    public static class AccountUnusable extends RuntimeException {
        AccountUnusable(String message) {
            super(message);
        }
    }

    private final FineractClient fineract;

    public FineractAccountOpener(FineractClient fineract) {
        this.fineract = fineract;
    }

    public Opened open(Holder merchant, SavingsProduct product, FineractCatalog catalog, LocalDate today) {
        UUID merchantId = merchant.id();
        long clientId = findClient(merchantId).orElseGet(() -> createClient(merchant, catalog, today));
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

    private long createClient(Holder merchant, FineractCatalog catalog, LocalDate today) {
        String name = merchant.name();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("officeId", catalog.headOfficeId());
        body.put("legalFormId", LEGAL_FORM_ENTITY);
        body.put("fullname", name.length() <= MAX_CLIENT_NAME ? name
                : name.substring(0, MAX_CLIENT_NAME));
        body.put("externalId", merchant.id().toString());
        body.put("active", true);
        body.put("activationDate", FineractClient.date(today));
        body.put("dateFormat", FineractClient.DATE_FORMAT);
        body.put("locale", FineractClient.LOCALE);
        List<Map<String, Object>> contacts = requiredContacts(merchant);
        if (!contacts.isEmpty()) {
            body.put("contacts", contacts);
        }
        long id = fineract.post("/clients", body).path("clientId").asLong();
        log.info("Fineract: created client {} for merchant {}", id, merchant.id());
        return id;
    }

    /**
     * The contacts this Fineract demands of every client. Micropay's Fineract has contact types, some mandatory
     * (mobile and email unless changed there), and does not count {@code mobileNo}. Standard Fineract has none and
     * answers 404; its clients are created without contacts.
     */
    private List<Map<String, Object>> requiredContacts(Holder merchant) {
        List<Map<String, Object>> contacts = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (JsonNode type : contactTypes()) {
            if (!type.path("mandatory").asBoolean(false) || !"ACTIVE".equals(type.path("status").asString(""))) {
                continue;
            }
            String code = type.path("typeCode").asString("");
            String value = switch (code) {
                case "MOBILE" -> merchant.phone();
                case "EMAIL" -> merchant.email();
                default -> throw new AccountUnusable("Fineract requires a \"" + type.path("typeName").asString(code)
                        + "\" contact for every client, which the gateway does not have. Make that contact type "
                        + "optional in Fineract, then retry");
            };
            if (value == null || value.isBlank()) {
                missing.add(code.equals("MOBILE") ? "phone number" : "email address");
            } else {
                contacts.add(Map.of("contactTypeId", type.path("id").asLong(), "contactValue", value,
                        "primary", true));
            }
        }
        if (!missing.isEmpty()) {
            throw new AccountUnusable("Add the merchant's " + String.join(" and ", missing) + ", then retry. "
                    + "Fineract requires it for every client");
        }
        return contacts;
    }

    private Iterable<JsonNode> contactTypes() {
        try {
            return find("/contacttypes").<Iterable<JsonNode>>map(types -> types).orElse(List.of());
        } catch (FineractException e) {
            if (e.status() == 403) {
                throw new AccountUnusable("The gateway's Fineract user may not read contact types. Give it the "
                        + "permission READ_CONTACTTYPE in Fineract, then retry");
            }
            throw e;
        }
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
