package com.traceability.portal;

import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * R4d — "Release held exchange items if not approved within N days" ({@code tenants.shopify_exchange_hold_release_days},
 * 1–30; NULL = "Keep them held until I act"). A held exchange still 'requested' N days after it was submitted is
 * released by Traced: {@link ShopifyExchangeHoldService#release} stamps the request, and the sync does the full undo
 * (refundCreate CANCEL of the exchange line, then returnCancel). Nothing is sent here. Approving it later holds it
 * again with a fresh return when stock allows (ReturnRequestService#approveExchange). Runs under the tenant's RLS.
 */
@Service
public class ShopifyExchangeHoldAutoRelease {

    private static final Logger log = LoggerFactory.getLogger(ShopifyExchangeHoldAutoRelease.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ShopifyReturnSyncScheduler scheduler;

    public ShopifyExchangeHoldAutoRelease(JdbcTemplate jdbc, PlatformTransactionManager txm,
                                          ShopifyReturnSyncScheduler scheduler) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.scheduler = scheduler;
    }

    /** Releases this tenant's held exchanges past their window; returns how many. */
    public int releaseDue(UUID tenantId) {
        Integer n = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            List<UUID> due = jdbc.queryForList(
                "SELECT rr.id FROM return_requests rr JOIN tenants t ON t.id = rr.tenant_id " +
                "WHERE rr.tenant_id = ? AND rr.shopify_exchange_hold AND rr.shopify_hold_released_at IS NULL " +
                "  AND rr.status::text = 'requested' AND rr.merged_into_request_id IS NULL " +
                "  AND t.shopify_exchange_hold_release_days IS NOT NULL " +
                "  AND rr.created_at <= now() - make_interval(days => t.shopify_exchange_hold_release_days) " +
                "ORDER BY rr.created_at, rr.id LIMIT 100 FOR UPDATE OF rr", UUID.class, tenantId);
            int released = 0;
            for (UUID id : due) {
                if (ShopifyExchangeHoldService.release(jdbc, tenantId, id, "not_approved_in_time")) {
                    scheduler.nudgeInScope(tenantId, id);
                    released++;
                }
            }
            return released;
        }));
        if (n != null && n > 0) log.info("Shopify exchange hold auto-release tenant={} released={}", tenantId, n);
        return n == null ? 0 : n;
    }
}
