package com.mobilemoney.gateway.accounting.fineract;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;

import com.mobilemoney.gateway.accounting.fineract.FineractConnectionCheck.Check;
import com.mobilemoney.gateway.accounting.fineract.FineractConnectionCheck.Item;
import com.mobilemoney.gateway.accounting.fineract.FineractConnectionCheck.Status;

/**
 * The parts of the connection test about how Fineract is configured rather than whether it answers: does the user
 * have the permissions the gateway's calls need, does maker-checker hold any of those calls for a second approver,
 * and are settings of Micropay's Fineract on that refuse what the gateway sends.
 *
 * <p>Reads only, and never FAILs: all of it can be put right in Fineract after the connection is saved. What cannot be
 * read is a warning too, so that "OK" always means it was looked at.
 */
final class FineractReadiness {

    /** Permissions of the calls that change something. These are the ones maker-checker can hold. */
    static final List<String> WRITES = List.of("CREATE_CLIENT", "ACTIVATE_CLIENT", "CREATE_SAVINGSACCOUNT",
            "APPROVE_SAVINGSACCOUNT", "ACTIVATE_SAVINGSACCOUNT", "DEPOSIT_SAVINGSACCOUNT",
            "WITHDRAWAL_SAVINGSACCOUNT", "CREATE_SAVINGSACCOUNTCHARGE", "PAY_SAVINGSACCOUNTCHARGE",
            "CREATE_JOURNALENTRY", "CREATE_SAVINGSPRODUCT", "UPDATE_SAVINGSPRODUCT", "CREATE_PAYMENTTYPE",
            "CREATE_CHARGE", "UPDATE_CURRENCY");
    static final List<String> READS = List.of("READ_OFFICE", "READ_CURRENCY", "READ_GLACCOUNT", "READ_PAYMENTTYPE",
            "READ_CHARGE", "READ_SAVINGSPRODUCT", "READ_CLIENT", "READ_SAVINGSACCOUNT", "READ_JOURNALENTRY");
    /** Only in Micropay's Fineract: creating an active client also counts as submitting it. */
    static final String SUBMIT_CLIENT = "SUBMIT_CLIENT";
    static final String READ_CONTACT_TYPE = "READ_CONTACTTYPE";

    private static final String MAKER_CHECKER = "maker-checker";
    private static final String STRUCTURED_GL_CODES = "enforce-structured-gl-codes";
    private static final int OUR_GL_CODE_LENGTH = 4;
    /** Settings of Micropay's Fineract that refuse what the gateway sends while they are on, and what stops then. */
    static final Map<String, String> BLOCKING_SETTINGS = blockingSettings();

    private final FineractClient client;
    private final FineractConnection connection;

    FineractReadiness(FineractClient client, FineractConnection connection) {
        this.client = client;
        this.connection = connection;
    }

    List<Check> run() {
        // One read each, shared by the checks; null when the user may not read it or it failed.
        JsonNode makerCheckerable = read("/permissions?makerCheckerable=true");
        Map<String, Boolean> settings = settings(read("/configurations"));
        return List.of(permissions(makerCheckerable), approvals(makerCheckerable, settings), settings(settings));
    }

    /**
     * Whether Fineract wants a second sign-in step from the user. It then refuses every request with a bare 403, as
     * if a permission were missing, and only this answer says why.
     */
    boolean wantsSecondSignInStep() {
        try {
            return signIn().path("isTwoFactorAuthenticationRequired").asBoolean(false);
        } catch (FineractException e) {
            return false;
        }
    }

    private JsonNode signIn() {
        return client.post("/authentication", Map.of("username", connection.username(),
                "password", connection.password() == null ? "" : connection.password()));
    }

    private Check permissions(JsonNode makerCheckerable) {
        JsonNode user;
        try {
            user = signIn();
        } catch (FineractException e) {
            return warn(Item.PERMISSIONS, "Couldn't read what the user may do: " + e.getMessage());
        }
        Set<String> has = new HashSet<>();
        for (JsonNode p : user.path("permissions")) {
            has.add(p.asString());
        }
        if (has.isEmpty()) {
            return warn(Item.PERMISSIONS, "Fineract didn't say what the user may do.");
        }
        List<String> missing = new ArrayList<>();
        for (String p : needed(makerCheckerable)) {
            if (!allows(has, p)) {
                missing.add(p);
            }
        }
        return missing.isEmpty()
                ? new Check(Item.PERMISSIONS, Status.OK, "The user has the permissions the gateway needs")
                : warn(Item.PERMISSIONS, "The user lacks permissions the gateway needs: " + String.join(", ", missing)
                + ". Add them to the user's role in Fineract.");
    }

