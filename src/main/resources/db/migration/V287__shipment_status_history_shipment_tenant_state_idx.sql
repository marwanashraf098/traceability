-- V287 — ClickUp 123ru7v4jbe. Hotfixed on prod 2026-12-09 20:46 Cairo (Dolt.eg "guided_unpack" Needs-attention
-- query 70–108 s → ~74 ms); this file makes the repo match. On prod it is a no-op (IF NOT EXISTS).
-- Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks writers; one statement per file
-- (Flyway's session lock: spring.flyway.postgresql.transactional-lock false).
CREATE INDEX CONCURRENTLY IF NOT EXISTS shipment_status_history_shipment_tenant_state_idx
    ON public.shipment_status_history (shipment_id, tenant_id, internal_state);
