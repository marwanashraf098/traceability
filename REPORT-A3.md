# Super admin A3 — report (branch `admin-a3`, NOT merged)

ClickUp 123ru7v4683 (epic 123ru7v3bxy). Worktree `~/Documents/traceability-admin-a3`, from origin/main 61c3f395.

**Migration numbers:** V281 is already used by the unmerged local branch `feat/portal-title-refunds-off-block-cheaper`
(`V281__portal_title_refunds_block_cheaper.sql`), so A3 uses **V282 + V283** and skips V281. Whichever of the two
branches merges SECOND must check Flyway order: if A3 reaches prod first, V281 would be applied out of order and
Flyway refuses it by default — renumber the portal branch's V281 to the next free number (or merge the portal branch
first). The migration-count tests here say 280 files (V1–V282 minus V38 and V281); they need a bump when either merges.

## A3a — Merchants list

**Built**
- `GET /admin-api/merchants` returns one row per tenant: name, signed up, couriers (Bosta / other couriers), Shopify state
  (connected / disconnected + `disconnected_at` + `disconnect_reason`, from the existing `stores` columns, no new column),
  activity status, last activity, pieces, % barcoded, % packed in Traced over 30 days (orders shipped in 30 days that had a
  `pack` piece event), open portal requests, founder flags and hint badges. Each tenant is read under
  `TenantContext.runAs` on app_user with RLS, with a 5 s statement_timeout per tenant. A failing tenant shows
  "unavailable" on its own row. Results are cached for 60 s and the tenant list comes from `admin_tenant_list()` (#18).
- `ActivityStatus` is a pure class with named constants (ACTIVE_WINDOW 7 d, QUIET_AFTER 14 d, JUNK_AFTER 14 d). The
  precedence is documented in the class: Test → Shopify disconnected → Active → Went quiet → Receiving → Integrated only →
  Signed up only. A tenant counts as Test if it is flagged is_test, is_demo, or a simulated-courier tenant.
- `GET /merchants/signups` lists tenants newest first with a masked owner email/phone. Reveal goes through the existing
  `/admin-api/reveal` (entity `user`) with a step-up.
- `GET /merchants/demo-leads` lists leads newest first, masked, up to 500. `POST /merchants/demo-leads/{id}/reveal`
  (name / email / phone) needs a step-up and is audited as `reveal` without the value.
- Hints are read-only badges and never trigger an action:
  - Same owner email, owner phone or shop domain across tenants. These are compared through an HMAC with a per-process
    random key, so no plaintext is kept in the cache.
  - Test-like name.
  - Signed up more than 14 d ago with no activity.
- `admin_tenant_flags` (V282): `GET` / `PUT /merchants/{id}/flags`, editable from the list and from the merchant 360
  page. Each change writes one `tenant_flags_changed` audit row with before/after for is_test / ignore_in_health. The
  note is recorded only as "note changed", never its text. Flags are read fresh on every load, so an edit shows at once.
- Every list load writes one `merchants_list` audit row with {view, rows, unavailable} and no PII.
- Record pages are now titled by the record type (Order / Piece / AWB / Merchant) instead of "Search".
- Frontend: `merchants.tsx` (tabs, status tiles that filter, name filter, sortable columns, "hide test & junk", hint
  badges, inline flags editor), `flags.tsx` (shared with the merchant 360), Merchants marked ready in the nav, and audit
  labels for the new actions.

**Migration V282** (`V282__admin_a3_tenant_flags.sql`, additive)
- `admin_tenant_flags`: PK tenant_id → tenants ON DELETE CASCADE; `note ≤ 500` CHECK; `updated_by` → admin_users.
- RLS ENABLE + FORCE, policy `admin_only` TO traced_admin. SELECT / INSERT / UPDATE to traced_admin; REVOKE ALL from
  PUBLIC, app_user, anon and authenticated. No rows are seeded.
- **demo_leads (pre-approved):** `GRANT SELECT (id, name, email, phone, source, consented_at, created_at) ON demo_leads
  TO traced_admin`. The `ip` column is not granted and no write is granted. **Deviation to note:** demo_leads is RLS +
  FORCE with an INSERT-only policy (V259), so the column grant alone returns zero rows. I added one policy,
  `admin_read ON demo_leads FOR SELECT TO traced_admin USING (true)`. It is a policy, not a grant, and it widens nothing
  beyond the approved SELECT.

**Tests added**
- `ActivityStatusTest` (14): every status, the window edges and precedence.
  - Revert checks: disconnected moved below active → p2 red; quiet window swapped → q2 red; receiving ignoring activity →
    r2 red.
- `AdminMerchantsHttpAppUserTest` (8): runs the whole app as app_user with the admin pool as traced_admin. Covers
  statuses + numbers, masking + hints, flags (403 without CSRF; the audit row has no note text), demo leads + reveal
  step-up, one audit row per load, one tenant unavailable while the page stays 200, the 60 s cache, and grants.
  - Revert checks (all red, then restored): owner email unmasked → m2; flags taken from the cache → m3; note text in the
    audit → m3; per-tenant catch removed → m1 + m6; demo-lead step-up removed → m4.
- `AdminA3SchemaTest` (4): RLS forced with traced_admin-only policies; no privileges for any other role; traced_admin
  has exactly S/I/U; the demo_leads column grant excludes ip and is read-only.
- Frontend `merchants.test.tsx` (7): rows, tile filter, name filter, sort, flags PUT with CSRF, signups reveal, demo-lead
  reveal, record titles, and merchant 360 flags.

**Existing tests changed**
- `MigrationSmokeTest` 279 → 280 and `NotTracedBackfillTest` 224 → 225 (pre-approved bumps).
- `adminApp.test.tsx` (approved): the "Soon" count drops as slices land, and the coming-soon click moves to Actions.

**Green:** the above, plus AdminSchemaTest, AdminEndpointCoverageTest (discovers the new endpoints), RlsTableCoverageTest,
NoPublicRoleGrantsTest, AdminRecordsHttpAppUserTest and AdminSearchHatchTest, and all admin frontend tests.

**Notes**
- `review-tenant-reset.sql` deletes every row with a `tenant_id` of that tenant, so it also clears that tenant's flags.
  This is harmless; re-flag after a reset.
- "% barcoded" = order lines in the last 30 days that carry an allocation. "% packed in Traced" = orders shipped in the
  last 30 days that have a `pack` piece event.

---

## A3b — Platform health + founder alerts

**Built**
- **Hatch #19 `admin_platform_health()`** (V283), built exactly as pre-approved: `RETURNS jsonb`, plpgsql STABLE
  SECURITY DEFINER, `SET search_path = pg_catalog, public`, owned by postgres (BYPASSRLS check in the migration),
  `REVOKE ALL FROM PUBLIC` (+ app_user / anon / authenticated), `GRANT EXECUTE TO traced_admin` only. It returns
  aggregates only: db size, max_connections, connections by state (client backends), longest active query age and
  oldest idle-in-transaction age (seconds, no query text), pg_stat_statements top 10 by mean, and JobRunr data
  (servers, newest heartbeat age, jobs by state, FAILED in 1 h / 24 h, top 5 failing signatures as class.method with no
  arguments; `jobAsJson` is never read). Each part is in its own `BEGIN … EXCEPTION → null` block. Missing JobRunr
  tables or a missing pg_stat_statements return null, never an error. Registered as #19 in CLAUDE.md (count now
  "Eighteen … 16 SQL hatches … adding a twentieth") and in `docs/blueprint.md` §16.1.
