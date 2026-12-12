package com.traceability.catalog;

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
 * Deleted variants, Part B — candidate source (d): a stock update that failed "product was deleted". Hourly, each tenant
 * with such a failure on a variant not marked yet (and not re-read within {@link VariantDeletion#RECHECK_HOURS}) gets a
 * nodes(ids:) read through {@link VariantDeletion#sweepPushErrors}. The tenant list is a cross-tenant read of tenant
 * ids only, on the owner pool (PieceShopifySweepJob's pattern); every per-tenant read and write runs under RLS.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class VariantDeletionSweepJob {

    private static final Logger log = LoggerFactory.getLogger(VariantDeletionSweepJob.class);

    private final VariantDeletion deletion;
    private final JdbcTemplate ownerJdbc;

    public VariantDeletionSweepJob(VariantDeletion deletion, @FlywayDataSource DataSource ownerDs) {
        this.deletion = deletion;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
    }

    @Recurring(id = "variant-deletion-sweep", cron = "25 * * * *", zoneId = "UTC")
    @Job(name = "Deleted Shopify variants — push-error sweep")
    public void run() {
        List<UUID> tenants = ownerJdbc.queryForList(
            "SELECT DISTINCT sia.tenant_id FROM shopify_inventory_adjustments sia " +
            "JOIN variants v ON v.id = sia.variant_id AND v.tenant_id = sia.tenant_id " +
            "WHERE sia.error ILIKE '%product was deleted%' AND v.shopify_deleted_at IS NULL " +
            "  AND (v.shopify_deleted_checked_at IS NULL " +
            "       OR v.shopify_deleted_checked_at < now() - interval '" + VariantDeletion.RECHECK_HOURS + " hours')",
            UUID.class);
        for (UUID tenantId : tenants) {
            try {
                int marked = deletion.sweepPushErrors(tenantId);
                if (marked > 0) log.info("Variant deletion sweep tenant={} marked={}", tenantId, marked);
            } catch (Exception e) {
                log.warn("Variant deletion sweep failed for tenant {}: {}", tenantId, e.getClass().getSimpleName());
            }
        }
    }
}
