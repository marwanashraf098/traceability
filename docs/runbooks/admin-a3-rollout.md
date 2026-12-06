# Super admin A3 — merchants list, platform health + founder alerts, Shopify stock sync

**Status: DEPLOYED 2026-12-06 ~01:52 Cairo (main a04a9bd3); founder alerts not yet on.** Read-only panel pages + one recurring alert job. The only
writes A3 adds are to admin-owned tables (`admin_tenant_flags`, `admin_alert_state`) and `admin_audit_log`; nothing
writes tenant data and nothing calls Shopify or Bosta.

## Migrations

| Version | File | What |
|---|---|---|
| V282 | `V282__admin_a3_tenant_flags.sql` | `admin_tenant_flags` (RLS + FORCE, traced_admin only); `demo_leads` column SELECT for traced_admin (no secret column) + its `admin_read` policy |
| V283 | `V283__admin_a3_platform_health.sql` | hatch #19 `admin_platform_health()` (SECURITY DEFINER, EXECUTE traced_admin only); `admin_alert_state` (RLS + FORCE, traced_admin only) |

V281 (`feat/portal-title-refunds-off-block-cheaper`, returns portal) merged to main and deployed before A3, so prod
applies V282 / V283 in order. Counts on the merged tree: MigrationSmokeTest 282 files, NotTracedBackfillTest 227.

Both migrations are additive (new tables, a new function, new grants); no index, no backfill, no lock on a hot table.

## Before the deploy

1. `.env`: leave `ADMIN_ALERTS_ENABLED` unset (default false) for the first deploy.
2. The hatch runs as its owner. Check that owner can read other sessions' stats (on Supabase postgres usually is a
   member of `pg_read_all_stats` through `pg_monitor`; traced_admin is NOT and doesn't need to be — the hatch is the
   only way it reads stats):
   ```sql
   SELECT pg_has_role('postgres', 'pg_read_all_stats', 'MEMBER') AS owner_reads_stats,
          EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pg_stat_statements') AS statements_installed;
   ```
   `owner_reads_stats = false` → the migration prints a NOTICE and still applies; the longest-query / idle-in-transaction
   ages then only cover postgres's own sessions and the statements list shows only postgres's own queries. Nothing
   errors. `statements_installed = false` → the "Slowest queries" block is simply absent.

## Deploy

App-only `--no-cache` rebuild + nginx restart (reference_prod_deploy). Flyway applies V282, V283. Confirm:

```sql
SELECT version, success FROM flyway_schema_history WHERE version IN ('282', '283') ORDER BY installed_rank;
```

## Hatch #19 check (run as postgres)

```sql
-- shape: SECURITY DEFINER, STABLE, pinned search_path, owner BYPASSRLS
SELECT p.prosecdef, p.provolatile, p.proconfig, r.rolname AS owner, r.rolbypassrls OR r.rolsuper AS owner_bypass
  FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner
 WHERE p.proname = 'admin_platform_health';
-- expect: t | s | {"search_path=pg_catalog, public"} | postgres | t

-- grants: traced_admin only
SELECT a.grantee::regrole AS grantee, a.privilege_type
  FROM pg_proc p, aclexplode(p.proacl) a
 WHERE p.proname = 'admin_platform_health' AND a.grantee <> p.proowner;
-- expect exactly one row: traced_admin | EXECUTE
SELECT has_function_privilege('app_user', 'admin_platform_health()', 'EXECUTE') AS app_user,     -- f
       has_function_privilege('anon', 'admin_platform_health()', 'EXECUTE') AS anon,             -- f
       has_function_privilege('authenticated', 'admin_platform_health()', 'EXECUTE') AS authed;  -- f

-- output: aggregates only (keys db_size_bytes, max_connections, connections_by_state, longest_active_query_seconds,
-- oldest_idle_in_transaction_seconds, statements, jobrunr)
SELECT jsonb_object_keys(admin_platform_health());
SELECT admin_platform_health() -> 'jobrunr';
```

Admin tables:

```sql
SELECT relname, relrowsecurity, relforcerowsecurity FROM pg_class
 WHERE relname IN ('admin_tenant_flags', 'admin_alert_state');            -- t, t for both
SELECT has_table_privilege('app_user', 'admin_alert_state', 'SELECT'),    -- f
       has_table_privilege('app_user', 'admin_tenant_flags', 'SELECT');   -- f
```

