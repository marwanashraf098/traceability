package com.traceability.billing;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Paid plans launch — the ONE definition of the date paid plans start for a tenant (approved 2026-12-02):
 * {@code paidStartDate = max(paidPlansStart, signup date in Africa/Cairo + 14 days)}, where {@code paidPlansStart} is
 * {@code traced.billing.paid-start-date} (env TRACED_BILLING_PAID_START_DATE, default 2026-12-10 — set once at startup
 * by {@link BillingLaunchConfig}, logged; changing it moves every existing merchant's banner, unlimited time and 03:00
 * move together). Signed up in October → 10 Dec;
 * 1 Dec → 15 Dec; 8 Dec → 22 Dec. The signup date is {@code tenants.created_at} taken as a CAIRO calendar date (never
 * UTC: 23:30 Cairo on 30 Nov is still the 30th). The announcement (top bar, login popup) shows this date, and S8
 * (trial) must use this same function so what we announce is what billing does.
 */
public final class BillingLaunch {

    public static final ZoneId CAIRO = ZoneId.of("Africa/Cairo");
    /** The default day paid plans start for everyone who signed up early enough. */
    public static final LocalDate DEFAULT_PAID_PLANS_START = LocalDate.of(2026, 12, 10);
    /** The configured day ({@code traced.billing.paid-start-date}); set only by {@link BillingLaunchConfig}. */
    private static volatile LocalDate paidPlansStart = DEFAULT_PAID_PLANS_START;
    /** A tenant gets at least this many days after its signup day. */
    public static final int MIN_DAYS_AFTER_SIGNUP = 14;

    private BillingLaunch() {}

    /** The day paid plans start for everyone who signed up early enough (configured; default 2026-12-10). */
    public static LocalDate paidPlansStart() {
        return paidPlansStart;
    }

    /** {@link BillingLaunchConfig} only (startup, and back to the default when its context closes). */
    static void configure(LocalDate date) {
        if (date == null) throw new IllegalArgumentException("paid start date required");
        paidPlansStart = date;
    }

    /** The date paid plans start for a tenant that signed up at {@code signedUpAt}. */
    public static LocalDate paidStartDate(Instant signedUpAt) {
        LocalDate fromSignup = signedUpAt.atZone(CAIRO).toLocalDate().plusDays(MIN_DAYS_AFTER_SIGNUP);
        LocalDate start = paidPlansStart;
        return fromSignup.isAfter(start) ? fromSignup : start;
    }

    /** The tenant's date, from its own row (caller's transaction + tenant context); null when the row isn't visible. */
    public static LocalDate paidStartDate(JdbcTemplate jdbc, UUID tenantId) {
        List<Timestamp> rows = jdbc.queryForList("SELECT created_at FROM tenants WHERE id = ?", Timestamp.class, tenantId);
        if (rows.size() != 1 || rows.get(0) == null) return null;
        return paidStartDate(rows.get(0).toInstant());
    }

    /**
     * Kashier S8 — the instant a tenant's trial ends: the START (00:00 Cairo) of its {@link #paidStartDate}, so the
     * date the announcement promised is the first day without the trial. Built from {@code paidStartDate} only — never a
     * second calculation. On a day whose midnight Egypt skips (DST starts at local midnight) the start is the first
     * instant that exists that day (java.time resolves the gap forward).
     */
    public static Instant trialEndsAt(Instant signedUpAt) {
        return trialEndsAt(signedUpAt, 0);
    }

    /**
     * Super admin A5b — the trial end including {@code extensionDays} an admin added (Cairo calendar days, so the end
     * stays 00:00 Cairo across a clock change). The same function, never a second calculation: with 0 days it is the
     * paid start date's midnight.
     */
    public static Instant trialEndsAt(Instant signedUpAt, int extensionDays) {
        if (extensionDays < 0 || extensionDays > MAX_TRIAL_EXTENSION_DAYS) {
            throw new IllegalArgumentException("trial extension days out of range");
        }
        return paidStartDate(signedUpAt).plusDays(extensionDays).atStartOfDay(CAIRO).toInstant();
    }

    /** Super admin A5b — at most this many days in total may be added to one trial. */
    public static final int MAX_TRIAL_EXTENSION_DAYS = 30;

    /**
     * {@link #trialEndsAt} from the tenant's own rows (caller's transaction + tenant context): its signup and the
     * extension days stored on its subscription row (0 when it has no row yet). Null when the tenant isn't visible.
     */
    public static Instant trialEndsAt(JdbcTemplate jdbc, UUID tenantId) {
        List<Integer> ext = jdbc.queryForList(
                "SELECT trial_extension_days FROM billing_subscriptions WHERE tenant_id = ?", Integer.class, tenantId);
        return trialEndsAt(jdbc, tenantId, ext.isEmpty() || ext.get(0) == null ? 0 : ext.get(0));
    }

    /** {@link #trialEndsAt(Instant, int)} from the tenant's signup row with the given extension days. */
    public static Instant trialEndsAt(JdbcTemplate jdbc, UUID tenantId, int extensionDays) {
        List<Timestamp> rows = jdbc.queryForList("SELECT created_at FROM tenants WHERE id = ?", Timestamp.class, tenantId);
        if (rows.size() != 1 || rows.get(0) == null) return null;
        return trialEndsAt(rows.get(0).toInstant(), extensionDays);
    }

    /**
     * The time of day (Africa/Cairo) Traced moves a store to Free: the paid-start-day deadline below and the past-due
     * downgrade (BillingDowngrade) both use it. Egypt changes its clocks at local midnight, so 03:00 exists exactly once
     * every day.
     */
    public static final LocalTime FREE_MOVE_TIME = LocalTime.of(3, 0);

    /** THE "03:00 Cairo on this calendar date" instant — the one helper for every move-to-Free time. */
    public static Instant freeMoveAt(LocalDate cairoDate) {
        return cairoDate.atTime(FREE_MOVE_TIME).atZone(CAIRO).toInstant();
    }

    /**
     * Paid-start day (approved 2026-12-09) — THE moment a tenant with NO subscription row stops being unlimited and is
     * moved to Free: 03:00 Cairo on the day AFTER its {@link #paidStartDate}, so the whole paid start day is left to
     * subscribe (10 Dec cohort: Friday 11 Dec 2026 03:00 Cairo = 01:00 UTC). Entitlements' rule 5, the trial-end
     * job's {@code moved_to_free_at_paid_start} and /me's {@code paidStartDay} all use this. Trials are NOT affected
     * ({@link #trialEndsAt} stays 00:00 of the paid start date).
     */
    public static Instant paidStartDeadline(Instant signedUpAt) {
        return paidStartDeadline(paidStartDate(signedUpAt));
    }

    /** {@link #paidStartDeadline} for a known paid start date. */
    public static Instant paidStartDeadline(LocalDate paidStartDate) {
        return freeMoveAt(paidStartDate.plusDays(1));
    }

    /** {@link #paidStartDeadline} from the tenant's own row (caller's transaction + tenant context); null when not visible. */
    public static Instant paidStartDeadline(JdbcTemplate jdbc, UUID tenantId) {
        LocalDate date = paidStartDate(jdbc, tenantId);
        return date == null ? null : paidStartDeadline(date);
    }

    /** Today's calendar date in Cairo, whatever zone the clock carries. */
    public static LocalDate today(Clock clock) {
        return clock.instant().atZone(CAIRO).toLocalDate();
    }
}
