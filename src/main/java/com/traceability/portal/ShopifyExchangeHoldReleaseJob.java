package com.traceability.portal;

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
 * R4d — hourly (UTC), {@link ShopifyExchangeHoldAutoRelease#releaseDue} for every tenant with a held exchange still
 * waiting for approval. The tenant list is a cross-tenant read of tenant ids only on the owner pool (like
 * ShopifyReturnSyncSweepJob); all per-tenant work runs under RLS.
 */
@Component
@ConditionalOnProperty(name = "org.jobrunr.background-job-server.enabled", havingValue = "true", matchIfMissing = true)
public class ShopifyExchangeHoldReleaseJob {

    private static final Logger log = LoggerFactory.getLogger(ShopifyExchangeHoldReleaseJob.class);

    private final ShopifyExchangeHoldAutoRelease release;
    private final JdbcTemplate ownerJdbc;

    public ShopifyExchangeHoldReleaseJob(ShopifyExchangeHoldAutoRelease release, @FlywayDataSource DataSource ownerDs) {
        this.release = release;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
    }

    @Recurring(id = "shopify-exchange-hold-release", cron = "25 * * * *", zoneId = "UTC")
    @Job(name = "Shopify exchange hold auto-release", retries = 0)
    public void run() {
        List<UUID> tenants = ownerJdbc.queryForList(
            "SELECT DISTINCT rr.tenant_id FROM return_requests rr JOIN tenants t ON t.id = rr.tenant_id " +
            "WHERE rr.shopify_exchange_hold AND rr.shopify_hold_released_at IS NULL AND rr.status::text = 'requested' " +
            "  AND t.shopify_exchange_hold_release_days IS NOT NULL", UUID.class);
        for (UUID tenantId : tenants) {
            try {
                release.releaseDue(tenantId);
            } catch (Exception e) {
                log.warn("Shopify exchange hold auto-release failed for tenant {}: {}", tenantId, e.getClass().getSimpleName());
            }
        }
    }
}
