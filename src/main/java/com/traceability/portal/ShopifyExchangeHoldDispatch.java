package com.traceability.portal;

import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * R4c — a replacement piece left Traced custody (Step 5a's after-commit signal, every dispatch path: pickup close,
 * Bosta webhook, inferred handover, Lookup dispatch): the requests whose hold cycle holds that replacement are synced
 * now, so their exchange line is fulfilled in Shopify (ShopifyExchangeHoldService#fulfil). Never a Shopify call here.
 */
@Component
public class ShopifyExchangeHoldDispatch {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ShopifyReturnSyncScheduler scheduler;

    public ShopifyExchangeHoldDispatch(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyReturnSyncScheduler scheduler) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.scheduler = scheduler;
    }

    public void onLeft(UUID tenantId, String pieceId) {
        List<UUID> requests = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
            "SELECT DISTINCT rr.id FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id AND oi.tenant_id = a.tenant_id " +
            "JOIN return_requests rr ON rr.tenant_id = a.tenant_id " +
            "WHERE a.piece_id = ? AND a.tenant_id = ? AND a.status IN ('active', 'packed') " +
            "  AND oi.order_id = " + ShopifyExchangeHoldService.REPLACEMENT_ORDER_SQL + " " +
            "  AND EXISTS (SELECT 1 FROM shopify_exchange_holds h WHERE h.tenant_id = rr.tenant_id AND h.request_id = rr.id " +
            "              AND h.state IN " + ShopifyExchangeHoldRules.OPEN_STATES_SQL + ")",
            UUID.class, pieceId, tenantId)));
        if (requests == null) return;
        for (UUID r : requests) scheduler.nudgeInScope(tenantId, r);
    }
}
