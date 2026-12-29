package com.mobilemoney.gateway.accounting.fineract;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.FeeCharge;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.GlAccount;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;

/**
 * Makes Fineract match {@link AccountingSetup}: checks the GL accounts, enables UGX, then finds or creates each
 * payment type, charge and savings product, and returns their ids. GL accounts are the accountant's to create: while
 * a required one is missing or of the wrong type, the run changes nothing and fails with {@link ChartNotReady}. Only with
 * {@code gateway.fineract.create-gl-accounts} (local development) are missing ones created.
 *
 * <p>Safe to run any number of times and from several gateway instances: items are matched by GL code or exact
 * name, and only missing ones are created. An existing product
 * also gets the payment channel and charge mappings it is missing (a new payment type, such as "Card release" on
 * the settlement product): adding a mapping changes nothing already booked.
 *
 * <p>An existing item that contradicts the declaration (a GL code with another account type, a charge for loans,
 * a product in another currency or without cash accounting) is not changed: the run fails with
 * {@link SetupConflict} so a person can decide, since rewriting live accounting configuration is not safe to
 * automate.
 */
public class FineractBootstrap {

    private static final Logger log = LoggerFactory.getLogger(FineractBootstrap.class);

    /** Fineract ids for enum-valued fields. */
    private static final int CHARGE_APPLIES_TO_SAVINGS = 2;
    private static final int CHARGE_TIME_SPECIFIED_DUE_DATE = 2;
    private static final int CHARGE_CALCULATION_FLAT = 1;
    private static final int ACCOUNTING_RULE_CASH = 2;
    private static final int GL_USAGE_DETAIL = 1;

    /** Existing Fineract configuration that contradicts {@link AccountingSetup}. */
    public static class SetupConflict extends RuntimeException {
        SetupConflict(String message) {
            super(message);
        }
    }

    /** Required GL accounts are missing or of the wrong type. Nothing was changed. */
    public static class ChartNotReady extends SetupConflict {
        ChartNotReady(String message) {
            super(message);
        }
    }

    private final FineractClient fineract;
    private final boolean createGlAccounts;

    public FineractBootstrap(FineractClient fineract, boolean createGlAccounts) {
        this.fineract = fineract;
        this.createGlAccounts = createGlAccounts;
    }

    public FineractCatalog run() {
        long headOffice = headOffice();
        // First, so that an incomplete chart leaves Fineract as it was.
        ChartOfAccounts chart = requireChart();
        ensureCurrency();
        Map<GlAccount, Long> gl = glAccounts(chart);
        Map<PaymentChannel, Long> paymentTypes = ensurePaymentTypes();
        Map<FeeCharge, Long> charges = ensureCharges();
        Map<SavingsProduct, Long> products = ensureProducts(gl, paymentTypes, charges);
        return new FineractCatalog(headOffice, gl, paymentTypes, charges, products);
    }

    /** Merchants are clients of the head office (the root of the office hierarchy). */
    private long headOffice() {
        for (JsonNode o : fineract.get("/offices")) {
            if (".".equals(o.path("hierarchy").asString())) {
                return o.path("id").asLong();
            }
        }
        throw new SetupConflict("Fineract has no head office (an office with hierarchy \".\")");
    }

    private void ensureCurrency() {
        JsonNode res = fineract.get("/currencies");
        Set<String> selected = new LinkedHashSet<>();
        for (JsonNode c : res.path("selectedCurrencyOptions")) {
            selected.add(c.path("code").asString());
        }
        if (selected.add(AccountingSetup.CURRENCY)) {
            fineract.put("/currencies", Map.of("currencies", new ArrayList<>(selected)));
            log.info("Fineract: enabled currency {}", AccountingSetup.CURRENCY);
        }
    }

    private ChartOfAccounts requireChart() {
        ChartOfAccounts chart = ChartOfAccounts.compare(fineract.get("/glaccounts"));
        boolean ready = chart.wrongType().isEmpty() && (createGlAccounts || chart.missing().isEmpty());
        if (!ready) {
            throw new ChartNotReady(chart.problem() + " Settings > Fineract lists them. Bookings wait until the "
                    + "accountant has corrected this in Fineract, then continue by themselves.");
        }
        return chart;
    }

    private Map<GlAccount, Long> glAccounts(ChartOfAccounts chart) {
        Map<GlAccount, Long> ids = new EnumMap<>(GlAccount.class);
        for (ChartOfAccounts.Entry e : chart.entries()) {
            if (e.usable()) {
                ids.put(e.account(), e.found().id());
            } else if (e.found() == null && createGlAccounts) {
                ids.put(e.account(), createGlAccount(e.account()));
            }
            // Else optional: requireChart() has refused a required one. It stays out of the catalog.
        }
        return ids;
    }

