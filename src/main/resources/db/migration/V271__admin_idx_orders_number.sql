-- V271 — Super admin A2a global search (Step 0 section C, decision 10): orders by number across tenants, raw / #-stripped / #-prefixed (orders_tenant_number_idx is tenant-led). NIGHT WINDOW — see the runbook rehearsal.
-- Read by admin_resolve (V269, hatch #18) only. Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks
-- writers; one statement per file (Flyway's session lock: spring.flyway.postgresql.transactional-lock false).
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_orders_number_idx
    ON public.orders (ltrim(number, '#'));
