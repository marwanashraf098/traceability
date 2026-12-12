package com.traceability.portal;

import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/**
 * Shopify-native returns S5a — "something changed on this request; do its next Shopify step". Enqueues
 * {@link ShopifyReturnSyncJob#sync} AFTER the caller's transaction commits (a rollback means no job), only for a
 * tenant listed in TRACED_SHOPIFY_RETURNS_SYNC_TENANTS — for every other tenant it does nothing at all (golden).
 * The 2-minute sweep catches anything a nudge missed.
 */
@Component
public class ShopifyReturnSyncScheduler {

    private final JobScheduler jobScheduler;
    private final ShopifyReturnSyncRollout rollout;

    public ShopifyReturnSyncScheduler(JobScheduler jobScheduler, ShopifyReturnSyncRollout rollout) {
        this.jobScheduler = jobScheduler;
        this.rollout = rollout;
    }

    /** R4 — the tenant is listed for "Create returns in Shopify" (one of the hold's conditions). */
    public boolean listed(UUID tenantId) {
        return tenantId != null && rollout.listed(tenantId);
    }

    public void nudge(UUID tenantId, UUID requestId) {
        if (tenantId == null || requestId == null || !rollout.listed(tenantId)) return;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enqueue(tenantId, requestId);
                }
            });
        } else {
            enqueue(tenantId, requestId);
        }
    }

    /**
     * R2 gap 3 — the drawer's actions on a request already known to be the tenant's and in scope (listed, or holding a
     * Shopify return Traced created): enqueue after commit whatever the rollout list says. Never from a lifecycle hook —
     * those keep {@link #nudge} (unlisted tenants: nothing; their existing returns are followed by the sweep).
     */
    public void nudgeInScope(UUID tenantId, UUID requestId) {
        if (tenantId == null || requestId == null) return;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enqueue(tenantId, requestId);
                }
            });
        } else {
            enqueue(tenantId, requestId);
        }
    }

    private void enqueue(UUID tenantId, UUID requestId) {
        jobScheduler.<ShopifyReturnSyncJob>enqueue(job -> job.sync(requestId, tenantId));
    }
}