    private long createGlAccount(GlAccount a) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", a.title);
        body.put("glCode", a.code);
        body.put("type", a.type.id);
        body.put("usage", GL_USAGE_DETAIL);
        body.put("manualEntriesAllowed", true);
        body.put("description", "Created by the mobile money gateway");
        long id = fineract.post("/glaccounts", body).path("resourceId").asLong();
        log.info("Fineract: created GL account {} {}", a.code, a.title);
        return id;
    }

    private Map<PaymentChannel, Long> ensurePaymentTypes() {
        Map<String, Long> byName = new HashMap<>();
        int position = 1;
        for (JsonNode p : fineract.get("/paymenttypes")) {
            byName.put(p.path("name").asString(), p.path("id").asLong());
            position = Math.max(position, p.path("position").asInt() + 1);
        }
        Map<PaymentChannel, Long> ids = new EnumMap<>(PaymentChannel.class);
        for (PaymentChannel c : PaymentChannel.values()) {
            Long id = byName.get(c.title);
            if (id == null) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("name", c.title);
                body.put("description", c.description);
                body.put("isCashPayment", false);
                body.put("position", position++);
                id = fineract.post("/paymenttypes", body).path("resourceId").asLong();
                log.info("Fineract: created payment type {}", c.title);
            }
            ids.put(c, id);
        }
        return ids;
    }

    private Map<FeeCharge, Long> ensureCharges() {
        Map<String, JsonNode> byName = new HashMap<>();
        for (JsonNode c : fineract.get("/charges")) {
            byName.put(c.path("name").asString(), c);
        }
        Map<FeeCharge, Long> ids = new EnumMap<>(FeeCharge.class);
        for (FeeCharge c : FeeCharge.values()) {
            JsonNode existing = byName.get(c.title);
            if (existing != null) {
                int appliesTo = existing.path("chargeAppliesTo").path("id").asInt();
                String currency = existing.path("currency").path("code").asString();
                int time = existing.path("chargeTimeType").path("id").asInt();
                if (appliesTo != CHARGE_APPLIES_TO_SAVINGS || !AccountingSetup.CURRENCY.equals(currency)
                        || time != CHARGE_TIME_SPECIFIED_DUE_DATE) {
                    throw new SetupConflict("Charge '" + c.title + "' exists but is not a " + AccountingSetup.CURRENCY
                            + " savings charge due on a specified date");
                }
                ids.put(c, existing.path("id").asLong());
                continue;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", c.title);
            body.put("currencyCode", AccountingSetup.CURRENCY);
            body.put("chargeAppliesTo", CHARGE_APPLIES_TO_SAVINGS);
            body.put("chargeTimeType", CHARGE_TIME_SPECIFIED_DUE_DATE);
            body.put("chargeCalculationType", CHARGE_CALCULATION_FLAT);
            // Placeholder: the gateway passes the real amount every time it applies the charge.
            body.put("amount", 1);
            body.put("active", true);
            body.put("penalty", false);
            body.put("locale", FineractClient.LOCALE);
            ids.put(c, fineract.post("/charges", body).path("resourceId").asLong());
            log.info("Fineract: created charge {}", c.title);
        }
        return ids;
    }

    private Map<SavingsProduct, Long> ensureProducts(Map<GlAccount, Long> gl, Map<PaymentChannel, Long> paymentTypes,
                                                     Map<FeeCharge, Long> charges) {
        Map<String, JsonNode> byName = new HashMap<>();
        for (JsonNode p : fineract.get("/savingsproducts")) {
            byName.put(p.path("name").asString(), p);
        }
        Map<SavingsProduct, Long> ids = new EnumMap<>(SavingsProduct.class);
        for (SavingsProduct p : SavingsProduct.values()) {
            JsonNode existing = byName.get(p.title);
            if (existing != null) {
                String currency = existing.path("currency").path("code").asString();
                int rule = existing.path("accountingRule").path("id").asInt();
                if (!AccountingSetup.CURRENCY.equals(currency) || rule != ACCOUNTING_RULE_CASH) {
                    throw new SetupConflict("Savings product '" + p.title + "' exists but is not a "
                            + AccountingSetup.CURRENCY + " product with cash-based accounting");
                }
                long id = existing.path("id").asLong();
                addMissingMappings(id, p, gl, paymentTypes, charges);
                ids.put(p, id);
                continue;
            }
            ids.put(p, fineract.post("/savingsproducts", productBody(p, gl, paymentTypes, charges))
                    .path("resourceId").asLong());
            log.info("Fineract: created savings product {}", p.title);
        }
        return ids;
    }

    /**
     * Adds the channel and charge mappings the product is declared with but does not have. A mapping that exists
     * with another GL account is a conflict: it would change where money already moving through it is booked.
     */
    private void addMissingMappings(long productId, SavingsProduct p, Map<GlAccount, Long> gl,
                                    Map<PaymentChannel, Long> paymentTypes, Map<FeeCharge, Long> charges) {
        JsonNode product = fineract.get("/savingsproducts/" + productId);
        Map<String, Object> changes = new LinkedHashMap<>();

        Map<Long, Long> channels = new LinkedHashMap<>();
        for (JsonNode m : product.path("paymentChannelToFundSourceMappings")) {
            channels.put(m.path("paymentType").path("id").asLong(), m.path("fundSourceAccount").path("id").asLong());
        }
        boolean channelsMissing = false;
        for (PaymentChannel c : p.channels()) {
            long type = paymentTypes.get(c);
            long account = gl.get(c.fundSource);
            Long current = channels.get(type);
            if (current == null) {
                channels.put(type, account);
                channelsMissing = true;
                log.info("Fineract: adding payment type {} to savings product {}", c.title, p.title);
            } else if (current != account) {
                throw new SetupConflict("Savings product '" + p.title + "' maps payment type '" + c.title
                        + "' to another GL account than " + c.fundSource.code);
            }
        }
        if (channelsMissing) {
            List<Map<String, Object>> list = new ArrayList<>();
            channels.forEach((type, account) -> list.add(Map.of("paymentTypeId", type, "fundSourceAccountId", account)));
            changes.put("paymentChannelToFundSourceMappings", list);
        }

        Map<Long, Long> fees = new LinkedHashMap<>();
        for (JsonNode m : product.path("feeToIncomeAccountMappings")) {
            fees.put(m.path("charge").path("id").asLong(), m.path("incomeAccount").path("id").asLong());
        }
        boolean feesMissing = false;
        for (Map.Entry<FeeCharge, GlAccount> e : p.chargeAccounts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).toList()) {
            long charge = charges.get(e.getKey());
            long account = gl.get(e.getValue());
            Long current = fees.get(charge);
            if (current == null) {
                fees.put(charge, account);
                feesMissing = true;
                log.info("Fineract: mapping charge {} on savings product {}", e.getKey().title, p.title);
            } else if (current != account) {
                throw new SetupConflict("Savings product '" + p.title + "' maps charge '" + e.getKey().title
                        + "' to another GL account than " + e.getValue().code);
            }
        }
        if (feesMissing) {
            List<Map<String, Object>> list = new ArrayList<>();
            fees.forEach((charge, account) -> list.add(Map.of("chargeId", charge, "incomeAccountId", account)));
            changes.put("feeToIncomeAccountMappings", list);
        }

        if (!changes.isEmpty()) {
            // Fineract replaces a mapping list with the one sent, so each list goes whole: what was there, plus ours.
            fineract.put("/savingsproducts/" + productId, changes);
        }
    }

    static Map<String, Object> productBody(SavingsProduct p, Map<GlAccount, Long> gl,
                                           Map<PaymentChannel, Long> paymentTypes, Map<FeeCharge, Long> charges) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", p.title);
        body.put("shortName", p.shortName);
        body.put("description", p.description);
        body.put("currencyCode", AccountingSetup.CURRENCY);
        body.put("digitsAfterDecimal", 0);
        body.put("inMultiplesOf", 1);
        // No interest. Fineract still requires the interest settings.
        body.put("nominalAnnualInterestRate", 0);
        body.put("interestCompoundingPeriodType", 1);
        body.put("interestPostingPeriodType", 4);
        body.put("interestCalculationType", 1);
        body.put("interestCalculationDaysInYearType", 365);
        body.put("allowOverdraft", p.allowOverdraft);
        if (p.allowOverdraft) {
            body.put("overdraftLimit", p.overdraftLimit);
        }
        body.put("locale", FineractClient.LOCALE);
        body.put("accountingRule", ACCOUNTING_RULE_CASH);
        body.put("savingsReferenceAccountId", gl.get(GlAccount.ACCOUNTING_SUSPENSE));
        body.put("savingsControlAccountId", gl.get(p.control));
        body.put("transfersInSuspenseAccountId", gl.get(GlAccount.TRANSFERS_SUSPENSE));
        body.put("overdraftPortfolioControlId", gl.get(p.overdraftPortfolio));
        body.put("incomeFromFeeAccountId", gl.get(p.feeIncome));
        body.put("incomeFromPenaltyAccountId", gl.get(GlAccount.OTHER_INCOME));
        body.put("incomeFromInterestId", gl.get(GlAccount.OTHER_INCOME));
        body.put("interestOnSavingsAccountId", gl.get(GlAccount.INTEREST_ON_MERCHANT_BALANCES));
        body.put("writeOffAccountId", gl.get(GlAccount.BAD_DEBTS_WRITTEN_OFF));
        List<Map<String, Object>> channels = new ArrayList<>();
        for (PaymentChannel c : p.channels()) {
            channels.add(Map.of("paymentTypeId", paymentTypes.get(c), "fundSourceAccountId", gl.get(c.fundSource)));
        }
        body.put("paymentChannelToFundSourceMappings", channels);
        List<Map<String, Object>> feeMappings = new ArrayList<>();
        p.chargeAccounts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> feeMappings.add(Map.of("chargeId", charges.get(e.getKey()),
                        "incomeAccountId", gl.get(e.getValue()))));
        body.put("feeToIncomeAccountMappings", feeMappings);
        return body;
    }
}
