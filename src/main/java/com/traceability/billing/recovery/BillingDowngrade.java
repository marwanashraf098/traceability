package com.traceability.billing.recovery;

import com.traceability.billing.BillingLaunch;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;

/**
 * Kashier S6a — THE downgrade time (approved 2026-12-03): a {@code past_due} subscription moves to Free at the FIRST
 * 03:00 Africa/Cairo that is at least {@code minGrace} (6 h) after {@code past_due_since}. A renewal declined at the
 * 10:00 run moves that same night; a decline settled late (e.g. 23:30) moves the night after. Egypt changes its clocks
 * at local midnight, so 03:00 always exists exactly once. The downgrade job, the owner's panel / bar and the emails
 * all use this one function.
 */
public final class BillingDowngrade {

    public static final LocalTime AT = BillingLaunch.FREE_MOVE_TIME;

    private BillingDowngrade() {}

    public static Instant downgradeAt(Instant pastDueSince, Duration minGrace) {
        Instant earliest = pastDueSince.plus(minGrace);
        java.time.LocalDate day = earliest.atZone(BillingLaunch.CAIRO).toLocalDate();
        Instant candidate = BillingLaunch.freeMoveAt(day);
        return candidate.isBefore(earliest) ? BillingLaunch.freeMoveAt(day.plusDays(1)) : candidate;
    }
}
