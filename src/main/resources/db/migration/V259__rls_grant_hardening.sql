-- ============================================================
-- V259 — Super admin A1a: RLS + grant hardening (approved 2026-12-02). No behaviour change for the app.
--
-- Prod (read-only check, 2026-12-02) had 15 public tables with RLS off, the Supabase roles anon / authenticated held
-- SELECT on all of them (the Data API is disabled, so unreachable today), and app_user held full DML on
-- bosta_state_mappings, ndr_codes, flyway_schema_history and every jobrunr_* table.
--
-- 1. anon / authenticated (Supabase roles; Traced is JDBC-only and never uses them): no privilege on any table,
--    sequence or function in public, no USAGE on the schema, and no default privilege for future objects. The block
--    is skipped where the roles don't exist (local / Testcontainers).
-- 2. The three V1 / V3 hatches never revoked EXECUTE from PUBLIC (every later hatch does): auth_lookup_user,
--    resolve_tenant_by_shop_domain, lookup_refresh_token now follow the same pattern (EXECUTE for app_user only).
-- 3. RLS ENABLE + FORCE on every remaining app table. The policies allow exactly what the grants already allowed:
--      reference data (bosta_state_mappings, ndr_codes, bosta_districts, billing_plans): SELECT for everyone with a
--        grant; writes only by the owner (migrations, BostaDistrictsRefreshService on the owner pool — BYPASSRLS);
--      demo_leads / magic_link_tokens / password_reset_codes / shopify_oauth_state: INSERT only. These inserts run
--        with NO tenant context (lead form, magic-link issue, reset-code issue, OAuth initiate before a tenant
--        exists), so the check is (true) — the grant stays the real limit (app_user has INSERT only). Every read /
--        consume goes through its SECURITY DEFINER hatch, owned by the migration role, which has BYPASSRLS on
--        Supabase (superuser locally) and is therefore not bound by FORCE;
--      embedded_onboarding_attempts: SELECT + INSERT (the rate-limit ledger; no tenant, no PII).
-- 4. jobrunr_* (5 tables + the stats view) and flyway_schema_history stay without RLS (infrastructure, owner pool
--    only: JobRunrConfig, WatchdogDbProbe, ShopifyWebhookRetrySweeper's NO_LIVE_JOB, Flyway / MatcherVersionHolder).
--    app_user loses every privilege on jobrunr_*, and INSERT / UPDATE / DELETE / TRUNCATE on flyway_schema_history.
--    RlsTableCoverageTest keeps that allowlist explicit.
-- ============================================================

-- ENABLE / FORCE take a brief ACCESS EXCLUSIVE lock per table (bosta_state_mappings is read by every Bosta webhook):
-- never queue behind a long transaction — fail the migration instead (it rolls back whole; the next start retries).
SET LOCAL lock_timeout = '5s';

-- ── 1. anon / authenticated ─────────────────────────────────────────────────────────────────────────────────────────
DO $$
DECLARE
    r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['anon', 'authenticated'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON ALL TABLES    IN SCHEMA public FROM %I', r);
            EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM %I', r);
            EXECUTE format('REVOKE ALL ON ALL ROUTINES  IN SCHEMA public FROM %I', r);
            EXECUTE format('REVOKE ALL ON SCHEMA public FROM %I', r);
            -- (ALL ROUTINES: ALL FUNCTIONS skips procedures — shopify_pii_backfill is one.)
            -- Future objects created by the migrating role (current_user = the role running Flyway; 'postgres' on
            -- Supabase). Prod holds these as SCHEMA-SCOPED entries (pg_default_acl, owner postgres, schema public);
            -- a schema-scoped entry is only removed by an IN SCHEMA revoke, a global one only by a global revoke —
            -- both are run. ON FUNCTIONS covers procedures too (ROUTINES is the same object type, 'f').
            -- Only anon / authenticated are named: app_user's and service_role's entries stay as they are; other
            -- schemas (storage) and other owners (supabase_admin) are out of scope and untouched.
            EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public REVOKE ALL ON TABLES    FROM %I', current_user, r);
            EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public REVOKE ALL ON SEQUENCES FROM %I', current_user, r);
            EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public REVOKE ALL ON FUNCTIONS FROM %I', current_user, r);
            EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I REVOKE ALL ON TABLES    FROM %I', current_user, r);
            EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I REVOKE ALL ON SEQUENCES FROM %I', current_user, r);
            EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I REVOKE ALL ON FUNCTIONS FROM %I', current_user, r);
        END IF;
    END LOOP;
END $$;

-- ── 2. The three oldest hatches: EXECUTE for app_user only (unchanged for app_user) ────────────────────────────────
REVOKE ALL ON FUNCTION auth_lookup_user(text)              FROM PUBLIC;
REVOKE ALL ON FUNCTION resolve_tenant_by_shop_domain(text) FROM PUBLIC;
REVOKE ALL ON FUNCTION lookup_refresh_token(text)          FROM PUBLIC;
GRANT EXECUTE ON FUNCTION auth_lookup_user(text)              TO app_user;
GRANT EXECUTE ON FUNCTION resolve_tenant_by_shop_domain(text) TO app_user;
GRANT EXECUTE ON FUNCTION lookup_refresh_token(text)          TO app_user;

-- ── 3a. Reference data: read by everyone with a grant, written only by the owner ───────────────────────────────────
REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON bosta_state_mappings FROM app_user;
REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON ndr_codes            FROM app_user;

ALTER TABLE bosta_state_mappings ENABLE ROW LEVEL SECURITY;
ALTER TABLE bosta_state_mappings FORCE  ROW LEVEL SECURITY;
CREATE POLICY reference_read ON bosta_state_mappings FOR SELECT USING (true);

ALTER TABLE ndr_codes ENABLE ROW LEVEL SECURITY;
ALTER TABLE ndr_codes FORCE  ROW LEVEL SECURITY;
CREATE POLICY reference_read ON ndr_codes FOR SELECT USING (true);

ALTER TABLE bosta_districts ENABLE ROW LEVEL SECURITY;
ALTER TABLE bosta_districts FORCE  ROW LEVEL SECURITY;
CREATE POLICY reference_read ON bosta_districts FOR SELECT USING (true);

ALTER TABLE billing_plans ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_plans FORCE  ROW LEVEL SECURITY;
CREATE POLICY reference_read ON billing_plans FOR SELECT USING (true);

-- ── 3b. Insert-only tables (reads / consumes only through their SECURITY DEFINER hatches) ──────────────────────────
ALTER TABLE demo_leads ENABLE ROW LEVEL SECURITY;
ALTER TABLE demo_leads FORCE  ROW LEVEL SECURITY;
CREATE POLICY insert_only ON demo_leads FOR INSERT WITH CHECK (true);

ALTER TABLE magic_link_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE magic_link_tokens FORCE  ROW LEVEL SECURITY;
CREATE POLICY insert_only ON magic_link_tokens FOR INSERT WITH CHECK (true);

ALTER TABLE password_reset_codes ENABLE ROW LEVEL SECURITY;
ALTER TABLE password_reset_codes FORCE  ROW LEVEL SECURITY;
CREATE POLICY insert_only ON password_reset_codes FOR INSERT WITH CHECK (true);

ALTER TABLE shopify_oauth_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE shopify_oauth_state FORCE  ROW LEVEL SECURITY;
CREATE POLICY insert_only ON shopify_oauth_state FOR INSERT WITH CHECK (true);

-- ── 3c. The onboarding / seller-invite rate-limit ledger (app_user SELECT + INSERT; purged by hatch #16) ───────────
ALTER TABLE embedded_onboarding_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE embedded_onboarding_attempts FORCE  ROW LEVEL SECURITY;
CREATE POLICY ledger_read   ON embedded_onboarding_attempts FOR SELECT USING (true);
CREATE POLICY ledger_insert ON embedded_onboarding_attempts FOR INSERT WITH CHECK (true);

-- ── 3d. Three tenant tables had RLS ENABLED but never FORCED (V28 blocklist, piece_counters,
--        shopify_inventory_adjustments). FORCE changes nothing for app_user (never the owner) or the owner pool
--        (BYPASSRLS on Supabase, superuser locally); it closes the "owner without BYPASSRLS" gap like every other table.
ALTER TABLE blocklist                     FORCE ROW LEVEL SECURITY;
ALTER TABLE piece_counters                FORCE ROW LEVEL SECURITY;
ALTER TABLE shopify_inventory_adjustments FORCE ROW LEVEL SECURITY;

-- ── 4. Infrastructure: owner pool only ─────────────────────────────────────────────────────────────────────────────
REVOKE ALL ON jobrunr_jobs                 FROM app_user;
REVOKE ALL ON jobrunr_recurring_jobs       FROM app_user;
REVOKE ALL ON jobrunr_backgroundjobservers FROM app_user;
REVOKE ALL ON jobrunr_metadata             FROM app_user;
REVOKE ALL ON jobrunr_migrations           FROM app_user;
REVOKE ALL ON jobrunr_jobs_stats           FROM app_user;

REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON flyway_schema_history FROM app_user;
