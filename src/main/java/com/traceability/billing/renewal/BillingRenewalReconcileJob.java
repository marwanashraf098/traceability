package com.traceability.billing.renewal;

import com.traceability.billing.kashier.KashierProvider;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S5 — every 10 minutes (UTC): settles renewal attempts the charge itself couldn't.
 * <ul>
 *   <li>'pending' with NO send_started_at, claimed more than {@code unsent-stale-seconds} (15 min) ago — the sender
 *       never stamped it, so it was provably never sent → failed 'not_sent' (the next daily run tries again with a new
 *       reference; the cap → needs_review);</li>
 *   <li>'pending' whose send started more than {@code pending-check-after-seconds} (5 min) ago (a crash between the call
 *       and the record) and every 'failed_ambiguous' → the exact-reference lookup
 *       ({@link BillingRenewalService#settleByLookup}). NOT_FOUND keeps being checked for 24 h, then needs_review —
 *       never auto-failed, never re-sent.</li>
 * </ul>
 * Runs whenever Kashier is configured (it never charges). Running mode only. At most {@link #BATCH} a run. Tenant ids
 * from the owner pool; attempt ids then read per tenant under runAs + RLS.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingRenewalReconcileJob {

    private static final Logger log = LoggerFactory.getLogger(BillingRenewalReconcileJob.class);
    static final int BATCH = 100;

    private static final String OPEN = """
            kind IN ('renewal', 'proration') AND mode = ? AND (
                (status = 'pending' AND send_started_at IS NULL AND created_at < now() - make_interval(secs => ?))
             OR (status = 'pending' AND send_started_at < now() - make_interval(secs => ?))
             OR status = 'failed_ambiguous')
            """;

    private final KashierProvider kashier;
    private final BillingRenewalService service;
    private final BillingRenewalSettings settings;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** S7a — the proration engine (upgrade charges share this reconciler). Optional: hand-built jobs have none. */
    private com.traceability.billing.plan.BillingPlanChangeService planChanges;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPlanChanges(com.traceability.billing.plan.BillingPlanChangeService planChanges) {
        this.planChanges = planChanges;
    }

    public BillingRenewalReconcileJob(KashierProvider kashier, BillingRenewalService service,
                                      BillingRenewalSettings settings, @FlywayDataSource DataSource ownerDs,
                                      JdbcTemplate jdbc, PlatformTransactionManager txm) {
        this.kashier = kashier;
        this.service = service;
        this.settings = settings;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    @Recurring(id = "billing-renewals-reconcile", cron = "*/10 * * * *", zoneId = "UTC")
    @Job(name = "Kashier renewals — reconcile")
    public void run() {
        reconcile();
    }

    /** Returns how many attempts were looked at. */
    public int reconcile() {
        if (!kashier.available()) return 0;
        String mode = service.runningMode();
        long unsent = settings.unsentStale().toSeconds();
        long pending = settings.pendingCheckAfter().toSeconds();
        List<UUID> tenants = ownerJdbc.queryForList("SELECT DISTINCT tenant_id FROM billing_charge_attempts WHERE " + OPEN,
                UUID.class, mode, unsent, pending);
        int left = BATCH;
        int total = 0;
        for (UUID tenantId : tenants) {
            if (left <= 0) break;
            int limit = left;
            List<Map<String, Object>> rows = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "SELECT id, kind, status, send_started_at FROM billing_charge_attempts WHERE " + OPEN
                            + " ORDER BY created_at LIMIT ?", mode, unsent, pending, limit)));
            for (Map<String, Object> r : rows) {
                UUID id = (UUID) r.get("id");
                try {
                    if ("proration".equals(r.get("kind"))) {
                        // S7a: an upgrade charge — the same rules, its own engine (the plan switches only on success).
                        if (planChanges == null) continue;
                        if ("pending".equals(r.get("status")) && r.get("send_started_at") == null) {
                            planChanges.failNeverSent(tenantId, id);
                        } else {
                            planChanges.settleByLookup(tenantId, id, null, "reconcile");
                        }
                    } else if ("pending".equals(r.get("status")) && r.get("send_started_at") == null) {
                        service.failNeverSent(tenantId, id);
                    } else {
                        service.settleByLookup(tenantId, id, null, "reconcile");
                    }
                } catch (RuntimeException e) {
                    log.warn("billing renewal reconcile failed tenant={} attempt={} error={}", tenantId, id,
                            e.getClass().getSimpleName());
                }
            }
            left -= rows.size();
            total += rows.size();
        }
        if (total > 0) log.info("billing renewals reconcile looked_at={}", total);
        return total;
    }
}
