package com.traceability.billing.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.renewal.BillingComplimentary;
import com.traceability.billing.renewal.BillingRenewalChargeJob;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S7a — every hour at :20 (UTC): what happens at the END of a paid period, only once
 * {@code current_period_end <= now()} (never mid-period):
 * <ul>
 *   <li>a cancelled subscription ({@code cancel_at_period_end}) → Free ({@link BillingSubscriptionWriter#endAtPeriodEnd}),
 *       no charge, no refund; one {@code subscription_ended} ledger row; a pending A5b complimentary period is
 *       voided in the same transaction ("cancel wins", {@link BillingComplimentary#voidPendingOnCancelEnd});</li>
 *   <li>a scheduled downgrade / interval change whose next period has no attempt yet → ONE
 *       {@link BillingRenewalChargeJob} (the renewal claims the period at the FROZEN scheduled version; the renewal
 *       switches {@code KASHIER_RENEWALS_ENABLED} / {@code TRACED_BILLING_RENEWALS_DRY_RUN} govern the charge, and the
 *       daily 10:00 run retries a failed one exactly as for any renewal).</li>
 * </ul>
 * Running mode only. While {@code TRACED_BILLING_PLAN_CHANGES_DRY_RUN} is on, cancels are only logged ("would end").
 * Tenant ids from the owner pool; every write under runAs + RLS.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingScheduledChangeJob {

    private static final Logger log = LoggerFactory.getLogger(BillingScheduledChangeJob.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int BATCH = 200;

    static final String ENDED_CANCEL_SQL = """
            SELECT id, tenant_id, current_period_end FROM billing_subscriptions
             WHERE state = 'active' AND mode = ? AND cancel_at_period_end AND current_period_end <= now()
             ORDER BY current_period_end, id LIMIT ?
            """;

    static final String ENDED_SCHEDULE_SQL = """
            SELECT s.id, s.tenant_id FROM billing_subscriptions s
             WHERE s.state = 'active' AND s.mode = ? AND s.scheduled_plan_code IS NOT NULL
               AND s.current_period_end <= now()
               AND NOT EXISTS (SELECT 1 FROM billing_periods p
                                WHERE p.tenant_id = s.tenant_id AND p.subscription_id = s.id
                                  AND p.period_start = s.current_period_end)
             ORDER BY s.current_period_end, s.id LIMIT ?
            """;

    private final KashierProvider provider;
    private final PlanChangeSettings settings;
    private final JobScheduler jobs;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** Kashier S7b — the keep step / restore (optional: a hand-built instance has none). */
    private com.traceability.billing.keep.PlanKeepHook keepHook;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanKeepHook(com.traceability.billing.keep.PlanKeepHook keepHook) {
        this.keepHook = keepHook;
    }


    public BillingScheduledChangeJob(KashierProvider provider, PlanChangeSettings settings, JobScheduler jobs,
                                     @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                     PlatformTransactionManager txm) {
        this.provider = provider;
        this.settings = settings;
        this.jobs = jobs;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    @Recurring(id = "billing-scheduled-changes", cron = "20 * * * *", zoneId = "UTC")
    @Job(name = "Kashier — end-of-period plan changes")
    public void run() {
        runOnce();
    }

    public record Result(int ended, int wouldEnd, int renewalsEnqueued) {}

    public Result runOnce() {
        if (!provider.available()) return new Result(0, 0, 0);
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);
        int ended = 0, would = 0, enqueued = 0;
        for (Map<String, Object> r : ownerJdbc.queryForList(ENDED_CANCEL_SQL, mode, BATCH)) {
            UUID tenantId = (UUID) r.get("tenant_id");
            UUID subId = (UUID) r.get("id");
            if (settings.dryRun()) {
                log.info("plan change DRY RUN would end tenant={} subscription={} (cancelled, period ended)", tenantId,
                        subId);
                would++;
                continue;
            }
            try {
                if (end(tenantId, subId)) ended++;
            } catch (RuntimeException e) {
                log.warn("billing cancel end failed tenant={} subscription={} error={}", tenantId, subId,
                        e.getClass().getSimpleName());
            }
        }
        for (Map<String, Object> r : ownerJdbc.queryForList(ENDED_SCHEDULE_SQL, mode, BATCH)) {
            UUID tenantId = (UUID) r.get("tenant_id");
            UUID subId = (UUID) r.get("id");
            BillingRenewalChargeJob.enqueue(jobs, tenantId, subId);
            enqueued++;
        }
        if (ended + would + enqueued > 0) {
            log.info("billing scheduled changes ended={} would_end={} renewals_enqueued={}", ended, would, enqueued);
        }
        return new Result(ended, would, enqueued);
    }

    private boolean end(UUID tenantId, UUID subId) {
        // Exempt: the subscription row is left untouched (no Free move).
        if (com.traceability.billing.BillingRollout.exempt(tenantId)) return false;
        return Boolean.TRUE.equals(TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT plan_code, interval, mode, current_period_end, cancel_source FROM billing_subscriptions
                     WHERE id = ? AND tenant_id = ? AND state = 'active' AND cancel_at_period_end FOR UPDATE
                    """, subId, tenantId);
            if (rows.isEmpty()) return false;
            Map<String, Object> sub = rows.get(0);
            OffsetDateTime end = (OffsetDateTime) jdbc.queryForObject(
                    "SELECT current_period_end FROM billing_subscriptions WHERE id = ?", OffsetDateTime.class, subId);
            UUID cancelledBy = jdbc.query("SELECT cancel_requested_by FROM billing_subscriptions WHERE id = ?",
                    rs -> rs.next() ? rs.getObject(1, UUID.class) : null, subId);
            if (!new BillingSubscriptionWriter(jdbc).endAtPeriodEnd(tenantId, subId, end)) return false;
            // A5b "cancel wins": a pending free month never starts once the cancel ends the subscription.
            BillingComplimentary.voidPendingOnCancelEnd(jdbc, tenantId, subId, end);
            // S7b: the keep step for the Free plan, in this transaction (under a savepoint).
            if (keepHook != null) {
                keepHook.boundary(tenantId, com.traceability.billing.keep.PlanKeep.TRIGGER_CANCEL, end.toInstant(),
                        cancelledBy);
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("from_plan_code", (String) sub.get("plan_code"));
            d.put("from_interval", (String) sub.get("interval"));
            d.put("mode", (String) sub.get("mode"));
            d.put("period_end", end.toInstant().toString());
            d.put("cancel_source", (String) sub.get("cancel_source"));
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                    + "VALUES (?, ?, 'subscription_ended', 'system', ?::jsonb)", tenantId, subId, d.toString());
            log.info("billing subscription ended at period end (cancelled) tenant={} subscription={}", tenantId, subId);
            return true;
        })));
    }
}
