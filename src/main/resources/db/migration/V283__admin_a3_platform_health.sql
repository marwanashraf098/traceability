-- V283 — Super admin A3b: escape hatch #19 admin_platform_health() (PRE-APPROVED 2026-12-05, ClickUp 123ru7v4683)
-- and admin_alert_state (the founder alerts' firing state). Purely additive.
--
-- admin_platform_health() RETURNS jsonb — SECURITY DEFINER, owned by the migrating role (postgres on prod: a member of
-- pg_read_all_stats / pg_monitor, which traced_admin is not), STABLE, search_path pg_catalog, public. EXECUTE for
-- traced_admin ONLY. It returns AGGREGATES only — no tenant data, no PII, no query text of a running statement, no
-- job arguments. Keys (AdminPlatformHealthHatchTest pins this allowlist):
--   db_size_bytes, max_connections, connections_by_state {state: count}, longest_active_query_seconds,
--   oldest_idle_in_transaction_seconds,
--   statements: top 10 of pg_stat_statements by mean time for this database — queryid, calls, mean_ms, total_ms and the
--     NORMALISED query (constants are $n) truncated to 160 chars; only SELECT / INSERT / UPDATE / DELETE / WITH
--     statements (never a SET / utility statement, whose text could carry a literal),
--   jobrunr: servers, newest_heartbeat_age_seconds, jobs_by_state {state: count}, failed_last_15m (the founder alert's
--     window — the one addition to the pre-approved shape), failed_last_1h, failed_last_24h,
--     top_failing: top 5 FAILED signatures of the last 24 h as class.method (everything from '(' cut — no arguments).
-- A part that can't run (pg_stat_statements not installed, JobRunr tables not created yet — Testcontainers) is null,
-- never an error. Every catalog relation is schema-qualified (pg_catalog.…, public.jobrunr_…) so a session's own
-- temp table can't shadow one (pg_temp is not in the pinned search_path, but relations would still be looked up there
-- first).

DO $$
BEGIN
    IF NOT (SELECT rolbypassrls OR rolsuper FROM pg_roles WHERE rolname = current_user) THEN
        RAISE EXCEPTION 'V283: hatch #19 must be owned by a BYPASSRLS role; % is not', current_user;
    END IF;
    IF NOT (pg_has_role(current_user, 'pg_read_all_stats', 'MEMBER')) THEN
        RAISE NOTICE 'V283: % is not a member of pg_read_all_stats — other sessions'' states will read as unknown', current_user;
    END IF;
END $$;

CREATE OR REPLACE FUNCTION admin_platform_health()
RETURNS jsonb
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_out jsonb := '{}'::jsonb;
    v_part jsonb;
    v_schema text;
    v_n bigint;
