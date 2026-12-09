package com.traceability.billing;

import com.traceability.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Paid-start day (approved 2026-12-09, go-live 10 Dec) — /me's {@code paidStartDay}: the bar and the once-per-day
 * popup telling an owner / manager that paid plans start TODAY and the store moves to Free at
 * {@link BillingLaunch#paidStartDeadline} (03:00 Cairo the next day) unless it subscribes.
 *
 * <p>Present only when ALL hold: {@code traced.billing.paid-start-day-enabled}
 * ({@code TRACED_BILLING_PAID_START_DAY_ENABLED}, default false); the caller is an owner or a manager; billing applies to
 * the tenant ({@link BillingRollout#includedTenant} and {@link BillingRollout#on}); the tenant has NO subscription row
 * (subscribed, trialing and Free tenants never get it); and now ∈ [{@link BillingLaunch#paidStartDate} 00:00 Cairo,
 * deadline). The switch gates only this key — the 03:00 move itself (Entitlements rule 5, the trial-end job) is the rule.
 *
 * <p>Value: {paidStartDate, deadline (ISO instant), deadlineText {en, ar}, canChoosePlan (owner), showPopup}. The popup
 * is "seen" server-side, per user, per Cairo day (PaidPlansAnnouncement's popup_seen_at — see there).
 */
@Component
public class PaidStartDay {

    public static final String ME_KEY = "paidStartDay";

    private static final String[] EN_DAYS = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};
    private static final String[] AR_DAYS = {"الاثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت", "الأحد"};
    private static final String[] EN_MONTHS = {"January", "February", "March", "April", "May", "June", "July", "August",
        "September", "October", "November", "December"};
    private static final String[] AR_MONTHS = {"يناير", "فبراير", "مارس", "أبريل", "مايو", "يونيو", "يوليو", "أغسطس",
        "سبتمبر", "أكتوبر", "نوفمبر", "ديسمبر"};

    private final JdbcTemplate jdbc;
    private final BillingRollout rollout;
    private final PaidPlansAnnouncement announcement;
    private volatile boolean enabled;
    private Clock clock;

    public PaidStartDay(JdbcTemplate jdbc, BillingRollout rollout, PaidPlansAnnouncement announcement, Clock clock,
                        @Value("${traced.billing.paid-start-day-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.rollout = rollout;
        this.announcement = announcement;
        this.clock = clock;
        this.enabled = enabled;
    }

    /** Tests only. */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Tests only. */
    public void setEnabledForTest(boolean enabled) {
        this.enabled = enabled;
    }

    /** The /me value for this user, or null (key absent). Caller's transaction + tenant context. */
    public Map<String, Object> forMe(UUID tenantId, UUID userId, String role) {
        boolean owner = "owner".equals(role);
        if (!owner && !"manager".equals(role)) return null;
        LocalDate date = activeDate(tenantId);
        if (date == null) return null;
        Instant now = clock.instant();
        Instant deadline = BillingLaunch.paidStartDeadline(date);
        Instant seen = announcement.popupSeenAt(tenantId, userId);
        boolean seenToday = seen != null
            && seen.atZone(BillingLaunch.CAIRO).toLocalDate().equals(BillingLaunch.today(clock));
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("en", deadlineText(deadline, now, "en"));
        text.put("ar", deadlineText(deadline, now, "ar"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paidStartDate", date.toString());
        out.put("deadline", deadline.toString());
        out.put("deadlineText", text);
        out.put("canChoosePlan", owner);
        out.put("showPopup", !seenToday);
        return out;
    }

    /**
     * POST /me/paid-start-day {action: popup_seen}: the caller closed today's popup. 400 for any other body, 403 for a
     * worker, 404 while the tenant isn't in its paid start day (or the switch is off).
     */
    @Transactional
    public Map<String, Object> record(UUID userId, String role, Map<String, Object> body) {
        UUID tenantId = TenantContext.require();
        if (body == null || body.size() != 1 || !"popup_seen".equals(body.get("action"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action must be popup_seen");
        }
        if (!"owner".equals(role) && !"manager".equals(role)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (activeDate(tenantId) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        announcement.recordPaidStartDayPopupSeen(tenantId, userId, clock.instant());   // the same clock as "today"
        return forMe(tenantId, userId, role);
    }

    /** The tenant's paid start date while it is in its paid start day now; null otherwise. */
    private LocalDate activeDate(UUID tenantId) {
        if (!enabled || !BillingRollout.includedTenant(jdbc, tenantId) || !rollout.on(tenantId)) return null;
        Boolean hasRow = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM billing_subscriptions WHERE tenant_id = ?)", Boolean.class, tenantId);
        if (Boolean.TRUE.equals(hasRow)) return null;
        LocalDate date = BillingLaunch.paidStartDate(jdbc, tenantId);
        if (date == null) return null;
        Instant now = clock.instant();
        Instant begins = date.atStartOfDay(BillingLaunch.CAIRO).toInstant();
        if (now.isBefore(begins) || !now.isBefore(BillingLaunch.paidStartDeadline(date))) return null;
        return date;
    }

    /**
     * "3:00 AM (Cairo time) on Friday 11 December" — or, under 24 h away, "tonight at 3:00 AM (Cairo time)". Arabic:
     * "الساعة 3:00 فجرًا (بتوقيت القاهرة) يوم الجمعة 11 ديسمبر" / "الساعة 3:00 فجرًا الليلة (بتوقيت القاهرة)" — Latin
     * digits, like the past-due downgrade text. Fits after "before …".
     */
    static String deadlineText(Instant deadline, Instant now, String lang) {
        Duration left = Duration.between(now, deadline);
        boolean tonight = !left.isNegative() && left.compareTo(Duration.ofHours(24)) < 0;
        ZonedDateTime at = deadline.atZone(BillingLaunch.CAIRO);
        int dow = at.getDayOfWeek().getValue() - 1;
        int month = at.getMonthValue() - 1;
        if ("ar".equals(lang)) {
            return tonight ? "الساعة 3:00 فجرًا الليلة (بتوقيت القاهرة)"
                : "الساعة 3:00 فجرًا (بتوقيت القاهرة) يوم " + AR_DAYS[dow] + " " + at.getDayOfMonth() + " " + AR_MONTHS[month];
        }
        return tonight ? "tonight at 3:00 AM (Cairo time)"
            : "3:00 AM (Cairo time) on " + EN_DAYS[dow] + " " + at.getDayOfMonth() + " " + EN_MONTHS[month];
    }
}