    /** What this server's Fineract asks for: Micropay's has permissions the standard one doesn't know. */
    private static List<String> needed(JsonNode makerCheckerable) {
        boolean micropay = codes(makerCheckerable, false).contains(SUBMIT_CLIENT);
        return Stream.of(READS, WRITES, micropay ? List.of(READ_CONTACT_TYPE, SUBMIT_CLIENT) : List.<String>of())
                .flatMap(List::stream).toList();
    }

    private static boolean allows(Set<String> has, String permission) {
        return has.contains(permission) || has.contains("ALL_FUNCTIONS")
                || has.contains(permission.startsWith("READ_") ? "ALL_FUNCTIONS_READ" : "ALL_FUNCTIONS_WRITE");
    }

    private static Check approvals(JsonNode makerCheckerable, Map<String, Boolean> settings) {
        Boolean on = settings == null ? null : settings.getOrDefault(MAKER_CHECKER, false);
        if (Boolean.FALSE.equals(on)) {
            return new Check(Item.APPROVALS, Status.OK, "Fineract holds nothing for a second approver");
        }
        if (on == null || makerCheckerable == null) {
            return warn(Item.APPROVALS, "Couldn't check whether Fineract holds the gateway's requests for a second "
                    + "approver. Give the user READ_CONFIGURATION and READ_PERMISSION to check it.");
        }
        Set<String> held = codes(makerCheckerable, true);
        String ours = Stream.concat(WRITES.stream(), Stream.of(SUBMIT_CLIENT)).filter(held::contains)
                .collect(Collectors.joining(", "));
        return ours.isEmpty()
                ? new Check(Item.APPROVALS, Status.OK, "Maker-checker is on, but not for what the gateway does")
                : warn(Item.APPROVALS, "Fineract holds these for a second approver, so merchant accounts don't open or "
                + "bookings fail: " + ours + ". Turn maker-checker off for them in Fineract.");
    }

    private static Check settings(Map<String, Boolean> settings) {
        if (settings == null) {
            return warn(Item.SETTINGS, "Couldn't check Fineract's settings. Give the user READ_CONFIGURATION to check "
                    + "them.");
        }
        String on = BLOCKING_SETTINGS.entrySet().stream().filter(s -> settings.getOrDefault(s.getKey(), false))
                .map(s -> s.getKey() + " (" + s.getValue() + ")").collect(Collectors.joining("; "));
        return on.isEmpty() ? new Check(Item.SETTINGS, Status.OK, "No setting in Fineract gets in the gateway's way")
                : warn(Item.SETTINGS, "Settings are on in Fineract that the gateway can't work with: " + on + ".");
    }

    private JsonNode read(String path) {
        try {
            return client.get(path);
        } catch (FineractException e) {
            return null;
        }
    }

    /**
     * The settings by name and whether each is on, or null when they could not be read. Structured ledger codes count
     * as off when they have the length of ours: then they allow ours.
     */
    private static Map<String, Boolean> settings(JsonNode configurations) {
        if (configurations == null || !configurations.path("globalConfiguration").isArray()) {
            return null;
        }
        Map<String, Boolean> out = new LinkedHashMap<>();
        boolean ourLength = false;
        for (JsonNode s : configurations.path("globalConfiguration")) {
            String name = s.path("name").asString("");
            out.put(name, s.path("enabled").asBoolean(false));
            if (name.equals("structured-gl-code-length") && s.path("value").asInt(0) == OUR_GL_CODE_LENGTH) {
                ourLength = true;
            }
        }
        if (ourLength) {
            out.put(STRUCTURED_GL_CODES, false);
        }
        return out;
    }

    private static Set<String> codes(JsonNode permissions, boolean selectedOnly) {
        Set<String> out = new HashSet<>();
        if (permissions != null) {
            for (JsonNode p : permissions) {
                if (!selectedOnly || p.path("selected").asBoolean(false)) {
                    out.add(p.path("code").asString(""));
                }
            }
        }
        return out;
    }

    private static Check warn(Item item, String message) {
        return new Check(item, Status.WARN, message);
    }

    private static Map<String, String> blockingSettings() {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("require-prohibited-industry-approval", "merchant accounts can't be opened: the gateway sends no "
                + "sub-industry");
        s.put("enable-require-department-on-manual-journal-pl-lines", "provider charges can't be booked: the gateway "
                + "sends no department");
        s.put(STRUCTURED_GL_CODES, "the gateway's 4-digit ledger accounts can't be created or changed "
                + "unless structured-gl-code-length is 4");
        return s;
    }
}