BEGIN
    v_out := v_out || jsonb_build_object(
        'db_size_bytes', pg_database_size(current_database()),
        'max_connections', current_setting('max_connections')::int);

    SELECT COALESCE(jsonb_object_agg(st, n), '{}'::jsonb) INTO v_part
      FROM (SELECT COALESCE(state, 'unknown') AS st, count(*) AS n
              FROM pg_catalog.pg_stat_activity WHERE backend_type = 'client backend' GROUP BY 1) x;
    v_out := v_out || jsonb_build_object('connections_by_state', v_part);

    v_out := v_out || jsonb_build_object(
        'longest_active_query_seconds',
        (SELECT floor(max(extract(epoch FROM now() - query_start)))::bigint FROM pg_catalog.pg_stat_activity
          WHERE backend_type = 'client backend' AND state = 'active' AND pid <> pg_backend_pid()),
        'oldest_idle_in_transaction_seconds',
        (SELECT floor(max(extract(epoch FROM now() - state_change)))::bigint FROM pg_catalog.pg_stat_activity
          WHERE backend_type = 'client backend' AND state IN ('idle in transaction', 'idle in transaction (aborted)')));

    -- pg_stat_statements: wherever the extension lives (Supabase: schema "extensions"); absent → null.
    v_part := NULL;
    BEGIN
        SELECT n.nspname INTO v_schema FROM pg_catalog.pg_extension e JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace
         WHERE e.extname = 'pg_stat_statements';
        IF v_schema IS NOT NULL THEN
            EXECUTE format($q$
                SELECT COALESCE(jsonb_agg(jsonb_build_object(
                           'queryid', queryid, 'calls', calls,
                           'mean_ms', round(mean_exec_time::numeric, 2), 'total_ms', round(total_exec_time::numeric, 0),
                           'query', left(regexp_replace(query, '\s+', ' ', 'g'), 160)) ORDER BY mean_exec_time DESC), '[]'::jsonb)
                  FROM (SELECT queryid, calls, mean_exec_time, total_exec_time, query
                          FROM %I.pg_stat_statements
                         WHERE dbid = (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database())
                           AND query ~* '^\s*(select|insert|update|delete|with)\M'
                         ORDER BY mean_exec_time DESC LIMIT 10) s$q$, v_schema) INTO v_part;
        END IF;
    EXCEPTION WHEN OTHERS THEN
        v_part := NULL;
    END;
    v_out := v_out || jsonb_build_object('statements', v_part);

    -- JobRunr (tables from V18; absent → null). Its timestamps are `timestamp` holding UTC wall time, so they are
    -- compared with now() AT TIME ZONE 'UTC' — never with now(), which would read them in the session's time zone.
    v_part := NULL;
    BEGIN
        IF to_regclass('public.jobrunr_jobs') IS NOT NULL AND to_regclass('public.jobrunr_backgroundjobservers') IS NOT NULL THEN
            EXECUTE $q$
                SELECT jsonb_build_object(
                    'servers', (SELECT count(*) FROM public.jobrunr_backgroundjobservers),
                    'newest_heartbeat_age_seconds',
                        (SELECT floor(extract(epoch FROM (now() AT TIME ZONE 'UTC') - max(lastHeartbeat)))::bigint FROM public.jobrunr_backgroundjobservers),
                    'jobs_by_state',
                        (SELECT COALESCE(jsonb_object_agg(state, n), '{}'::jsonb)
                           FROM (SELECT state, count(*) AS n FROM public.jobrunr_jobs GROUP BY state) s),
                    'failed_last_15m',
                        (SELECT count(*) FROM public.jobrunr_jobs WHERE state = 'FAILED' AND updatedAt >= (now() AT TIME ZONE 'UTC') - interval '15 minutes'),
                    'failed_last_1h',
                        (SELECT count(*) FROM public.jobrunr_jobs WHERE state = 'FAILED' AND updatedAt >= (now() AT TIME ZONE 'UTC') - interval '1 hour'),
                    'failed_last_24h',
                        (SELECT count(*) FROM public.jobrunr_jobs WHERE state = 'FAILED' AND updatedAt >= (now() AT TIME ZONE 'UTC') - interval '24 hours'),
                    'top_failing',
                        (SELECT COALESCE(jsonb_agg(jsonb_build_object('signature', sig, 'count', n) ORDER BY n DESC, sig), '[]'::jsonb)
                           FROM (SELECT left(split_part(jobSignature, '(', 1), 200) AS sig, count(*) AS n
                                   FROM public.jobrunr_jobs
                                  WHERE state = 'FAILED' AND updatedAt >= (now() AT TIME ZONE 'UTC') - interval '24 hours'
                                  GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 5) f))$q$ INTO v_part;
        END IF;
    EXCEPTION WHEN OTHERS THEN
        v_part := NULL;
    END;
    v_out := v_out || jsonb_build_object('jobrunr', v_part);

    RETURN v_out;
END
$$;

REVOKE ALL ON FUNCTION admin_platform_health() FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON FUNCTION admin_platform_health() FROM %I', r);
        END IF;
    END LOOP;
END $$;
GRANT EXECUTE ON FUNCTION admin_platform_health() TO traced_admin;

-- admin_alert_state — one row per (rule, tenant or none). Written only by admin.platform.FounderAlerts on the admin
-- pool. details carries numbers only — never customer data.
-- pending_notice: an e-mail owed to the founders ('firing' / 'still_firing' / 'resolved'); notice_sent_to: the
-- admin_users that already got it. A notice is done — last_notified_at (or resolve_notified_at) stamped, pending cleared
-- — only once every active founder has it; a failed send leaves it pending and the next run (2 min) retries that
-- founder only. last_notified_at is therefore the time the e-mail really went out, never the time it was decided.
CREATE TABLE admin_alert_state (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    rule_key         text NOT NULL CHECK (rule_key ~ '^[a-z][a-z0-9_]{1,63}$'),
    tenant_id        uuid REFERENCES tenants(id) ON DELETE CASCADE,
    first_fired_at   timestamptz NOT NULL,
    last_seen_at     timestamptz NOT NULL,
    last_notified_at timestamptz,
    resolved_at      timestamptz,
    resolve_notified_at timestamptz,
    details          jsonb NOT NULL DEFAULT '{}'::jsonb,
    pending_notice   text CHECK (pending_notice IN ('firing', 'still_firing', 'resolved')),
    pending_since    timestamptz,
    notice_sent_to   uuid[] NOT NULL DEFAULT '{}'
);
CREATE UNIQUE INDEX admin_alert_state_rule_tenant_uq
    ON admin_alert_state (rule_key, COALESCE(tenant_id, '00000000-0000-0000-0000-000000000000'::uuid));

REVOKE ALL ON admin_alert_state FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON admin_alert_state FROM %I', r);
        END IF;
    END LOOP;
END $$;
ALTER TABLE admin_alert_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE admin_alert_state FORCE ROW LEVEL SECURITY;
GRANT SELECT, INSERT, UPDATE ON admin_alert_state TO traced_admin;
CREATE POLICY admin_only ON admin_alert_state FOR ALL TO traced_admin USING (true) WITH CHECK (true);
