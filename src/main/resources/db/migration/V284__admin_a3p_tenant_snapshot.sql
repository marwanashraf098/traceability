-- Super admin A3p — the panel's background snapshot (2026-12-06). Additive only: one admin-owned table. No tenant data
-- changes, no DEFINER hatch, no grant to any other role.
--
-- admin_tenant_snapshot  one row per tenant: what the Merchants / Health / Stock sync pages and the founder alerts'
--                        per-tenant rules used to compute live, now computed every 5 minutes by AdminSnapshotJob
--                        (admin.snapshot.TenantSnapshots — the ONE writer) under TenantContext.runAs + RLS on app_user and
--                        written here on the admin pool (traced_admin).
--   computed_at          when this row was last (re)computed — successfully or not.
--   tier                 quiet | active | dormant (admin.snapshot.SnapshotTiers — how often it is recomputed).
--   metrics              counts, timestamps, statuses, booleans and ids ONLY — never a customer field, never an owner
--                        name / e-mail / phone, never a shop domain (those stay in the job's memory, see
--                        admin.snapshot.TenantDirectory). The allowed key paths are pinned by SnapshotMetricsAllowlistTest.
--   error                the failed sections of the last run, as "section:ExceptionClass" — never a message.
-- RLS + FORCE, policy TO traced_admin only; app_user / anon / authenticated / PUBLIC: nothing. ON DELETE CASCADE: a
-- tenant deleted by an ops script takes its snapshot with it.

SET LOCAL lock_timeout = '5s';

CREATE TABLE admin_tenant_snapshot (
    tenant_id   uuid        PRIMARY KEY REFERENCES tenants(id) ON DELETE CASCADE,
    computed_at timestamptz NOT NULL,
    tier        text        NOT NULL CHECK (tier IN ('quiet', 'active', 'dormant')),
    metrics     jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metrics) = 'object'),
    error       text        CHECK (error IS NULL OR char_length(error) <= 500)
);

REVOKE ALL ON admin_tenant_snapshot FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated'] LOOP
        IF EXISTS (SELECT FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON admin_tenant_snapshot FROM %I', r);
        END IF;
    END LOOP;
END $$;
ALTER TABLE admin_tenant_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE admin_tenant_snapshot FORCE ROW LEVEL SECURITY;
GRANT SELECT, INSERT, UPDATE, DELETE ON admin_tenant_snapshot TO traced_admin;
CREATE POLICY admin_only ON admin_tenant_snapshot FOR ALL TO traced_admin USING (true) WITH CHECK (true);