- **Per-tenant health** (`TenantHealthFacts`, runAs + RLS, read-only transaction, 5 s per tenant, through the A3a loop
  and 60 s cache; `ignore_in_health` tenants are never read):
  - Shopify webhooks received vs processed in the last 15 m / 1 h, failures, and oldest unprocessed. Counted through
    the existing `processed_at` / unprocessed-partial indexes.
  - Bosta errors in the last hour (failed `webhook_events` from bosta / bosta_poll / bosta_poll_discovery plus
    `bosta_discovery_failures`) minus the noise list.
  - Bosta poll staleness.
  - Disconnected stores that are still receiving webhooks.
- **Health page** (`GET /admin-api/health`, full session, one `health_view` audit row with counts only):
  - Four tiles: Shopify, Bosta, Jobs, Database, each green / amber / red, or grey when the data is unknown.
  - A needs-attention list and a founder-alerts list (firing alerts, plus alerts resolved in the last 24 h).
  - A table of every merchant, then the database and jobs details (slowest queries under a `<details>`).
  - Ignored merchants listed collapsed at the bottom.
- **Founder alerts**:
  - `FounderAlertsJob`: `@Recurring` `*/2 * * * *`, UTC, retries 0, running on the admin datasource.
  - `FounderAlerts` evaluates the six rules from `HealthRules` against a fresh read. Thresholds are constants in
    `HealthThresholds`.
  - `admin_alert_state` holds one row per (rule, tenant), using a COALESCE unique index for platform rules.
  - E-mails go to every active admin_user through the existing `AdminMailer` → `EmailGateway`: once on fire, every
    2 h while firing, once on resolve.
  - An e-mail carries the rule, status, merchant name and numbers. It never includes a shop domain, payload or error
    text.
  - An alert never resolves on missing data. An unreadable tenant or platform part leaves its row alone. An alert on a
    tenant newly flagged ignore_in_health resolves quietly.
  - Kill switch: `ADMIN_ALERTS_ENABLED` (default false). When it is off, the job does nothing.

