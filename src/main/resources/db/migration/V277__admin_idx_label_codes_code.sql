-- V277 — Super admin A2a global search (Step 0 section C, decision 10): label codes across tenants (the unique index is tenant-led).
-- Read by admin_resolve (V269, hatch #18) only. Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks
-- writers; one statement per file (Flyway's session lock: spring.flyway.postgresql.transactional-lock false).
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_label_codes_code_idx
    ON public.label_codes (code);
