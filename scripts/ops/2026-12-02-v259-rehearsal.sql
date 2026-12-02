-- V259 (super admin A1a, RLS + grant hardening) — PROD REHEARSAL. ALWAYS ROLLS BACK: nothing is ever committed.
--
-- Runs the exact V259 file inside one transaction as the role Flyway uses, then checks the result and the hatches
-- under the new FORCE RLS, then ROLLBACK. Every failed check raises REHEARSAL_FAIL (psql stops, the transaction is
-- aborted). A full pass ends with the notice REHEARSAL_PASS.
--
-- Run (as the Flyway / owner role — FLYWAY_DB_USER), at a quiet moment: V259 takes ACCESS EXCLUSIVE locks on 15 small
-- tables (bosta_state_mappings is read by every Bosta webhook) for the few seconds the transaction lasts.
--   docker run --rm -v <dir holding V259>:/mig:ro -v ~/traceability/scripts/ops:/ops:ro postgres:16-alpine \
--     psql "<owner conn>" -X -v ON_ERROR_STOP=1 -v mig=/mig/V259__rls_grant_hardening.sql \
--     -f /ops/2026-12-02-v259-rehearsal.sql
--
-- What it proves (prod has no test data, so the hatch probes use throwaway rows that the ROLLBACK removes):
--   R1  the schema is at V258 and V259 is not applied yet; who runs it (rolbypassrls must be true or rolsuper).
--   R2  after V259: RLS + FORCE on every public table except jobrunr_* and flyway_schema_history.
--   R3  app_user's privileges on every touched table, exactly as approved.
--   R4  anon / authenticated: no privilege on any public table / sequence / routine, and no default privilege of the
--       migrating role in schema public or global (FAIL); other schemas / owners (storage, supabase_admin) are listed only.
--   R5  no SECURITY DEFINER function is executable by PUBLIC.
--   R6  the hatches still work under FORCE (called as the owner = the identity they run as): consume_magic_link,
--       verify_and_consume_reset_code + check_password_reset_throttle, consume_shopify_oauth_state,
--       check_demo_rate_limit, purge_expired_shopify_oauth_state, purge_onboarding_artifacts, auth_lookup_user,
--       lookup_refresh_token.
--   R7  when this role may SET ROLE app_user (printed; skipped otherwise): as app_user, the direct reads are refused,
--       the inserts and the hatches work, the reference tables read, the jobrunr / flyway writes are refused.
--   R8  the owner (JobRunr's pool) still has full DML on jobrunr_* (JobRunr keeps running).

\set ON_ERROR_STOP 1
\pset footer off

BEGIN;
SET LOCAL statement_timeout = '30s';

\echo '== R1 who / where =='
SELECT current_user AS role, r.rolsuper, r.rolbypassrls,
       (SELECT max(version::int) FROM flyway_schema_history WHERE success AND version ~ '^[0-9]+$') AS schema_version,
       current_setting('server_version') AS pg
FROM pg_roles r WHERE r.rolname = current_user;

DO $$
BEGIN
    IF (SELECT max(version::int) FROM flyway_schema_history WHERE success AND version ~ '^[0-9]+$') <> 258 THEN
        RAISE EXCEPTION 'REHEARSAL_FAIL R1: schema is not at V258';
    END IF;
    IF NOT (SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = current_user) THEN
        RAISE EXCEPTION 'REHEARSAL_FAIL R1: % has neither SUPERUSER nor BYPASSRLS — FORCE would bind the hatches', current_user;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_proc f WHERE f.pronamespace = 'public'::regnamespace AND f.prosecdef
               AND NOT (SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE oid = f.proowner)) THEN
        RAISE EXCEPTION 'REHEARSAL_FAIL R1: a SECURITY DEFINER function is owned by a role without BYPASSRLS';
    END IF;
END $$;

\echo '== applying V259 (in this transaction) =='
\i :mig

\echo '== R2 tables without RLS + FORCE =='
SELECT c.relname, c.relrowsecurity, c.relforcerowsecurity
FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
  AND NOT (c.relrowsecurity AND c.relforcerowsecurity) ORDER BY 1;
DO $$
DECLARE bad text;
BEGIN
    SELECT string_agg(c.relname, ', ') INTO bad
    FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
      AND NOT (c.relrowsecurity AND c.relforcerowsecurity)
      AND c.relname NOT IN ('flyway_schema_history', 'jobrunr_jobs', 'jobrunr_recurring_jobs',
                            'jobrunr_backgroundjobservers', 'jobrunr_metadata', 'jobrunr_migrations');
    IF bad IS NOT NULL THEN RAISE EXCEPTION 'REHEARSAL_FAIL R2: no RLS + FORCE on %', bad; END IF;