## Post-deploy checks (admin.tracedtech.com, signed in)

1. **Merchants** — the page loads; tiles add up to the merchant count; the Signups tab and Demo leads tab load with
   masked contact details; Reveal on a demo lead asks for a passkey.
2. **Health** — four tiles (Shopify webhooks, Bosta, Background jobs, Database). Jobs must NOT be grey (grey = the
   hatch couldn't read JobRunr — check the hatch query above). "Every merchant" lists every tenant; a row that says
   "unavailable" is logged as `admin health read unavailable tenant=…` (exception class only).
3. **Stock sync** — the list loads; open one merchant: failing SKUs / locations / drift. A merchant with no completed
   Main reconcile sweep says "Drift not available".
4. **Flags** — open The Snouts' merchant page → Flags → tick **Test account** and **Ignore in health checks** → Save.
   Health then lists The Snouts under "ignored in health checks" (collapsed, at the bottom) and never reads it.
5. Audit log: `merchants_list`, `health_view`, `stock_sync_view`, `tenant_flags_changed` rows for the founder, no PII
   in details.

## Turn the founder alerts on

Only after step 4 (so The Snouts' noise never e-mails):

```
# ~/traceability/.env
ADMIN_ALERTS_ENABLED=true
```

`docker compose -f deploy/docker-compose.yml up -d --force-recreate app` (env changes need a recreate, not restart).
Within 2 minutes the `admin-founder-alerts` recurring job (every 2 min UTC) runs; Health → "Founder alerts" shows
"E-mails on". Each founder gets ONE e-mail per run carrying every new notice (firing, still firing every 2 h, resolved
once) — rule, merchant name and numbers only; a burst of rules is one e-mail per founder, not one per rule. Each send
takes a slot of the shared `MailSendLimiter` (2 / s, shared with billing mail).

Delivery failures (Resend rate limit / quota / refused / connection): logged as
`founder alert email not sent admin=<id> notices=<n> (<reason>) — retried next run`; that founder's notice stays pending
in `admin_alert_state` (`pending_notice`, `notice_sent_to`) and is retried on the next run, the other founders still get
theirs and are never e-mailed twice. `last_notified_at` is the time the e-mail really went out. Stuck notices:

```sql
SELECT rule_key, tenant_id, pending_notice, pending_since, cardinality(notice_sent_to) AS founders_done
  FROM admin_alert_state WHERE pending_notice IS NOT NULL;
```

Rules (constants in `admin.platform.HealthThresholds`): Shopify webhook stall > 5 min · job server heartbeat > 2 min
(or no server) · > 10 FAILED jobs in 15 min · connections > 80 % of max · a disconnected store still receiving
webhooks (compliance / uninstall topics and the first 5 min left out) · Bosta poll > 30 min old for a tenant that needs
polling (active account, key not known bad, an open Bosta shipment). Known Bosta noise (rate limit / 429 / not found /
duplicate) is left out of the error counts — `admin.platform.BostaErrorNoise`.

Turn off: `ADMIN_ALERTS_ENABLED=false` + recreate. Open rows stay in `admin_alert_state`; nothing else changes.

## Rollback

Code rollback to the A2b image is safe: V282 / V283 only add objects the old code never reads. Do not drop them by hand.

## Rollout result (2026-12-06)

Deployed ~01:52 Cairo, main a04a9bd3. Prod checks:

- V282 / V283 applied, success.
- Hatch #19: owner postgres, SECURITY DEFINER, search_path fixed; EXECUTE only traced_admin (+ Supabase `service_role`,
  same as hatch #18); app_user / anon / authenticated can't execute; the `jobrunr` section is populated.
- `admin_tenant_flags` + `admin_alert_state`: RLS + FORCE, traced_admin only.
- demo_leads `admin_read`: SELECT, traced_admin only.
- Pages work but are slow (Merchants / Health / Stock sync loop per tenant on every load, 122 tenants) — follow-up in
  docs/PROGRESS.md.

Still pending: flag The Snouts (Test account + Ignore in health checks) in the UI, then turn the founder alerts on
(section above).
