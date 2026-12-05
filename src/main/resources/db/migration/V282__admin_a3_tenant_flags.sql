-- Super admin A3a — merchants list (2026-12-05). Additive only: one admin-owned table + a read of demo_leads for the
-- panel. No tenant data changes, no DEFINER hatch.
--
-- admin_tenant_flags  per-tenant founder flags (is_test, ignore_in_health, a short note). Written ONLY by the admin panel
--                     (traced_admin, AdminTenantFlags); every change is audited in admin_audit_log (before / after — the
--                     note text is never copied there, only "note changed"). No rows are seeded.
--                     RLS + FORCE, policy TO traced_admin only; app_user / anon / authenticated / PUBLIC: nothing.
--                     ON DELETE CASCADE: a tenant deleted by an ops script takes its flags with it.
-- demo_leads          traced_admin may SELECT the listed columns (never ip). The table is RLS + FORCE with an INSERT-only
--                     policy (V259), so a SELECT policy TO traced_admin is needed for the grant to return rows; it names
--                     traced_admin only — app_user / anon / authenticated still read nothing.

SET LOCAL lock_timeout = '5s';

CREATE TABLE admin_tenant_flags (
    tenant_id        uuid        PRIMARY KEY REFERENCES tenants(id) ON DELETE CASCADE,
    is_test          boolean     NOT NULL DEFAULT false,
    ignore_in_health boolean     NOT NULL DEFAULT false,
    note             text        CHECK (note IS NULL OR char_length(note) <= 500),
    updated_by       uuid        NOT NULL REFERENCES admin_users(id),
    updated_at       timestamptz NOT NULL DEFAULT now()
);

REVOKE ALL ON admin_tenant_flags FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated'] LOOP
        IF EXISTS (SELECT FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON admin_tenant_flags FROM %I', r);
        END IF;
    END LOOP;
END $$;
ALTER TABLE admin_tenant_flags ENABLE ROW LEVEL SECURITY;
ALTER TABLE admin_tenant_flags FORCE ROW LEVEL SECURITY;
GRANT SELECT, INSERT, UPDATE ON admin_tenant_flags TO traced_admin;
CREATE POLICY admin_only ON admin_tenant_flags FOR ALL TO traced_admin USING (true) WITH CHECK (true);

-- demo_leads: SELECT of these columns only (pre-approved for A3a; ip is never readable by the panel).
GRANT SELECT (id, name, email, phone, source, consented_at, created_at) ON demo_leads TO traced_admin;
CREATE POLICY admin_read ON demo_leads FOR SELECT TO traced_admin USING (true);