END $$;

\echo '== R3 app_user privileges on the touched tables =='
SELECT c.relname,
       coalesce(string_agg(p, ',' ORDER BY p) FILTER (WHERE has_table_privilege('app_user', c.oid, p)), '-') AS app_user
FROM pg_class c,
     unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) p
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('bosta_state_mappings', 'ndr_codes', 'bosta_districts', 'billing_plans', 'demo_leads',
                    'magic_link_tokens', 'password_reset_codes', 'shopify_oauth_state', 'embedded_onboarding_attempts',
                    'flyway_schema_history', 'jobrunr_jobs', 'jobrunr_recurring_jobs', 'jobrunr_backgroundjobservers',
                    'jobrunr_metadata', 'jobrunr_migrations', 'jobrunr_jobs_stats')
GROUP BY c.relname ORDER BY 1;
DO $$
DECLARE
    want jsonb := '{"bosta_state_mappings":"SELECT","ndr_codes":"SELECT","bosta_districts":"SELECT",
      "billing_plans":"SELECT","demo_leads":"INSERT","magic_link_tokens":"INSERT","password_reset_codes":"INSERT",
      "shopify_oauth_state":"INSERT","embedded_onboarding_attempts":"INSERT,SELECT","flyway_schema_history":"SELECT",
      "jobrunr_jobs":"-","jobrunr_recurring_jobs":"-","jobrunr_backgroundjobservers":"-","jobrunr_metadata":"-",
      "jobrunr_migrations":"-","jobrunr_jobs_stats":"-"}';
    k text; got text;
BEGIN
    FOR k IN SELECT jsonb_object_keys(want) LOOP
        SELECT coalesce(string_agg(p, ',' ORDER BY p)
                        FILTER (WHERE has_table_privilege('app_user', ('public.' || k)::regclass, p)), '-')
        INTO got FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) p;
        IF got <> want ->> k THEN
            RAISE EXCEPTION 'REHEARSAL_FAIL R3: app_user on % is %, expected %', k, got, want ->> k;
        END IF;
    END LOOP;
END $$;

