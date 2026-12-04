package com.traceability.billing.plan;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Kashier S7a — THE plan-change rules (approved 2026-12-03). Pure: no DB, no clock of its own.
 *
 * <p><b>What a change is</b> ({@link #classify}), from the subscription's (plan, interval) to the wanted one:
 * <ul>
 *   <li>Free → {@link Kind#CANCEL} (Free at the end of the paid period, no charge, no refund);</li>
 *   <li>same interval, higher plan → {@link Kind#UPGRADE}: immediate, the difference for the days left;</li>
 *   <li>monthly → yearly, same or higher plan → {@link Kind#INTERVAL_UPGRADE}: immediate, a new yearly cycle starts now,
 *       the unused monthly days are credited (never cash);</li>
 *   <li>everything else (a lower plan, yearly → monthly, a lower plan on a longer interval) → {@link Kind#SCHEDULED}:
 *       at the end of the current period, at the price of the version frozen now;</li>
 *   <li>the same plan and interval → {@link Kind#NONE}.</li>
 * </ul>
 *
 * <p><b>Proration</b> (whole EGP, VAT-inclusive, rounded DOWN — in the merchant's favour):
 * <pre>
 * days_left  = ceil((period_end − now) / 24 h)          (≥ 1, ≤ days_total)
 * days_total = round((period_end − period_start) / 24 h) (≥ 1)
 * UPGRADE:          charge = floor_EGP((new − old) × days_left / days_total)
 * INTERVAL_UPGRADE: credit = old × days_left / days_total;  charge = floor_EGP(new_yearly − credit)
 * </pre>
 * A charge under {@link #FREE_BELOW_MINOR} (5 EGP) is not charged: the plan switches for free (a ledger row says so).
 */
public final class PlanChangeRules {

    /** Under 5 EGP the upgrade is free (approved 2026-12-03). */
    public static final long FREE_BELOW_MINOR = 500;

    private static final List<String> RANK = List.of("free", "plus", "pro", "max");
    private static final long DAY_SECONDS = Duration.ofDays(1).toSeconds();

    private PlanChangeRules() {}

    public enum Kind { NONE, UPGRADE, INTERVAL_UPGRADE, SCHEDULED, CANCEL }

    public static int rank(String code) {
        int r = RANK.indexOf(code);
        if (r < 0) throw new IllegalArgumentException("unknown plan");
        return r;
    }

    public static Kind classify(String fromCode, String fromInterval, String toCode, String toInterval) {
        if ("free".equals(toCode)) return Kind.CANCEL;
        int from = rank(fromCode);
        int to = rank(toCode);
        boolean sameInterval = fromInterval.equals(toInterval);
        if (sameInterval && from == to) return Kind.NONE;
        if (sameInterval && to > from) return Kind.UPGRADE;
        if ("month".equals(fromInterval) && "year".equals(toInterval) && to >= from) return Kind.INTERVAL_UPGRADE;
        return Kind.SCHEDULED;
    }

    /** The day counts of a proration at {@code now} in [start, end). */
    public record Days(int left, int total) {}

    public static Days days(OffsetDateTime start, OffsetDateTime end, OffsetDateTime now) {
        long totalSeconds = Duration.between(start, end).toSeconds();
        int total = (int) Math.max(1, Math.round((double) totalSeconds / DAY_SECONDS));
        long leftSeconds = Math.max(0, Duration.between(now, end).toSeconds());
        int left = (int) Math.min(total, Math.max(1, (leftSeconds + DAY_SECONDS - 1) / DAY_SECONDS));
        return new Days(left, total);
    }

    /** The amount of an upgrade. {@code creditMinor} is 0 for a same-interval upgrade. */
    public record Amount(long chargeMinor, long creditMinor, boolean free) {}

    /** Same interval: the difference for the days left, whole EGP rounded down. */
    public static Amount upgrade(long oldPriceMinor, long newPriceMinor, Days d) {
        long diff = Math.max(0, newPriceMinor - oldPriceMinor);
        long raw = diff * d.left() / d.total();          // piastres, rounded down
        long charge = floorEgp(raw);
        return new Amount(charge, 0, charge < FREE_BELOW_MINOR);
    }

    /** Monthly → yearly: the yearly price minus the unused monthly days, whole EGP rounded down. */
    public static Amount intervalUpgrade(long oldMonthlyMinor, long newYearlyMinor, Days d) {
        // floor((new × total − old × left) / total) in piastres, then down to whole EGP.
        long numerator = newYearlyMinor * d.total() - oldMonthlyMinor * d.left();
        long raw = Math.max(0, Math.floorDiv(numerator, d.total()));
        long charge = floorEgp(raw);
        long credit = oldMonthlyMinor * d.left() / d.total();
        return new Amount(charge, credit, charge < FREE_BELOW_MINOR);
    }

    static long floorEgp(long minor) {
        return Math.floorDiv(minor, 100) * 100;
    }
}
