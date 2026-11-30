package com.traceability.billing.kashier;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Money for Kashier — THE one conversion between Traced's bigint minor units (piastres: 999 EGP = 99900) and
 * Kashier's major-unit string with two decimals ("999.00"). Nothing else converts.
 *
 * <p>An amount we SEND ({@link #ofMinor}) is at least 0.25 EGP and at most the hard cap
 * ({@code KASHIER_MAX_AMOUNT_EGP}, default 30,000 EGP). An amount Kashier SENDS us ({@link #parseMajor}) is only
 * checked for shape — it's data to compare, never to refuse.
 */
public final class KashierAmount {

    /** 0.25 EGP — the smallest amount Traced sends Kashier. */
    public static final long MIN_MINOR = 25;
    /** 30,000 EGP. */
    public static final long DEFAULT_MAX_MINOR = KashierConfig.DEFAULT_MAX_AMOUNT_EGP * 100;

    private final long minor;

    private KashierAmount(long minor) {
        this.minor = minor;
    }

    /** An amount to send: refused below 0.25 EGP or above {@code maxMinor}. */
    public static KashierAmount ofMinor(long minor, long maxMinor) {
        if (minor < MIN_MINOR) {
            throw new IllegalArgumentException("Kashier amount below 0.25 EGP refused");
        }
        if (minor > maxMinor) {
            throw new IllegalArgumentException("Kashier amount above the cap refused");
        }
        return new KashierAmount(minor);
    }

    /** {@link #ofMinor} with the default 30,000 EGP cap. */
    public static KashierAmount ofMinor(long minor) {
        return ofMinor(minor, DEFAULT_MAX_MINOR);
    }

    /**
     * Kashier's amount (string or JSON number text, e.g. "999.00", "999", 3) → minor units. Refuses a negative value
     * or more than two decimals (never rounds money).
     */
    public static long parseMajor(String major) {
        if (major == null || major.isBlank()) throw new IllegalArgumentException("Kashier amount missing");
        BigDecimal v;
        try {
            v = new BigDecimal(major.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Kashier amount unreadable");
        }
        if (v.signum() < 0) throw new IllegalArgumentException("Kashier amount negative");
        try {
            return v.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Kashier amount has more than two decimals or is too large");
        }
    }

    public long minor() {
        return minor;
    }

    /** "999.00" — what Kashier gets, and what the order hash signs. */
    public String toMajor() {
        return BigDecimal.valueOf(minor, 2).toPlainString();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof KashierAmount a && a.minor == minor;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(minor);
    }

    @Override
    public String toString() {
        return toMajor() + " EGP";
    }
}
