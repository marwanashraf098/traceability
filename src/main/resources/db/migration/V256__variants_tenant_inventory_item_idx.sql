-- V256 — DB perf follow-ups (ClickUp 123ru7v3m73, 2026-12-01). MainReconcileQueue.MARK_SQL's inventory form
-- (v.tenant_id = ? AND v.shopify_inventory_item_id = 'gid://shopify/InventoryItem/' || ?) had no index on the item id:
-- every inventory_levels/update webhook walked all of the tenant's variants (up to ~17k).
-- Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks writers; one statement per file.
CREATE INDEX CONCURRENTLY IF NOT EXISTS variants_tenant_inventory_item_idx
    ON public.variants (tenant_id, shopify_inventory_item_id);
