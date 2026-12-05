-- V278 — Super admin A2a global search (Step 0 section C, decision 10): team members by email, case-insensitive (users_email_unique is case-sensitive).
-- Read by admin_resolve (V269, hatch #18) only. Non-transactional (.conf): CREATE INDEX CONCURRENTLY never blocks
-- writers; one statement per file (Flyway's session lock: spring.flyway.postgresql.transactional-lock false).
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_users_lower_email_idx
    ON public.users (lower(email));