\echo '== R4 anon / authenticated =='
DO $$
DECLARE r text; n bigint;
BEGIN
    FOREACH r IN ARRAY ARRAY['anon', 'authenticated'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            RAISE NOTICE 'R4: role % does not exist here', r; CONTINUE;
        END IF;
        SELECT count(*) INTO n FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace
          AND c.relkind IN ('r', 'p', 'v', 'm', 'f') AND (has_table_privilege(r, c.oid, 'SELECT')
            OR has_table_privilege(r, c.oid, 'INSERT') OR has_table_privilege(r, c.oid, 'UPDATE')
            OR has_table_privilege(r, c.oid, 'DELETE') OR has_table_privilege(r, c.oid, 'TRUNCATE'));
        IF n > 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R4: % still has privileges on % tables', r, n; END IF;
        SELECT count(*) INTO n FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'S'
          AND (has_sequence_privilege(r, c.oid, 'USAGE') OR has_sequence_privilege(r, c.oid, 'SELECT')
            OR has_sequence_privilege(r, c.oid, 'UPDATE'));
        IF n > 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R4: % still has privileges on % sequences', r, n; END IF;
        SELECT count(*) INTO n FROM pg_proc f WHERE f.pronamespace = 'public'::regnamespace
          AND EXISTS (SELECT 1 FROM aclexplode(f.proacl) a WHERE a.grantee = (SELECT oid FROM pg_roles WHERE rolname = r));
        IF n > 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R4: % still holds EXECUTE on % routines', r, n; END IF;
        -- FAIL only on the migrating role's own entries in schema public or global (what V259 revokes).
        SELECT count(*) INTO n FROM pg_default_acl d
          WHERE EXISTS (SELECT 1 FROM aclexplode(d.defaclacl) a WHERE a.grantee = (SELECT oid FROM pg_roles WHERE rolname = r))
            AND d.defaclrole = (SELECT oid FROM pg_roles WHERE rolname = current_user)
            AND (d.defaclnamespace = 0 OR d.defaclnamespace = 'public'::regnamespace);
        IF n > 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R4: % still has % default privileges of % in public / global', r, n, current_user; END IF;
        -- Everything else (other schemas such as storage, other owners such as supabase_admin) is out of scope: listed.
        SELECT count(*) INTO n FROM pg_default_acl d
          WHERE EXISTS (SELECT 1 FROM aclexplode(d.defaclacl) a WHERE a.grantee = (SELECT oid FROM pg_roles WHERE rolname = r))
            AND NOT (d.defaclrole = (SELECT oid FROM pg_roles WHERE rolname = current_user)
                     AND (d.defaclnamespace = 0 OR d.defaclnamespace = 'public'::regnamespace));
        IF n > 0 THEN RAISE NOTICE 'R4 (informational): % has % out-of-scope default-privilege entries (other schemas / owners — listed below, untouched)', r, n; END IF;
    END LOOP;
END $$;
\echo '-- R4 informational: default privileges that still name anon / authenticated (out of scope, untouched) --'
SELECT pg_get_userbyid(d.defaclrole) AS for_role,
       CASE WHEN d.defaclnamespace = 0 THEN '(global)' ELSE d.defaclnamespace::regnamespace::text END AS schema,
       d.defaclobjtype, d.defaclacl
FROM pg_default_acl d
WHERE EXISTS (SELECT 1 FROM aclexplode(d.defaclacl) a
              WHERE a.grantee IN (SELECT oid FROM pg_roles WHERE rolname IN ('anon', 'authenticated')))
ORDER BY 1, 2, 3;

\echo '== R5 SECURITY DEFINER executable by PUBLIC (must be empty) =='
DO $$
DECLARE bad text;
BEGIN
    SELECT string_agg(f.oid::regprocedure::text, ', ') INTO bad
    FROM pg_proc f WHERE f.pronamespace = 'public'::regnamespace AND f.prosecdef
      AND (f.proacl IS NULL OR EXISTS (SELECT 1 FROM aclexplode(f.proacl) a WHERE a.grantee = 0));
    IF bad IS NOT NULL THEN RAISE EXCEPTION 'REHEARSAL_FAIL R5: PUBLIC can execute %', bad; END IF;
END $$;

\echo '== R6 hatches under FORCE (throwaway rows, rolled back) =='
DO $$
DECLARE
    u record; n bigint; t uuid;
    tok text := 'v259-rehearsal-' || gen_random_uuid();
BEGIN
    SELECT id, tenant_id, email INTO u FROM users WHERE active AND email IS NOT NULL ORDER BY created_at LIMIT 1;
    IF u.id IS NULL THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: no active user to probe with'; END IF;

    INSERT INTO magic_link_tokens (tenant_id, user_id, token_hash, expires_at) VALUES (u.tenant_id, u.id, tok, now() + interval '5 minutes');
    SELECT count(*) INTO n FROM consume_magic_link(tok);
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: consume_magic_link returned % rows', n; END IF;
    SELECT count(*) INTO n FROM consume_magic_link(tok);
    IF n <> 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: consume_magic_link consumed twice'; END IF;

    INSERT INTO password_reset_codes (tenant_id, user_id, code_hash, expires_at) VALUES (u.tenant_id, u.id, tok, now() + interval '5 minutes');
    SELECT hour_count INTO n FROM check_password_reset_throttle(u.id);
    IF n < 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: check_password_reset_throttle sees % codes', n; END IF;
    SELECT count(*) INTO n FROM verify_and_consume_reset_code(u.email, tok);
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: verify_and_consume_reset_code returned % rows', n; END IF;

    INSERT INTO shopify_oauth_state (nonce, tenant_id, shop_domain) VALUES (tok, NULL, 'v259-rehearsal.myshopify.com');
    SELECT count(*) INTO n FROM consume_shopify_oauth_state(tok, 'v259-rehearsal.myshopify.com');
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: consume_shopify_oauth_state returned % rows', n; END IF;
    PERFORM purge_expired_shopify_oauth_state();

    INSERT INTO demo_leads (name, email, phone, ip, consented_at) VALUES ('rehearsal', 'rehearsal@invalid', '0', '192.0.2.77', now());
    SELECT ip_count INTO n FROM check_demo_rate_limit('192.0.2.77');
    IF n < 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: check_demo_rate_limit sees % leads', n; END IF;

    PERFORM * FROM purge_onboarding_artifacts();

    SELECT count(*) INTO n FROM auth_lookup_user(u.email);
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: auth_lookup_user returned % rows', n; END IF;
    SELECT count(*) INTO n FROM lookup_refresh_token(tok);
    IF n <> 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R6: lookup_refresh_token found a throwaway hash'; END IF;
    RAISE NOTICE 'R6 ok (probe user %)', u.id;
END $$;

\echo '== R7 as app_user (skipped when this role may not SET ROLE app_user) =='
DO $$
DECLARE
    u record; n bigint; ok boolean;
    tok text := 'v259-rehearsal-au-' || gen_random_uuid();
BEGIN
    SELECT id, tenant_id, email INTO u FROM users WHERE active AND email IS NOT NULL ORDER BY created_at LIMIT 1;
    BEGIN
        EXECUTE 'SET LOCAL ROLE app_user';
    EXCEPTION WHEN insufficient_privilege THEN
        RAISE NOTICE 'R7 SKIPPED: % may not SET ROLE app_user — the Java app_user tests cover it', current_user;
        RETURN;
    END;

    -- refused reads
    FOREACH tok IN ARRAY ARRAY['demo_leads', 'magic_link_tokens', 'password_reset_codes', 'shopify_oauth_state'] LOOP
        ok := false;
        BEGIN EXECUTE format('SELECT count(*) FROM %I', tok); EXCEPTION WHEN insufficient_privilege THEN ok := true; END;
        IF NOT ok THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: app_user can read %', tok; END IF;
    END LOOP;
    -- refused writes
    FOREACH tok IN ARRAY ARRAY['DELETE FROM bosta_state_mappings WHERE false', 'DELETE FROM ndr_codes WHERE false',
                               'DELETE FROM jobrunr_jobs WHERE false', 'SELECT count(*) FROM jobrunr_jobs',
                               'DELETE FROM jobrunr_recurring_jobs WHERE false',
                               'DELETE FROM jobrunr_backgroundjobservers WHERE false',
                               'DELETE FROM flyway_schema_history WHERE false'] LOOP
        ok := false;
        BEGIN EXECUTE tok; EXCEPTION WHEN insufficient_privilege THEN ok := true; END;
        IF NOT ok THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: app_user may run: %', tok; END IF;
    END LOOP;
    -- reference reads
    SELECT count(*) INTO n FROM bosta_state_mappings;
    IF n = 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: app_user reads 0 bosta_state_mappings'; END IF;
    SELECT count(*) INTO n FROM ndr_codes;
    IF n = 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: app_user reads 0 ndr_codes'; END IF;
    PERFORM count(*) FROM bosta_districts;
    SELECT count(*) INTO n FROM billing_plans;
    IF n = 0 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: app_user reads 0 billing_plans'; END IF;
    PERFORM count(*) FROM embedded_onboarding_attempts;
    -- inserts + hatches, as app_user
    tok := 'v259-rehearsal-au-' || gen_random_uuid();
    INSERT INTO magic_link_tokens (tenant_id, user_id, token_hash, expires_at) VALUES (u.tenant_id, u.id, tok, now() + interval '5 minutes');
    SELECT count(*) INTO n FROM consume_magic_link(tok);
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: consume_magic_link as app_user returned % rows', n; END IF;
    INSERT INTO password_reset_codes (tenant_id, user_id, code_hash, expires_at) VALUES (u.tenant_id, u.id, tok, now() + interval '5 minutes');
    SELECT count(*) INTO n FROM verify_and_consume_reset_code(u.email, tok);
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: verify_and_consume_reset_code as app_user returned % rows', n; END IF;
    INSERT INTO shopify_oauth_state (nonce, tenant_id, shop_domain) VALUES (tok, NULL, 'v259-rehearsal.myshopify.com');
    SELECT count(*) INTO n FROM consume_shopify_oauth_state(tok, 'v259-rehearsal.myshopify.com');
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: consume_shopify_oauth_state as app_user returned % rows', n; END IF;
    INSERT INTO demo_leads (name, email, phone, ip, consented_at) VALUES ('rehearsal', 'rehearsal@invalid', '0', '192.0.2.78', now());
    SELECT ip_count INTO n FROM check_demo_rate_limit('192.0.2.78');
    IF n < 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: check_demo_rate_limit as app_user sees % leads', n; END IF;
    INSERT INTO embedded_onboarding_attempts (bucket) VALUES ('v259-rehearsal');
    SELECT count(*) INTO n FROM embedded_onboarding_attempts WHERE bucket = 'v259-rehearsal';
    IF n <> 1 THEN RAISE EXCEPTION 'REHEARSAL_FAIL R7: onboarding ledger as app_user sees % rows', n; END IF;
    RESET ROLE;
    RAISE NOTICE 'R7 ok';
END $$;

\echo '== R8 the owner keeps JobRunr =='
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['jobrunr_jobs', 'jobrunr_recurring_jobs', 'jobrunr_backgroundjobservers',
                             'jobrunr_metadata', 'jobrunr_migrations'] LOOP
        IF NOT (has_table_privilege(current_user, ('public.' || t)::regclass, 'SELECT')
            AND has_table_privilege(current_user, ('public.' || t)::regclass, 'INSERT')
            AND has_table_privilege(current_user, ('public.' || t)::regclass, 'UPDATE')
            AND has_table_privilege(current_user, ('public.' || t)::regclass, 'DELETE')) THEN
            RAISE EXCEPTION 'REHEARSAL_FAIL R8: % lost DML on %', current_user, t;
        END IF;
    END LOOP;
    RAISE NOTICE 'REHEARSAL_PASS — rolling back';
END $$;

ROLLBACK;
