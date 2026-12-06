# Super admin A3p — Merchants / Health / Stock sync fast (background snapshot)

**Status: MERGED (main bd6fd28e) + DEPLOYED 2026-12-06 ~23:44 Cairo.** Result: V284 applied; RLS + FORCE, policy
`admin_only` → traced_admin only (+ Supabase `service_role`, as the other admin tables); app_user / anon /
authenticated can't read it; first run 23:46 — 123 tenants, 0 errors (quiet 59 / active 52 / dormant 12); no
e-mails, phones, tokens or shop domains in `metrics`; pages fast. Follow-up: 52 active and a ~2 min first run (see
docs/PROGRESS.md, known follow-ups). Ships alone, before A4a. ClickUp 123ru7v47hm.

The three pages and the founder alerts' per-tenant rules stop looping over every tenant on each load. One recurring
job (`admin-tenant-snapshot`, every 5 min, UTC) computes each tenant's facts with the SAME A3 readers (under
`TenantContext.runAs` + RLS on app_user) and writes them to one admin-owned table; the pages read that table in one
SELECT. Nothing writes tenant data, nothing calls Shopify or Bosta, no new hatch, no new dependency.

## Migration

| Version | File | What |
|---|---|---|
| V284 | `V284__admin_a3p_tenant_snapshot.sql` | `admin_tenant_snapshot` (tenant_id PK → tenants ON DELETE CASCADE, computed_at, tier, metrics jsonb, error): RLS + FORCE, policy TO traced_admin, SELECT / INSERT / UPDATE / DELETE to traced_admin only; REVOKE ALL from PUBLIC / app_user / anon / authenticated |

Additive only: one new empty table, no index beyond its PK, no backfill, no lock on a hot table (`lock_timeout 5s`
on the FK's share lock of `tenants`).

Prod is at V283 (A3, checked after the A3 deploy 2026-12-06; PR #17 deployed after it adds no migration). V284 was
re-checked free on origin/main right before the merge.

## Before the deploy

Nothing to set. There is no switch: the job runs whenever the admin panel is configured (`AdminDb.available()`); on
an environment without the admin panel it does nothing.

Optional property (default shown): `traced.admin.snapshot.startup-grace-seconds=600` — how long after a restart the
`snapshot_stale` rule stays "unknown" (the job needs a run or two first).

## Deploy

App-only `--no-cache` rebuild + nginx restart (reference_prod_deploy). Flyway applies V284. Confirm:

```sql
SELECT version, success FROM flyway_schema_history WHERE version = '284';
```

## Grant checks (run as postgres)

```sql
SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE oid = 'public.admin_tenant_snapshot'::regclass;
-- t | t
SELECT grantee, privilege_type FROM information_schema.role_table_grants
 WHERE table_name = 'admin_tenant_snapshot' AND grantee <> 'postgres' ORDER BY 1, 2;
-- exactly: traced_admin DELETE / INSERT / SELECT / UPDATE
SELECT has_table_privilege('app_user', 'admin_tenant_snapshot', 'SELECT') AS app_user,          -- f
       has_table_privilege('anon', 'admin_tenant_snapshot', 'SELECT') AS anon,                  -- f
       has_table_privilege('authenticated', 'admin_tenant_snapshot', 'SELECT') AS authed;       -- f
SELECT polname, polroles::regrole[] FROM pg_policy WHERE polrelid = 'public.admin_tenant_snapshot'::regclass;
-- admin_only | {traced_admin}
```

## Post-deploy checks

1. **First run within ~5 min.** A run is enqueued at startup, then every 5 min. In the app log:
   ```
   admin snapshot timing run force=false tenants=122 computed=122 active=… dormant=… quiet=… skipped=0 identity=0 failed=0 ms=… slowest=[…] groups={…}
   ```
   Then:
   ```sql
   SELECT tier, count(*), max(computed_at), count(*) FILTER (WHERE error IS NOT NULL) AS with_error
     FROM admin_tenant_snapshot GROUP BY tier;
   SELECT count(*) FROM tenants t WHERE NOT EXISTS (SELECT 1 FROM admin_tenant_snapshot s WHERE s.tenant_id = t.id);  -- 0
   ```
   `failed > 0` / rows with `error`: the WARN line `admin snapshot <section> read unavailable tenant=… (<Exception>)`
   names the tenant and the exception class only. That tenant's page row says "unavailable", as in A3.
2. **Later runs** compute the active tenants every run and skip the rest until due (dormant 30 min, quiet 60 min):
   `computed` ≈ active count, `skipped` ≈ the rest. The first run after a restart also logs `identity=N` — the
   in-memory owner / shop directory being refilled for tenants that weren't due.
3. **Pages.** Merchants, Health and Stock sync each show "Updated N min ago" (Health adds "platform numbers at most
   30 s old"). A brand-new signup shows "computing…" until the next run. Timings in the log, per load:
   ```
   admin endpoint timing view=merchants ms=…   (also view=signups / view=health / view=stock)
   ```
   Target: < 500 ms each with a warm snapshot.
4. **Refresh now.** On a merchant's page ("Merchants / Health / Stock sync numbers: updated … · Refresh now")
   recomputes that merchant inline. On a list page it queues a full run; a second click within 2 min (any founder)
   says "Every merchant was refreshed less than 2 minutes ago". Each is one `admin_audit_log` row `snapshot_refresh`
   (`scope` tenant + tenant id, or `scope` all):
   ```sql
   SELECT action, details, created_at FROM admin_audit_log WHERE action = 'snapshot_refresh' ORDER BY created_at DESC LIMIT 5;
   ```
5. **Alerts** (only if `ADMIN_ALERTS_ENABLED=true`). The 2-minute job still reads hatch #19 fresh; tenant rules use a
   tenant's row only while it is ≤ 10 min old. A new rule `snapshot_stale` (platform) fires when any non-ignored
   tenant's row is missing or older than its tier allows (active > 10 min, dormant > 40 min, quiet > 70 min) — i.e.
   the snapshot job stopped. The log line `admin alerts timing run ms=…` should now be well under a second.

## If something is wrong

- **Pages show "computing…" for everyone / `snapshot_stale` firing:** the job isn't running. Check JobRunr's dashboard
  for `admin-tenant-snapshot` and the log for `admin snapshot run failed (…)` / `admin snapshot run skipped: the
  previous run is still going` (a run longer than 5 min — look at `slowest=[…]`). Pages keep working on the last rows.
- **Rollback:** the previous image (A3, main 47d38c3e) ignores the table — no down migration needed. The table can
  stay; drop it only together with removing V284 from history in a reviewed ops script (never by hand).

## What changed for founders (behaviour)

- Numbers can be up to 5 min old for active merchants (30 / 60 min for dormant / quiet ones); each page says how old.
- Merchants flagged **Test account** or **Ignore in health**: the snapshot reads only their cheap facts — no
  last-30-days "packed in Traced" / "barcoded" numbers (shown "—"), Stock sync row "not checked". The live per-merchant
  pages (merchant 360, stock drill-down) are unchanged.
- Owner e-mail / phone (masked) and shop domains come from the job's memory, refilled after a restart by its first run.
