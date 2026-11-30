package com.traceability.billing.kashier;

import java.util.Locale;

/**
 * Kashier test or live. The hosts come from the mode ONLY — they are never configured, so a typo or a stray
 * variable can't point live keys at a test host (or the other way round).
 */
public enum KashierMode {
    TEST("https://test-api.kashier.io", "https://test-fep.kashier.io", "ksk_test_"),
    LIVE("https://api.kashier.io", "https://fep.kashier.io", "ksk_live_");

    private final String apiBase;
    private final String fepBase;
    private final String secretKeyPrefix;

    KashierMode(String apiBase, String fepBase, String secretKeyPrefix) {
        this.apiBase = apiBase;
        this.fepBase = fepBase;
        this.secretKeyPrefix = secretKeyPrefix;
    }

    /** Sessions, order search. */
    public String apiBase() { return apiBase; }

    /** Pay with token, refund, delete token. */
    public String fepBase() { return fepBase; }

    /** Every Kashier secret key of this mode starts with it. */
    public String secretKeyPrefix() { return secretKeyPrefix; }

    /** {@code KASHIER_TEST_…} / {@code KASHIER_LIVE_…} — for messages. */
    public String envPrefix() { return "KASHIER_" + name() + "_"; }

    /** Property segment: {@code traced.billing.kashier.test.*} / {@code …live.*}. */
    public String propertySegment() { return name().toLowerCase(Locale.ROOT); }

    /** test | live (any case); anything else → null. */
    static KashierMode parse(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "test" -> TEST;
            case "live" -> LIVE;
            default -> null;
        };
    }
}
