-- V257 — DB perf follow-ups (ClickUp 123ru7v3m73, 2026-12-01). MainReconcileQueue.MARK_SQL's order form
-- (v.tenant_id = ? AND v.external_id = ANY(?)) and ShopifySyncService's variant lookup (… p.store_id = ? AND
-- v.external_id = ?, tenant from RLS) had only (product_id, external_id): they walked the tenant's variants / the
-- store's products.
-- Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks writers; one statement per file.
CREATE INDEX CONCURRENTLY IF NOT EXISTS variants_tenant_external_id_idx
    ON public.variants (tenant_id, external_id);
