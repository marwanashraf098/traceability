# Super admin A4a — actions + tenant purge: rollout

ClickUp 123ru7v4fja (epic 123ru7v3bxy). Migration V292. Hatch #20 (`admin_purge_preview` + `admin_purge_execute`).

**Status: DEPLOYED 2026-12-11 ~22:30 Cairo (prod V292). §2 checks and the §3 rehearsal PASSED the same night** (results at
the end of §3).

Nothing here sends anything to a merchant. The Arabic message on the purge's done screen is copy only.

## 0. Before the deploy

- `admin_purge_row_limit()` and the execute `statement_timeout` are set from the prod-sized rehearsal
  (REPORT-A4A.md, "D7 rehearsal"). Re-check them if a much larger tenant has appeared since.
- Fetch first: V292 must still be free on main AND prod (2026-12-11: main at V291, prod at V290). List the last 3 migrations before merging.

## 1. Deploy

Normal app deploy (`reference_prod_deploy`). Flyway applies V292. It refuses to run unless the migrating role is
BYPASSRLS / superuser (postgres on prod).

## 2. Hatch check (psql as postgres, read-only)

```sql
-- 1. Both functions are SECURITY DEFINER, owned by a BYPASSRLS role, with a fixed search_path.
SELECT p.proname, p.prosecdef, r.rolname AS owner, r.rolbypassrls OR r.rolsuper AS owner_bypasses, p.proconfig
  FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner
 WHERE p.proname IN ('admin_purge_preview', 'admin_purge_execute');
-- expect: 2 rows, prosecdef = t, owner_bypasses = t, proconfig = {search_path=pg_catalog, public}

-- 2. EXECUTE: traced_admin only (and the owner).
SELECT p.proname, CASE a.grantee WHEN 0 THEN 'PUBLIC' ELSE pg_get_userbyid(a.grantee) END AS grantee
  FROM pg_proc p, LATERAL aclexplode(p.proacl) a
 WHERE p.proname IN ('admin_purge_preview', 'admin_purge_execute') AND a.privilege_type = 'EXECUTE';
-- expect: traced_admin + postgres only. Never PUBLIC, app_user, anon, authenticated.

-- 3. The backup table is postgres-only.
SELECT grantee, privilege_type FROM information_schema.role_table_grants
 WHERE table_schema = 'ops_backup' AND table_name = 'tenant_purge_rows';
-- expect: postgres only.

-- 4. admin_action_runs: RLS + FORCE, traced_admin SELECT / INSERT / UPDATE, nobody else.
SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE oid = 'public.admin_action_runs'::regclass;
SELECT grantee, string_agg(privilege_type, ',' ORDER BY privilege_type)
  FROM information_schema.role_table_grants WHERE table_name = 'admin_action_runs' GROUP BY grantee;

-- 5. Coverage: every tenant table is in the purge list (empty = good).
SELECT c.relname FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'tenant_id'
 WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r'
   AND c.relname <> ALL (admin_purge_tables() || admin_purge_kept_tables());

-- 6. The billing_events guard still refuses a plain delete.
BEGIN; DELETE FROM billing_events WHERE false; ROLLBACK;   -- no row, no error
BEGIN; SET LOCAL traced.purge_run = '00000000-0000-0000-0000-000000000000';
DELETE FROM billing_events WHERE id = (SELECT id FROM billing_events LIMIT 1); ROLLBACK;
-- expect: ERROR billing_events is append-only (DELETE refused)
```

## 3. Rehearsal on prod — a throwaway signup

1. Sign up a fresh test account on prod (web signup, a `@tracedtech.com` address you control, merchant name e.g.
   `A4A Rehearsal 2026-12-xx`). Don't connect Shopify or Bosta. Receive a few pieces so there is data.
2. Admin panel → Actions → **Delete merchant**. Find it by the owner email. Check that it is the right account (created
   date, no shop), and that the duplicate hints are what you expect.
3. Checks: everything passes except **Signed out**. Use **Sign everyone out…**, type the name, confirm with the
   passkey. Both founders get a "Sign everyone out · Done" email with ids and counts only.
4. Wait for the 30-minute countdown. Re-open the account: every check passes. Note the row count and backup size.
5. Continue → dry run. Type the merchant name, confirm with the passkey. Expect **Done** within seconds, and both
   founders e-mailed ("Delete merchant · Done").
6. Verify (psql as postgres):

   ```sql
   SELECT status, executed_at, result ->> 'total_rows', result ->> 'backup_rows', result ->> 'elapsed_ms'
     FROM admin_action_runs WHERE tenant_id = '<id>' ORDER BY created_at;
   SELECT count(*) FROM tenants WHERE id = '<id>';                               -- 0
   SELECT count(*) FROM ops_backup.tenant_purge_rows WHERE tenant_id = '<id>';    -- = backup_rows
   SELECT action, created_at FROM admin_audit_log WHERE details ->> 'tenantId' = '<id>' ORDER BY created_at;
   ```

   Also check that the JobRunr heartbeat is fresh and nothing else slowed down
   (`feedback_prod_heavy_queries`).
7. Sign in as the rehearsal owner: it must fail (no such account).

**Result (2026-12-11, tenant `5a7158ff-dc8f-4302-915c-069678be7eb2`): PASSED.** sign_out 23:09 (1 user deactivated);
purge 23:41 after the 30-minute wait, done in 3.0 s; 11 rows deleted across 10 tables = 11 backup rows; the
`billing_events` row deleted (the D2 trigger path works); a sweep of every public table with `tenant_id` found 0 rows
(only `admin_action_runs` kept, by design); audit find / draft / confirm / done for both runs. §2 also passed:
preview / execute DEFINER, owner postgres, search_path fixed, EXECUTE traced_admin only, helpers not definer, 19
definer functions, `ops_backup.tenant_purge_rows` unreachable by app_user / traced_admin / anon, admin_action_runs +
trial-claim tables RLS + FORCE.

## 4. A real purge

**Before each real purge:** check the tenant's total row count against `admin_purge_row_limit()` (150,000), and that
it has never paid. Both are read-only checks.

Use the same flow. Refusals are deliberate. Never get around them with SQL:

| Check | What to do |
|---|---|
| Shopify app still installed | Ask the merchant to uninstall Traced from Shopify (a deleted store passes). |
| Never paid | **Refused for good.** A paying merchant is never purged. The later "anonymise paid merchant" action keeps billing records. |
| Courier work / open queues / Shopify writes | Wait for them to finish or settle, then re-open the account. |
| Within size limit | Use the manual script (`scripts/ops/`, reviewed per case), not this action. |
| Coverage | A table added after V292 isn't in `admin_purge_tables()`. That needs a migration first. |

## 5. Backups

`ops_backup.tenant_purge_rows` keeps each purge for 30 days. `TenantPurgeBackupCleanupJob` (04:40 Cairo) deletes it,
and the run history shows "Backup deleted on …". To restore a mistaken purge within 30 days, ask for a reviewed restore
script. The backup is jsonb per row, without secret columns (tokens, password hashes, encrypted credentials), so
connections must be redone by the merchant.

## Rollback

The code can be rolled back to before A4a. V292 stays: its tables and functions are additive. The `billing_events`
trigger keeps refusing everything except a hatch-#20 purge, so it is safe with older code.
