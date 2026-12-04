-- V275 — Super admin A2a global search (Step 0 section C, decision 10): unlinked deliveries by AWB, resolved rows included (the existing ones are tenant-led and resolved = false only).
-- Read by admin_resolve (V269, hatch #18) only. Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks
-- writers; one statement per file (Flyway's session lock: spring.flyway.postgresql.transactional-lock false).
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_unlinked_bosta_tracking_idx
    ON public.unlinked_bosta_deliveries (tracking_number);
