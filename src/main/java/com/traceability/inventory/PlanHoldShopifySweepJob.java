package com.traceability.inventory;

import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

/**
 * Kashier S7b — every 10 minutes, PlanHoldShopifySync.sweep for each tenant with an open plan-hold Shopify claim
 * (queued — a crash before the async push; failed — a definite rejection, re-sent up to MAX_ATTEMPTS; pending for 15+
 * min → failed_ambiguous, never re-sent). Tenant ids only on the owner pool; every per-tenant read / write runs in
 * TenantContext.runAs under RLS (TransferShopifySweepJob's pattern).
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class PlanHoldShopifySweepJob {

    private static final Logger log = LoggerFactory.getLogger(PlanHoldShopifySweepJob.class);

    private final PlanHoldShopifySync sync;
    private final JdbcTemplate ownerJdbc;

    public PlanHoldShopifySweepJob(PlanHoldShopifySync sync, @FlywayDataSource DataSource ownerDs) {
        this.sync = sync;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
    }

    @Recurring(id = "plan-hold-shopify-sweep", cron = "*/10 * * * *", zoneId = "UTC")
    @Job(name = "Plan hold Shopify sweep")
    public void run() {
        List<UUID> tenants = ownerJdbc.queryForList(
            "SELECT DISTINCT tenant_id FROM plan_hold_shopify_syncs WHERE status IN ('queued', 'pending', 'failed')",
            UUID.class);
        for (UUID tenantId : tenants) {
            try {
                int sent = TenantContext.runAs(tenantId, () -> sync.sweep(tenantId));
                if (sent > 0) log.info("Plan hold Shopify sweep tenant={} attempted={}", tenantId, sent);
            } catch (Exception e) {
                log.warn("Plan hold Shopify sweep failed for tenant {}: {}", tenantId, e.getMessage());
            }
        }
    }
}
