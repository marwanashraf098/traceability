package com.traceability.billing.keep;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Kashier S7b — how the billing writers call {@link PlanKeep}: inside their own transaction (a boundary is applied with
 * the plan switch), under a SAVEPOINT. A keep problem never blocks recording a payment or a plan switch (the receipts
 * rule): it is rolled back to the savepoint, logged, and a 'pending' run due NOW is left for {@link PlanKeepJob}.
 * Every caller holds this through an optional setter — a hand-built writer has none and does nothing here.
 */
@Component
public class PlanKeepHook {

    private static final Logger log = LoggerFactory.getLogger(PlanKeepHook.class);

    private final PlanKeep keep;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate nested;
    private final PaidPlanFit fit;

    public PlanKeepHook(PlanKeep keep, JdbcTemplate jdbc, PlatformTransactionManager txm, PaidPlanFit fit) {
        this.keep = keep;
        this.jdbc = jdbc;
        this.fit = fit;
        this.nested = new TransactionTemplate(txm);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /** Read BEFORE a scheduled change is switched (the switch clears it): who scheduled it. */
    public UUID scheduledBy(UUID subscriptionId) {
        return jdbc.query("SELECT scheduled_by FROM billing_subscriptions WHERE id = ?",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, subscriptionId);
    }

    /** A scheduled change / cancel reached its period end — the plan was just switched in this transaction. */
    public void boundary(UUID tenantId, String trigger, Instant periodEnd, UUID protectedOwner) {
        String key = PlanKeep.periodEndKey(trigger, periodEnd);
        run(tenantId, trigger, key, () -> keep.settle(tenantId, trigger, key, protectedOwner));
    }

    /**
     * The subscription moved to a higher plan (or a first paid plan) in this transaction: restore — then, paid plan
     * gate (2026-12-10), mark keep-required when the store still doesn't fit the plan it activated ({@link PaidPlanFit};
     * its own savepoint, never blocks the payment).
     */
    public void upgraded(UUID tenantId) {
        String key = PlanKeep.TRIGGER_UPGRADE + ":" + UUID.randomUUID();
        run(tenantId, PlanKeep.TRIGGER_UPGRADE, key, () -> keep.settle(tenantId, PlanKeep.TRIGGER_UPGRADE, key, null));
        if (fit == null) return;
        try {
            nested.executeWithoutResult(s -> fit.afterActivation(tenantId));
        } catch (RuntimeException e) {
            log.warn("paid plan gate: fit check failed (payment kept) tenant={} error={}", tenantId,
                e.getClass().getSimpleName());
        }
    }

    /** S6a moved a past_due subscription to Free in this transaction: the keep step is due 7 days later. */
    public void movedToFree(UUID tenantId, OffsetDateTime pastDueSince) {
        try {
            nested.executeWithoutResult(s -> keep.scheduleAfterFree(tenantId, pastDueSince, Instant.now()));
        } catch (RuntimeException e) {
            log.warn("plan keep: could not schedule the past-due keep step tenant={} error={}", tenantId,
                e.getClass().getSimpleName());
        }
    }

    /** Kashier S8 — a trial ended / a no-row tenant moved to Free at its paid start date: keep step 7 days later. */
    public void trialEnded(UUID tenantId, Instant trialEnd) {
        try {
            nested.executeWithoutResult(s -> keep.scheduleAfterTrialEnd(tenantId, trialEnd));
        } catch (RuntimeException e) {
            log.warn("plan keep: could not schedule the trial-end keep step tenant={} error={}", tenantId,
                e.getClass().getSimpleName());
        }
    }

    private void run(UUID tenantId, String trigger, String key, Runnable r) {
        try {
            nested.executeWithoutResult(s -> r.run());
        } catch (RuntimeException e) {
            log.warn("plan keep failed (payment / plan switch kept; retried by the keep job) tenant={} trigger={} "
                + "error={}", tenantId, trigger, e.toString());
            try {
                nested.executeWithoutResult(s -> jdbc.update("""
                        INSERT INTO billing_keep_runs (tenant_id, trigger, boundary_key, due_at, plan_code,
                                                       plan_interval, plan_version, status)
                        SELECT ?, ?, ?, now(), plan_code, COALESCE(interval, 'month'), COALESCE(plan_version, 1), 'pending'
                          FROM billing_subscriptions WHERE tenant_id = ?
                        ON CONFLICT (tenant_id, boundary_key) DO NOTHING
                        """, tenantId, trigger, key, tenantId));
            } catch (RuntimeException e2) {
                log.warn("plan keep: could not leave a retry row tenant={} error={}", tenantId,
                    e2.getClass().getSimpleName());
            }
        }
    }
}
