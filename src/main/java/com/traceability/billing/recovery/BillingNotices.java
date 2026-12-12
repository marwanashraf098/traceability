package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier S6a — the ONLY writer of {@code billing_notices} rows (V264). {@link #queue} runs INSIDE the caller's
 * transaction (the decline, the downgrade, the chargeback, the card-expiry scan) on the app pool under the tenant's RLS:
 * one row per (tenant, kind, key) — a second queue of the same notice is a no-op, so an owner gets each email at most
 * once. After commit ONE {@link BillingNoticeEmailJob} is enqueued (ids only). With
 * {@code TRACED_BILLING_NOTICES_ENABLED} off nothing is written (turning it on later never sends old news).
 *
 * <p>The payload carries amounts, plan codes, card brand + last 4, instants and the expiry month only — never a token,
 * agreement id, key or Kashier body.
 */
@Component
public class BillingNotices {

    private static final Logger log = LoggerFactory.getLogger(BillingNotices.class);

    public static final Set<String> KINDS = Set.of("payment_failed", "downgraded", "card_expiring", "limit_80",
            "limit_100", "downgrade_scheduled", "cancel_scheduled", "keep_reminder", "pieces_held", "plan_restored",
            "trial_reminder", "trial_ended", "owner_reminder",
            // Super admin A5b
            "trial_extended", "complimentary_period", "cancel_undone");
    /** Free plan gate — "Remind the owner to pay": switched by {@code TRACED_BILLING_FREE_GATE_ENABLED}. */
    public static final Set<String> GATE_KINDS = Set.of("owner_reminder");
    /** Kashier S6b — the plan-limit emails: switched by {@code TRACED_ENTITLEMENTS_NOTICES_ENABLED}, not the billing one. */
    public static final Set<String> LIMIT_KINDS = Set.of("limit_80", "limit_100");
    /** Kashier S8 — the trial emails: switched by {@code TRACED_BILLING_TRIAL_NOTICES_ENABLED}, not the billing one. */
    public static final Set<String> TRIAL_KINDS = Set.of("trial_reminder", "trial_ended", "trial_extended");

    private final JdbcTemplate jdbc;
    private final JobScheduler jobs;
    private final BillingRecoverySettings settings;

    /** Kashier S6b — the switch for the limit kinds. Optional: a hand-built BillingNotices has none → limit kinds off. */
    private com.traceability.billing.entitlements.EntitlementSettings entitlementSettings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEntitlementSettings(com.traceability.billing.entitlements.EntitlementSettings entitlementSettings) {
        this.entitlementSettings = entitlementSettings;
    }

    /** Kashier S8 — the switch for the trial kinds. Optional: a hand-built BillingNotices has none → trial kinds off. */
    private com.traceability.billing.trial.BillingTrialSettings trialSettings;

    private com.traceability.billing.freegate.FreeGateSettings freeGateSettings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFreeGateSettings(com.traceability.billing.freegate.FreeGateSettings freeGateSettings) {
        this.freeGateSettings = freeGateSettings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTrialSettings(com.traceability.billing.trial.BillingTrialSettings trialSettings) {
        this.trialSettings = trialSettings;
    }

    public BillingNotices(JdbcTemplate jdbc, JobScheduler jobs, BillingRecoverySettings settings) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.settings = settings;
    }

    /** Inside the caller's transaction (tenant context set). Returns the new notice id, or null (off / already there). */
    public UUID queue(UUID tenantId, String kind, String key, String mode, ObjectNode payload) {
        if (!KINDS.contains(kind)) throw new IllegalArgumentException("unknown notice kind");
        boolean limit = LIMIT_KINDS.contains(kind);
        boolean trial = TRIAL_KINDS.contains(kind);
        boolean gate = GATE_KINDS.contains(kind);
        boolean enabled = gate
                ? freeGateSettings != null && freeGateSettings.enabled()
                : limit
                ? entitlementSettings != null && entitlementSettings.noticesEnabled()
                : trial
                ? trialSettings != null && trialSettings.noticesEnabled()
                : settings.noticesEnabled();
        if (!enabled) {
            log.info("billing notice not queued ({} off) tenant={} kind={}",
                    gate ? "TRACED_BILLING_FREE_GATE_ENABLED" : limit ? "TRACED_ENTITLEMENTS_NOTICES_ENABLED"
                            : trial ? "TRACED_BILLING_TRIAL_NOTICES_ENABLED" : "TRACED_BILLING_NOTICES_ENABLED",
                    tenantId, kind);
            return null;
        }
        List<UUID> ids = jdbc.queryForList("""
                INSERT INTO billing_notices (tenant_id, kind, notice_key, mode, payload)
                VALUES (?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (tenant_id, kind, notice_key) DO NOTHING
                RETURNING id
                """, UUID.class, tenantId, kind, key, mode, payload.toString());
        if (ids.isEmpty()) return null;
        UUID id = ids.get(0);
        log.info("billing notice queued tenant={} kind={} notice={}", tenantId, kind, id);
        afterCommit(() -> BillingNoticeEmailJob.enqueue(jobs, tenantId, id));
        return id;
    }

    private static void afterCommit(Runnable r) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            safely(r);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                safely(r);
            }
        });
    }

    private static void safely(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("billing notice: enqueue after commit failed (the sweep sends it) error={}",
                    e.getClass().getSimpleName());
        }
    }
}
