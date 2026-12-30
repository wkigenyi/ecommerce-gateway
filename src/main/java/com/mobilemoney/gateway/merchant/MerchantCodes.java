package com.mobilemoney.gateway.merchant;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Merchant codes: the unique, permanent, readable names of merchants. Staff need not make them up: one is made from
 * the merchant's name ("Kampala Books (U) Ltd" gives {@code kampala-books}), with a number added when it is taken.
 */
@Component
public class MerchantCodes {

    private static final Pattern VALID = Pattern.compile("^[a-z0-9][a-z0-9-]{2,63}$");
    private static final int MIN_LENGTH = 3;
    /** Longest code made from a name, before any number: shorter than allowed, to stay readable. */
    static final int MAX_FROM_NAME = 40;
    private static final Set<String> LEGAL_ENDINGS = Set.of("ltd", "limited", "plc", "llc", "inc", "smc");
    /** Dropped only in front of a legal ending: "(U) Ltd", "Co. Ltd". */
    private static final Set<String> BEFORE_LEGAL_ENDING = Set.of("u", "co", "company");
    /** For names that give no usable code: merchant-1001, merchant-1002 and so on. */
    private static final String FALLBACK = "merchant";
    private static final int FALLBACK_FROM = 1001;
    private static final int MAX_SIMILAR = 5;
    /** Any fixed number no other advisory lock of the gateway uses. */
    private static final long LOCK = 7_203_114_001L;

    private final JdbcClient jdbc;

    MerchantCodes(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Existing(UUID id, String code, String name) {}

    /** A free code for the name, and merchants that may be the same business. */
    public record Suggestion(String code, List<Existing> similar) {}

    /** {@code code} as it would be stored; {@code takenBy} is null when it is free or not valid. */
    public record Availability(String code, boolean valid, boolean available, Existing takenBy) {}

    /** Not a reservation: the code can be taken until the merchant is saved. */
    public Suggestion suggest(String name) {
        String base = fromName(name);
        List<Existing> similar = jdbc.sql("""
                        select id, code, name from merchants
                        where lower(name) = lower(:name) or code = :base or code ~ :numbered
                        order by created_at limit :max
                        """)
                .param("name", name.trim()).param("base", base == null ? "" : base)
                .param("numbered", base == null ? "^$" : "^" + base + "-[0-9]+$").param("max", MAX_SIMILAR)
                .query(Existing.class).list();
        return new Suggestion(free(base), similar);
    }

    public Availability check(String typed) {
        String code = normalize(typed);
        if (!isValid(code)) {
            return new Availability(code, false, false, null);
        }
        Existing takenBy = jdbc.sql("select id, code, name from merchants where code = :code").param("code", code)
                .query(Existing.class).optional().orElse(null);
        return new Availability(code, true, takenBy == null, takenBy);
    }

    /** A free code for the name. Call {@link #lock} first when saving it. */
    String freeFor(String name) {
        return free(fromName(name));
    }

    /** Lets one merchant at a time be created, until the transaction ends, so a code found free stays free. */
    void lock() {
        jdbc.sql("select count(*) from pg_advisory_xact_lock(:key)").param("key", LOCK).query(Long.class).single();
    }

    private String free(String base) {
        String stem = base == null ? FALLBACK : base;
        Set<String> taken = new HashSet<>(jdbc.sql("select code from merchants where code = :stem or code like :numbered")
                .param("stem", stem).param("numbered", stem + "-%").query(String.class).list());
        if (base != null && !taken.contains(base)) {
            return base;
        }
        int n = base == null ? FALLBACK_FROM : 2;
        while (taken.contains(stem + "-" + n)) {
            n++;
        }
        return stem + "-" + n;
    }

    static String normalize(String typed) {
        return typed == null ? "" : typed.trim().toLowerCase(Locale.ROOT);
    }

    static boolean isValid(String code) {
        return VALID.matcher(code).matches();
    }

    /** The code the name gives, or null when it gives none (too short, or no Latin letters or digits). */
    static String fromName(String name) {
        String plain = Normalizer.normalize(name, Normalizer.Form.NFKD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("['’‘`]", "").replace("&", " and ");
        List<String> words = new ArrayList<>(Arrays.stream(plain.split("[^a-z0-9]+")).filter(w -> !w.isEmpty())
                .toList());
        String whole = join(words);
        boolean legal = false;
        while (words.size() > 1 && (LEGAL_ENDINGS.contains(words.getLast())
                || legal && BEFORE_LEGAL_ENDING.contains(words.getLast()))) {
            words.removeLast();
            legal = true;
        }
        String code = join(words);
        if (code.length() >= MIN_LENGTH) {
            return code;
        }
        // "MK Ltd": too short without its ending.
        return whole.length() >= MIN_LENGTH ? whole : null;
    }

    /** Joined with '-', as many whole words as fit; a first word that is too long is cut. */
    private static String join(List<String> words) {
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (sb.isEmpty()) {
                sb.append(w, 0, Math.min(w.length(), MAX_FROM_NAME));
            } else if (sb.length() + 1 + w.length() <= MAX_FROM_NAME) {
                sb.append('-').append(w);
            } else {
                break;
            }
        }
        return sb.toString();
    }
}