**Files**
- `V283__admin_a3_platform_health.sql`
- `admin/platform/{HealthThresholds, BostaErrorNoise, TenantHealthFacts, HealthRules, PlatformHealthService, FounderAlerts, FounderAlertsJob, AdminHealthController}.java`
- `AdminMailer.notifyAlert` (a refactor of the private send; `notifyAllAdmins` is unchanged)
- `application.yml` `traced.admin.alerts.enabled`
- Frontend: `health.tsx`, `api.ts` (health types), `shell.tsx` (Health nav ready)

**Grants**
- EXECUTE on hatch #19 to traced_admin.
- `admin_alert_state`: SELECT / INSERT / UPDATE to traced_admin only, with RLS + FORCE and a traced_admin-only policy.
- Nothing else.

**Deviations**
1. The hatch has one extra key, `jobrunr.failed_last_15m`, inside the pre-approved JobRunr block. The alert rule
   "FAILED jobs > 10 in 15 min" needs it, and it is the same aggregate as the 1 h / 24 h counts.
2. JobRunr's timestamp columns hold UTC wall time, so the hatch compares them with `now() AT TIME ZONE 'UTC'`.
   Comparing with `now()` would be off by the session's offset (2 h in Cairo). `h4` pins this.
3. No Bosta noise list existed in the code, so I created one: `admin.platform.BostaErrorNoise` (rate limit / 429 / too
   many requests / not found / 404 / duplicate), as the spec allowed.
4. A "stale Bosta poll" applies only to a tenant that needs polling: an active account whose key isn't known bad
   (`BostaKeyHealth.knownBadSql`) and which has a non-terminal Bosta shipment. Its age is the newest
   `shipments.last_polled_at` among those shipments. The status poll skips every other tenant, so for them "stale"
   would be noise.
5. "Disconnected store still receiving" leaves out compliance / uninstall / scopes topics and the first 5 min after the
   disconnect, because Shopify sends those after any disconnect.
6. The owner of hatch #19 needs `pg_read_all_stats` to see other roles' query ages and statements. On Supabase,
   postgres can't grant that to traced_admin, so the hatch is the only way the panel reads them. The migration prints a
   NOTICE if postgres itself isn't a member; the parts then cover postgres's own sessions only, without failing. The
   runbook has the check.

**Tests added**
- `AdminPlatformHealthHatchTest` (6): function shape; EXECUTE traced_admin only (42501 for app_user); key allowlist at
  every level; a missing JobRunr table → null; UTC wall time from a Cairo session; signatures cut, arguments never
  returned; traced_admin can call it; statements entry allowlist.
  - Revert checks: EXECUTE also granted to app_user → h2 red; argument list kept → h4 red; `now()` instead of UTC → h4
    red. Removing only the `to_regclass` guard stayed green: the part's own `EXCEPTION → null` block already returns
    null. A second mutation (guard AND exception block removed) is in the A3c revert run below.
- `HealthRulesTest` (12): each rule at its threshold edge; unknown → no firing (reported as unknown); the noise SQL; the
  e-mail lines.
  - Revert checks: stall compared to the watch level → w2 red; connections ≥ 60 % → c1 red; Bosta rule fires when no
    poll is needed → b3 red (plus six others, whose fixtures then also fire it).
- `AdminHealthHttpAppUserTest` (7): the whole app as app_user, admin pool as traced_admin, alerts on.
  - The page: tiles, per-tenant numbers, noise left out, disconnected store with topics and grace left out, an ignored
    tenant never read, a broken tenant "unavailable", platform keys allowlisted, one audit row.
  - The alerts: fire + e-mail with no shop domain, payload or error text; quiet while firing; re-notify after 2 h;
    resolve once; an unknown tenant kept open; an ignored tenant resolved quietly; kill switch (-1, no row, no
    e-mail); app_user 42501 on `admin_alert_state`.
  - Revert checks: ignore skip removed → a0, a1, a4 red; re-notify interval removed → a2, a3, a4 red; unknown-tenant
    guard removed → a4 red; kill switch ignored → a5 red.
- Frontend `health.test.tsx` (1): tiles + levels, needs-attention items, alerts (numbers without thresholds, firing /
  resolved), ignored collapsed, database / jobs block.

**Existing tests changed**
- `MigrationSmokeTest` 280 → 281 and `NotTracedBackfillTest` 225 → 226 (pre-approved).
- `AdminA3SchemaTest` (A3a's, my own): `admin_alert_state` added to its table list.
- `adminApp.test.tsx` 'Soon' count 6 → 5 (approved).
- **`BazarSellersTest.noNewSecurityDefinerHatch`**: `admin_platform_health` added to the definer allowlist with a #19
  comment. You approved this in this session.
