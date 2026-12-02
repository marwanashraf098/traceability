package com.traceability.billing;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Kashier S5 — THE billing-period calendar. Every period boundary (the first paid period in S4's activation, every
 * renewal) is computed here, in Africa/Cairo, FROM THE ANCHOR (the start of the first paid period):
 * <ul>
 *   <li>monthly: the anchor's day of month, clamped to the month's last day (31 Jan → 28/29 Feb → 31 Mar);</li>
 *   <li>yearly: the anchor's month + day (29 Feb → 28 Feb → 29 Feb in a leap year);</li>
 *   <li>the anchor's local time of day; a local time Egypt's spring-forward skips (00:00–00:59 on the last Friday of
 *       April) is moved forward by the gap, a repeated one (23:00–23:59 before the last Friday of October) takes the
 *       earlier offset — {@link java.time.ZonedDateTime#of} rules.</li>
 * </ul>
 * Never chain "+1 month" onto the previous end — that drifts after a short month.
 */
public final class BillingPeriods {

    public static final ZoneId CAIRO = ZoneId.of("Africa/Cairo");

    private BillingPeriods() {}

    /** The n-th boundary after the anchor (n ≥ 1). */
    public static OffsetDateTime boundary(OffsetDateTime anchor, String interval, int n) {
        if (n < 1) throw new IllegalArgumentException("n must be >= 1");
        LocalDateTime local = anchor.atZoneSameInstant(CAIRO).toLocalDateTime();
        LocalDate date = switch (interval) {
            case "month" -> local.toLocalDate().plusMonths(n);   // plusMonths clamps to the month's last day
            case "year" -> local.toLocalDate().plusYears(n);     // 29 Feb + 1 year = 28 Feb
            default -> throw new IllegalArgumentException("interval must be month or year");
        };
        return date.atTime(local.toLocalTime()).atZone(CAIRO).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
    }

    /** The first anchor boundary strictly after {@code after}. */
    public static OffsetDateTime nextBoundary(OffsetDateTime anchor, String interval, OffsetDateTime after) {
        for (int n = 1; n <= 1200; n++) {
            OffsetDateTime b = boundary(anchor, interval, n);
            if (b.isAfter(after)) return b;
        }
        throw new IllegalStateException("no boundary within 100 years of the anchor");
    }

    /**
     * The renewal-job cutoff: the start of TOMORROW in Cairo. A subscription is due today when its period ends before
     * it. {@code atStartOfDay} handles a day whose midnight doesn't exist (it is 01:00 then).
     */
    public static OffsetDateTime dueCutoff(Instant now) {
        return LocalDate.ofInstant(now, CAIRO).plusDays(1).atStartOfDay(CAIRO).toOffsetDateTime()
                .withOffsetSameInstant(ZoneOffset.UTC);
    }
}
