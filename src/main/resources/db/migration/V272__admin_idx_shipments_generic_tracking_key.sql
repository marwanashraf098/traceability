-- V272 — Super admin A2a global search (Step 0 section C, decision 10): generic legs by tracking key (ux_shipments_generic_tracking_key is tenant-led). Partial: generic rows only.
-- Read by admin_resolve (V269, hatch #18) only. Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks
-- writers; one statement per file (Flyway's session lock: spring.flyway.postgresql.transactional-lock false).
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_shipments_generic_tracking_key_idx
    ON public.shipments (tracking_key) WHERE provider = 'generic';
