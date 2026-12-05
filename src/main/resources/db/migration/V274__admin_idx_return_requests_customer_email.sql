-- V274 — Super admin A2a global search (Step 0 section C, decision 10): return requests by the portal-typed customer email.
-- Read by admin_resolve (V269, hatch #18) only. Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks
-- writers; one statement per file (Flyway's session lock: spring.flyway.postgresql.transactional-lock false).
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_return_requests_customer_email_idx
    ON public.return_requests (lower(customer_email)) WHERE customer_email IS NOT NULL;
