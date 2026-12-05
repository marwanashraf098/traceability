package com.traceability.billing.keep;

import com.traceability.billing.BillingLaunch;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S7b — every hour (:25 UTC):
 * <ol>
 *   <li>'pending' keep runs that are due: the past-due Free keep step (7 days after the move — Q6) and the retry rows a
 *       failed in-transaction keep left ({@link PlanKeepHook}). Each runs {@link PlanKeep#settle} with its own key, under
 *       the tenant's RLS, in its own transaction.</li>
 *   <li>Reminders (keep_reminder): {@code 3} days before the boundary (7 for a yearly plan) and on the day, only when
 *       the keep step would put something aside, and only while it is switched on (not a dry run).</li>
 * </ol>
 * Tenant ids only on the owner pool; everything else under runAs (TransferShopifySweepJob's pattern).
 */
@Component
@ConditionalOnProperty(name = "org.jobrunr.background-job-server.enabled", havingValue = "true", matchIfMissing = true)
public class PlanKeepJob {

    private static final Logger log = LoggerFactory.getLogger(PlanKeepJob.class);

    private final PlanKeep keep;
    private final JdbcTemplate jdbc;
    private final JdbcTemplate ownerJdbc;
    private final TransactionTemplate tx;
    private Clock clock = Clock.systemUTC();

    public PlanKeepJob(PlanKeep keep, JdbcTemplate jdbc, @FlywayDataSource DataSource ownerDs,
                       PlatformTransactionManager txm) {
        this.keep = keep;
        this.jdbc = jdbc;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.tx = new TransactionTemplate(txm);
    }

    /** Tests only. */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    @Recurring(id = "billing-plan-keep", cron = "25 * * * *", zoneId = "UTC")
    @Job(name = "Billing plan keep")
    public void run() {
        int applied = runDue();
        int reminded = remind();
        if (applied + reminded > 0) log.info("plan keep job applied={} reminders={}", applied, reminded);
    }

    /** Due pending runs. */
    public int runDue() {
        List<Map<String, Object>> due = ownerJdbc.queryForList(
            "SELECT tenant_id, trigger, boundary_key FROM billing_keep_runs WHERE status = 'pending' AND due_at <= ? "
            + "ORDER BY due_at LIMIT 200", java.sql.Timestamp.from(clock.instant()));
        int n = 0;
        for (Map<String, Object> r : due) {
            UUID tenantId = (UUID) r.get("tenant_id");
            String trigger = (String) r.get("trigger");
            String key = (String) r.get("boundary_key");
            try {
                PlanKeep.Outcome o = TenantContext.runAs(tenantId, () -> tx.execute(s -> keep.settle(tenantId, trigger, key, null)));
                if (o != null && o.anything()) n++;
            } catch (RuntimeException e) {
                log.warn("plan keep job failed tenant={} trigger={} error={}", tenantId, trigger, e.toString());
            }
        }
        return n;
    }

    /** keep_reminder notices before an upcoming boundary. */
    public int remind() {
        if (!keep.applyEnabled() || keep.dryRun()) return 0;
        Instant now = clock.instant();
        int sent = 0;
        // Scheduled changes / cancels at the period end.
        List<Map<String, Object>> subs = ownerJdbc.queryForList("""
                SELECT tenant_id FROM billing_subscriptions
                 WHERE state = 'active' AND (cancel_at_period_end OR scheduled_plan_code IS NOT NULL)
                   AND current_period_end > ? AND current_period_end <= ?
                """, java.sql.Timestamp.from(now), java.sql.Timestamp.from(now.plus(Duration.ofDays(8))));
        for (Map<String, Object> r : subs) {
            UUID tenantId = (UUID) r.get("tenant_id");
            try {
                Boolean b = TenantContext.runAs(tenantId, () -> tx.execute(s -> remindSubscription(tenantId, now)));
                if (Boolean.TRUE.equals(b)) sent++;
            } catch (RuntimeException e) {
                log.warn("plan keep reminder failed tenant={} error={}", tenantId, e.getClass().getSimpleName());
            }
        }
        // The past-due Free keep step (and, Kashier S8, the trial-end one).
        List<Map<String, Object>> pending = ownerJdbc.queryForList(
            "SELECT tenant_id FROM billing_keep_runs WHERE status = 'pending' AND trigger IN ('past_due_free', 'trial_end') "
            + "AND due_at > ? AND due_at <= ?", java.sql.Timestamp.from(now), java.sql.Timestamp.from(now.plus(Duration.ofDays(4))));
        for (Map<String, Object> r : pending) {
            UUID tenantId = (UUID) r.get("tenant_id");
            try {
                Boolean b = TenantContext.runAs(tenantId, () -> tx.execute(s -> remindPastDue(tenantId, now)));
                if (Boolean.TRUE.equals(b)) sent++;
            } catch (RuntimeException e) {
                log.warn("plan keep reminder failed tenant={} error={}", tenantId, e.getClass().getSimpleName());
            }
        }
        return sent;
    }

    private boolean remindSubscription(UUID tenantId, Instant now) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT interval, current_period_end, cancel_at_period_end, scheduled_plan_code, scheduled_interval,
                       scheduled_plan_version
                  FROM billing_subscriptions WHERE tenant_id = ? AND state = 'active'
                """, tenantId);
        if (rows.isEmpty()) return false;
        Map<String, Object> s = rows.get(0);
        Instant end = PlanKeep.instant(s.get("current_period_end"));
        boolean cancel = Boolean.TRUE.equals(s.get("cancel_at_period_end"));
        String trigger = cancel ? PlanKeep.TRIGGER_CANCEL : PlanKeep.TRIGGER_SCHEDULED_CHANGE;
        Entitlements.Effective target = cancel
            ? keep.entitlements().forPlan(tenantId, "free", "month", null)
            : keep.entitlements().forPlan(tenantId, (String) s.get("scheduled_plan_code"),
                (String) s.get("scheduled_interval"), (Integer) s.get("scheduled_plan_version"));
        int lead = "year".equals(s.get("interval")) ? 7 : 3;
        String which = which(now, end, lead);
        return which != null && keep.remind(tenantId, PlanKeep.periodEndKey(trigger, end), target, end, which);
    }

    private boolean remindPastDue(UUID tenantId, Instant now) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT boundary_key, due_at FROM billing_keep_runs "
            + "WHERE tenant_id = ? AND status = 'pending' AND trigger IN ('past_due_free', 'trial_end') ORDER BY due_at "
            + "LIMIT 1", tenantId);
        if (rows.isEmpty()) return false;
        Instant due = PlanKeep.instant(rows.get(0).get("due_at"));
        String which = which(now, due, 3);
        if (which == null) return false;
        return keep.remind(tenantId, (String) rows.get(0).get("boundary_key"),
            keep.entitlements().forPlan(tenantId, "free", "month", null), due, which);
    }

    /** "before" from {@code lead} days ahead, "day" on the boundary's Cairo date; else null. */
    static String which(Instant now, Instant at, int leadDays) {
        if (!now.isBefore(at)) return null;
        if (now.atZone(BillingLaunch.CAIRO).toLocalDate().equals(at.atZone(BillingLaunch.CAIRO).toLocalDate())) return "day";
        if (!now.isBefore(at.minus(Duration.ofDays(leadDays)))) return "before";
        return null;
    }
}
