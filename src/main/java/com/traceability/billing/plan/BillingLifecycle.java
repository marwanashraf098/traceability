package com.traceability.billing.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.recovery.BillingTokenDeleteJob;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S7a — billing's answer to things that end a store's relationship with Traced:
 * <ul>
 *   <li>{@link #onShopUninstalled}: the Shopify OAuth app was uninstalled → the subscription is cancelled at the end of
 *       its paid period (never a custom-app row; switch {@code TRACED_BILLING_UNINSTALL_CANCEL_ENABLED}). Never
 *       throws — billing can never break the uninstall.</li>
 *   <li>{@link #closeBilling}: ops "close billing" (account deletion): Free NOW, open periods void, every saved card
 *       deleted (soft-deleted here, the Kashier token deleted after commit by the existing
 *       {@link BillingTokenDeleteJob}). No refund. Refused while any charge attempt is in flight. Dry run unless
 *       {@code apply}.</li>
 * </ul>
 */
@Component
public class BillingLifecycle {

    private static final Logger log = LoggerFactory.getLogger(BillingLifecycle.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BillingPlanChangeService planChanges;
    private final PlanChangeSettings settings;
    private final BillingRollout rollout;
    private final JobScheduler jobs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    /** The uninstall hook's own transaction: a billing problem can never mark a caller's transaction rollback-only. */
    private final TransactionTemplate ownTx;

    public BillingLifecycle(BillingPlanChangeService planChanges, PlanChangeSettings settings, BillingRollout rollout,
                            JobScheduler jobs, JdbcTemplate jdbc, PlatformTransactionManager txm) {
        this.planChanges = planChanges;
        this.settings = settings;
        this.rollout = rollout;
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.ownTx = new TransactionTemplate(txm);
        this.ownTx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * After the uninstall's own transaction committed. {@code connectionType}: the store row's
     * {@code stores.connection_type} as it was before the disconnect — only {@code 'oauth'} cancels.
     */
    public void onShopUninstalled(UUID tenantId, String shopDomain, String connectionType) {
        try {
            if (!"oauth".equals(connectionType)) {
                log.info("billing: uninstall of a non-OAuth app changes nothing tenant={} connection_type={}", tenantId,
                        connectionType);
                return;
            }
            if (!settings.uninstallCancelEnabled()) {
                log.info("billing: OAuth app uninstalled tenant={} — TRACED_BILLING_UNINSTALL_CANCEL_ENABLED is off, "
                        + "subscription unchanged", tenantId);
                return;
            }
            boolean cancelled = Boolean.TRUE.equals(TenantContext.runAs(tenantId, () -> ownTx.execute(s -> {
                if (!rollout.on(tenantId)) return false;
                return planChanges.cancelForUninstall(tenantId);
            })));
            log.info("billing: OAuth app uninstalled tenant={} cancel_at_period_end_recorded={}", tenantId, cancelled);
        } catch (RuntimeException e) {
            log.warn("billing: uninstall cancel failed tenant={} error={} — the uninstall itself is unaffected", tenantId,
                    e.getClass().getSimpleName());
        }
    }

    /** What close-billing did (or would do). */
    public record CloseResult(boolean applied, String refused, String fromState, String fromPlan, int periodsVoided,
                              int cardsDeleted) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("applied", applied);
            if (refused != null) m.put("refused", refused);
            m.put("fromState", fromState);
            m.put("fromPlan", fromPlan);
            m.put("periodsVoided", periodsVoided);
            m.put("cardsDeleted", cardsDeleted);
            return m;
        }
    }

    public CloseResult closeBilling(UUID tenantId, boolean apply) {
        List<UUID> deleted = new ArrayList<>();
        CloseResult result = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            List<Map<String, Object>> subs = jdbc.queryForList("SELECT id, state, plan_code, interval "
                    + "FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE", tenantId);
            UUID subId = subs.isEmpty() ? null : (UUID) subs.get(0).get("id");
            String state = subs.isEmpty() ? null : (String) subs.get(0).get("state");
            String plan = subs.isEmpty() ? null
                    : subs.get(0).get("plan_code") + ":" + subs.get(0).get("interval");
            Integer inFlight = jdbc.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ? "
                    + "AND status IN ('pending', 'failed_ambiguous', 'needs_review')", Integer.class, tenantId);
            if (inFlight != null && inFlight > 0) {
                return new CloseResult(false, "attempt_in_flight", state, plan, 0, 0);
            }
            List<UUID> cards = jdbc.queryForList("SELECT id FROM billing_payment_methods WHERE tenant_id = ? "
                    + "AND status IN ('active', 'replaced') ORDER BY created_at", UUID.class, tenantId);
            Integer open = jdbc.queryForObject("SELECT count(*) FROM billing_periods WHERE tenant_id = ? "
                    + "AND status = 'open'", Integer.class, tenantId);
            int periods = open == null ? 0 : open;
            if (!apply) {
                log.info("billing close DRY RUN tenant={} state={} would void {} period(s), delete {} card(s)", tenantId,
                        state, periods, cards.size());
                return new CloseResult(false, null, state, plan, periods, cards.size());
            }
            if (subId != null) new BillingSubscriptionWriter(jdbc).closeToFree(tenantId, subId);
            int voided = jdbc.update("UPDATE billing_periods SET status = 'void' WHERE tenant_id = ? AND status = 'open'",
                    tenantId);
            for (UUID pm : cards) {
                int n = jdbc.update("""
                        UPDATE billing_payment_methods
                           SET status = 'deleted', deleted_at = now(), kashier_delete_requested_at = now()
                         WHERE id = ? AND tenant_id = ? AND status IN ('active', 'replaced')
                        """, pm, tenantId);
                if (n == 1) deleted.add(pm);
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("from_state", state);
            d.put("from_plan", plan);
            d.put("periods_voided", voided);
            d.put("cards_deleted", deleted.size());
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                    + "VALUES (?, ?, 'billing_closed', 'ops', ?::jsonb)", tenantId, subId, d.toString());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    for (UUID pm : deleted) {
                        try {
                            BillingTokenDeleteJob.enqueue(jobs, tenantId, pm);
                        } catch (RuntimeException e) {
                            log.warn("billing close: token delete enqueue failed (the sweep retries) tenant={} "
                                    + "payment_method={} error={}", tenantId, pm, e.getClass().getSimpleName());
                        }
                    }
                }
            });
            log.info("billing closed tenant={} from={} periods_voided={} cards_deleted={}", tenantId, state, voided,
                    deleted.size());
            return new CloseResult(true, null, state, plan, voided, deleted.size());
        }));
        return result;
    }
}
