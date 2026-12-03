-- Super admin A1b — turn on the traced_admin login AFTER V267 has run (the app deploy).
--
-- Run as the owner (postgres), interactively, through the usual one-off psql container:
--   psql "<owner connection string>" -f scripts/ops/2026-12-03-admin-a1b-role.sql
-- psql prompts twice for the password: paste ADMIN_DB_PASSWORD (the same value as in deploy/.env).
-- \password hashes it (SCRAM) in psql before sending, so the plaintext never reaches the server log, the shell
-- history or this file. Never put the password in an ALTER ROLE … PASSWORD '…' statement.
--
-- Idempotent: re-running only resets the password to what you type.

\set ON_ERROR_STOP on

-- 0. V267 must have run.
SELECT 'traced_admin role exists' AS check, count(*) = 1 AS ok FROM pg_roles WHERE rolname = 'traced_admin';

-- 1. Password (prompted), then LOGIN.
\password traced_admin
ALTER ROLE traced_admin LOGIN;

-- 2. pg_read_all_stats (NOT pg_monitor). V267 grants it when the migrating role can; otherwise this does.
DO $$
BEGIN
    IF NOT pg_has_role('traced_admin', 'pg_read_all_stats', 'MEMBER') THEN
        BEGIN
            EXECUTE 'GRANT pg_read_all_stats TO traced_admin';
            RAISE NOTICE 'granted pg_read_all_stats to traced_admin';
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE WARNING 'cannot grant pg_read_all_stats as %; grant it from the Supabase SQL editor (supabase_admin) — A1b works without it, the Health page (later slice) needs it', current_user;
        END;
    END IF;
END $$;

-- 3. Read-only checks (expected: every ok = t).
SELECT 'login, not bypassrls, not superuser' AS check,
       rolcanlogin AND NOT rolbypassrls AND NOT rolsuper AND NOT rolcreaterole AND NOT rolcreatedb AS ok
  FROM pg_roles WHERE rolname = 'traced_admin';
SELECT 'pg_read_all_stats member' AS check, pg_has_role('traced_admin', 'pg_read_all_stats', 'MEMBER') AS ok;
SELECT 'not pg_monitor' AS check, NOT pg_has_role('traced_admin', 'pg_monitor', 'MEMBER') AS ok;
SELECT 'no tenant table readable' AS check,
       NOT has_table_privilege('traced_admin', 'public.tenants', 'SELECT')
   AND NOT has_table_privilege('traced_admin', 'public.orders', 'SELECT') AS ok;
SELECT 'app_user sees no admin table' AS check,
       NOT has_table_privilege('app_user', 'public.admin_users', 'SELECT')
   AND NOT has_table_privilege('app_user', 'public.admin_sessions', 'SELECT') AS ok;
SELECT 'admin tables: RLS forced' AS check, bool_and(relrowsecurity AND relforcerowsecurity) AS ok
  FROM pg_class WHERE relnamespace = 'public'::regnamespace AND relkind = 'r' AND relname LIKE 'admin\_%';
SELECT 'no admin user yet (create with the CLI)' AS info, count(*) AS admin_users FROM admin_users;
