package com.traceability.billing;

import com.traceability.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Paid plans announcement (2026-12-02) — the top bar (every role) and the once-per-user login popup (owner / manager),
 * served through GET /me's {@code paidPlansAnnouncement} key and recorded through POST /me/paid-plans-announcement.
 * The ONE writer of {@code paid_plans_announcement_state} (V262).
 *
 * <p>Off unless {@code traced.billing.announcement-enabled} ({@code TRACED_BILLING_ANNOUNCEMENT_ENABLED}, default
 * false). Never for an excluded tenant — {@link BillingRollout#includedTenant} (demo, simulated-courier review, not
 * visible). Shown while today (Cairo) is BEFORE {@link BillingLaunch#paidStartDate}; from that day on the key is absent
 * (2026-12-09: on the paid start day itself the paid-start-day bar / popup — PaidStartDay — take over).
 *
 * <p>Top bar: shown until dismissed (×, per user); it comes back ONCE on the day 3 days before the date and ONCE on
 * the day before — i.e. it shows when it was never dismissed, or dismissed (Cairo date) before the latest of those two
 * days that has already begun. Popup: owner / manager, until "Got it" / Esc records {@code popup_seen_at}.
 * The screen decides where (excluded routes, station mode); the server decides whether.
 */
@Component
public class PaidPlansAnnouncement {

    public static final String ME_KEY = "paidPlansAnnouncement";
    static final Set<String> ACTIONS = Set.of("popup_seen", "bar_dismissed");
    /** The bar's return days, counted back from the date. */
    static final int[] RETURN_DAYS_BEFORE = {3, 1};

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final String supportContact;
    private Clock clock;

    public PaidPlansAnnouncement(JdbcTemplate jdbc, Clock clock,
                                 @Value("${traced.billing.announcement-enabled:false}") boolean enabled,
                                 @Value("${traced.support-contact:}") String supportContact) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.enabled = enabled;
        this.supportContact = supportContact == null ? "" : supportContact.strip();
    }

    /** Tests: move "today". */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * The /me value for this user, or null (key absent) when off, excluded, or the date has passed. Runs in the
     * caller's transaction with the caller's tenant context.
     */
    public Map<String, Object> forMe(UUID tenantId, UUID userId, String role) {
        LocalDate date = activeDate(tenantId);
        if (date == null) return null;
        LocalDate today = BillingLaunch.today(clock);
        Map<String, Object> state = jdbc.query(
            "SELECT popup_seen_at, bar_dismissed_at FROM paid_plans_announcement_state WHERE tenant_id = ? AND user_id = ?",
            rs -> {
                if (!rs.next()) return null;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("popup", rs.getTimestamp(1));
                m.put("bar", rs.getTimestamp(2));
                return m;
            },
            tenantId, userId);
        Timestamp popupSeen = state == null ? null : (Timestamp) state.get("popup");
        Timestamp barDismissed = state == null ? null : (Timestamp) state.get("bar");

        boolean ownerOrManager = "owner".equals(role) || "manager".equals(role);
        boolean showPopup = ownerOrManager && popupSeen == null;
        boolean showBar = showBar(date, today, barDismissed == null ? null
            : barDismissed.toInstant().atZone(BillingLaunch.CAIRO).toLocalDate());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paidStartDate", date.toString());
        out.put("launchDate", BillingLaunch.paidPlansStart().toString());   // "start on" vs "for your account on"
        out.put("showBar", showBar);
        out.put("showPopup", showPopup);
        if (showPopup && !supportContact.isEmpty()) out.put("supportContact", supportContact);
        return out;
    }

    /** The bar rule: never dismissed, or dismissed before the latest return day that has begun. */
    static boolean showBar(LocalDate date, LocalDate today, LocalDate dismissedOn) {
        if (!today.isBefore(date)) return false;   // never on the paid start day itself (PaidStartDay's)
        if (dismissedOn == null) return true;
        LocalDate latestReturn = null;
        for (int d : RETURN_DAYS_BEFORE) {
            LocalDate day = date.minusDays(d);
            if (!day.isAfter(today) && (latestReturn == null || day.isAfter(latestReturn))) latestReturn = day;
        }
        return latestReturn != null && dismissedOn.isBefore(latestReturn);
    }

    /**
     * POST /me/paid-plans-announcement {action}: records the caller's popup seen / bar dismissed (idempotent — a
     * repeat sets the time again, which never brings anything back). 404 when the announcement isn't on for this
     * tenant now; 403 for a worker's popup_seen (a worker never gets the popup).
     */
    @Transactional
    public Map<String, Object> record(UUID userId, String role, Map<String, Object> body) {
        UUID tenantId = TenantContext.require();
        if (body == null || body.size() != 1 || !(body.get("action") instanceof String action) || !ACTIONS.contains(action)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action must be popup_seen or bar_dismissed");
        }
        if (activeDate(tenantId) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        boolean popup = "popup_seen".equals(action);
        if (popup && !"owner".equals(role) && !"manager".equals(role)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String col = popup ? "popup_seen_at" : "bar_dismissed_at";
        jdbc.update(
            "INSERT INTO paid_plans_announcement_state (tenant_id, user_id, " + col + ") VALUES (?, ?, ?) " +
            "ON CONFLICT (tenant_id, user_id) DO UPDATE SET " + col + " = EXCLUDED." + col + ", updated_at = now()",
            tenantId, userId, Timestamp.from(clock.instant()));   // the same clock as "today", never the DB's
        return forMe(tenantId, userId, role);
    }

    // ── Kashier S8 — the trial bar's per-user dismiss (this class stays the one writer of the table) ─────────────

    /** When this user last dismissed the trial bar; null = never. Caller's transaction + tenant context. */
    public java.time.Instant trialBarDismissedAt(UUID tenantId, UUID userId) {
        List<Timestamp> rows = jdbc.queryForList(
            "SELECT trial_bar_dismissed_at FROM paid_plans_announcement_state WHERE tenant_id = ? AND user_id = ?",
            Timestamp.class, tenantId, userId);
        return rows.isEmpty() || rows.get(0) == null ? null : rows.get(0).toInstant();
    }

    /** Records the trial bar's dismiss for this user (the caller decided it may — BillingTrials). */
    public void recordTrialBarDismissed(UUID tenantId, UUID userId, java.time.Instant at) {
        jdbc.update(
            "INSERT INTO paid_plans_announcement_state (tenant_id, user_id, trial_bar_dismissed_at) VALUES (?, ?, ?) " +
            "ON CONFLICT (tenant_id, user_id) DO UPDATE SET trial_bar_dismissed_at = EXCLUDED.trial_bar_dismissed_at, " +
            "updated_at = now()",
            tenantId, userId, Timestamp.from(at));
    }

    // ── Paid-start day (2026-12-09) — its popup's "seen" (this class stays the one writer of the table) ────────────
    // It reuses popup_seen_at: the announcement popup only runs BEFORE the paid start date and the paid-start-day popup
    // only ON it (until 03:00 the next day), so the two never read the column at the same time; the paid-start-day
    // popup counts it as seen only when it was set on today's Cairo date.

    /** When this user last closed the paid-plans popup; null = never. Caller's transaction + tenant context. */
    public java.time.Instant popupSeenAt(UUID tenantId, UUID userId) {
        List<Timestamp> rows = jdbc.queryForList(
            "SELECT popup_seen_at FROM paid_plans_announcement_state WHERE tenant_id = ? AND user_id = ?",
            Timestamp.class, tenantId, userId);
        return rows.isEmpty() || rows.get(0) == null ? null : rows.get(0).toInstant();
    }

    /** Records the paid-start-day popup as seen now for this user (the caller decided it may — PaidStartDay). */
    public void recordPaidStartDayPopupSeen(UUID tenantId, UUID userId, java.time.Instant at) {
        jdbc.update(
            "INSERT INTO paid_plans_announcement_state (tenant_id, user_id, popup_seen_at) VALUES (?, ?, ?) " +
            "ON CONFLICT (tenant_id, user_id) DO UPDATE SET popup_seen_at = EXCLUDED.popup_seen_at, updated_at = now()",
            tenantId, userId, Timestamp.from(at));
    }

    /**
     * The tenant's date while the announcement is on for it today; null otherwise. Never for a tenant that already has
     * a subscription in state active / past_due / free (2026-12-05: paying tenants saw "paid plans start … no card
     * needed") — the promise is only for a tenant with no plan yet (as Entitlements' "before paid start" rule).
     * Trialing tenants are unchanged (/me shows the trial bar instead while one is running).
     */
    private LocalDate activeDate(UUID tenantId) {
        if (!enabled || !BillingRollout.includedTenant(jdbc, tenantId)) return null;
        if (hasPlan(tenantId)) return null;
        LocalDate date = BillingLaunch.paidStartDate(jdbc, tenantId);
        if (date == null || !BillingLaunch.today(clock).isBefore(date)) return null;   // gone from the paid start day
        return date;
    }

    /** Runs in the caller's transaction / tenant context (RLS: own row only). */
    private boolean hasPlan(UUID tenantId) {
        Boolean b = jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM billing_subscriptions
                            WHERE tenant_id = ? AND state IN ('active', 'past_due', 'free'))
            """, Boolean.class, tenantId);
        return Boolean.TRUE.equals(b);
    }
}
