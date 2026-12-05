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

---

## A3c — Shopify stock sync (read-only)

**Built**
- **`StockSyncFacts`** (runAs + RLS, read-only transaction, 5 s per tenant). It reads stored data only and never calls
  Shopify.
  - **Pushes.** For `shopify_inventory_adjustments` (legacy backlog left out), it counts four kinds:
    - failed: definite failures;
    - ambiguous: `failed_ambiguous`, or failed with failure_class `ambiguous` (these are never re-sent);
    - waiting: queued / pending;
    - gave up: `IncrementRecoveryRules.GAVE_UP_SQL`.

    It counts the same way, minus gave up, for the batch pushes in `transfer_shopify_syncs`, `plan_hold_shopify_syncs`
    and `stock_take_shopify_syncs`. Each count comes with its oldest age, plus the newest error across all of them:
    source, class, and the message cut to 160 chars on one line.
  - **Held / setup.** `IncrementRecoveryRules.holdReason` (THE hold rule, never re-derived) and `setupProblem`.
  - **Sync on/off.** The active store's `shopify_inventory_sync_enabled`.
  - **Locations.** Every non-archived location. A problem is flagged when the main warehouse isn't linked (or its link
    errored), or when any linked location's Shopify state is inactive / deleted. Other unlinked locations are not
    flagged: Traced writes only to the main warehouse.
  - **Drift.** Drift was NOT "not available". Traced already stores Shopify's on-hand / available per SKU in
    `main_reconcile_diffs`, written by every Main reconcile sweep. Drift is therefore the latest COMPLETED sweep's rows
    with a difference (or a confirmed / damaged_only status): Traced target vs Shopify on-hand / available / damaged,
    with the run time. Variant runs and running sweeps are ignored. A merchant with no completed sweep shows "Drift not
    available" (s3). No fetching was added.
- **`StockSyncService` / `AdminStockController`:**
  - `GET /admin-api/stock` gives one row per merchant (cross-tenant loop, 60 s cache) with a level:
    - off: sync off or no store;
    - red: an unconfirmed push, gave up, held, or the main warehouse not linked;
    - amber: failures, a push waiting over 1 h, a location problem, or confirmed drift;
    - green: everything else.
  - `GET /admin-api/stock/{tenantId}` is the drill-down: failing SKUs (per-unit claims plus the variants of failing
    batch pushes, from their `deltas` keys; unconfirmed first; ≤ 100), failing batch pushes (≤ 25 per kind), locations,
    and drift rows (≤ 200, largest difference first).
  - An unknown tenant gives 404; a value that isn't a uuid gives 400.
  - Each load writes one `stock_sync_view` audit row: `{view: list, tenants, unavailable}` or
    `{view: merchant, tenant}`, with no SKU or error text.
  - No retry button (A4).
- **Frontend `stock.tsx`:**
  - Summary tiles that filter (Problem / Watch / In sync / Sync off).
  - The merchant table (state + held / setup reason, failed / unconfirmed / waiting, oldest failure, main warehouse,
    drift, last error).
  - The drill-down (facts, failing SKUs, batch pushes, locations, drift, or "Drift not available").
  - The "Stock sync" nav item is now ready.

**Files**
- `admin/stock/{StockSyncFacts, StockSyncService, AdminStockController}.java`
- Frontend: `stock.tsx`, `api.ts` (stock types + calls), `shell.tsx`

**Migrations / grants:** none. Every read runs as app_user under the tenant's RLS.

**Tests added**
- `AdminStockSyncHttpAppUserTest` (5): the whole app as app_user, admin pool as traced_admin.
  - s1: list levels (sync red with counts, held NEEDS_REAUTH, inactive LOCATION_INACTIVE + location problem, off), the
    legacy failure not counted, the last-error source, one audit row.
  - s2: drill-down SKU order + cut error, batch push, locations, drift from the latest completed sweep only.
  - s3: no sweep → drift null.
  - s4: 404 / 400.
  - s5: nothing written (row counts of every source table unchanged) and no ShopifyGateway / token-provider
    interaction.
  - Revert checks: ambiguous without the failure_class branch → s1 + s2 red; legacy counted → s1 red; latest run not
    restricted to completed sweeps → s1 + s2 red; hold ignored in the level → s1 red.
- `AdminPlatformHealthHatchTest`, carried over from A3b: removing the `to_regclass` guard AND the part's exception
  block → h3 red.
- Frontend `stock.test.tsx` (2): list rows / states / drift text / last error, the state filter, the drill-down
  sections, no POST / PUT and no retry button; "Drift not available".

**Existing tests changed:** `adminApp.test.tsx` 'Soon' count 5 → 4 (approved).

**Green:** AdminEndpointCoverageTest (discovers /stock and /stock/{tenantId}), RecurringJobZonesTest,
RlsTableCoverageTest, NoPublicRoleGrantsTest, AdminSchemaTest, AdminA3SchemaTest, MigrationSmokeTest,
NotTracedBackfillTest, AdminPlatformHealthHatchTest, and all 8 admin frontend test files.

---

## Finish — full suites (2026-12-05)

**Backend** (`mvn -o test`, 3 forks, at c26b5288): 5886 run, 3 failures, 0 errors, 4 skipped.

| Red | On the known list? | Why |
|---|---|---|
| ExchangeBackfillTest | yes | expected red |
| ShopifyNativeReturnsMirrorTest.z1 | yes | pre-existing, date-dependent |
| **MigrationVersionGuardTest.every_migration_version_is_used_exactly_once_with_no_unexplained_gap** | **no, caused by A3's numbering** | "a migration version is skipped: [281]". A3 took V282 / V283 because V281 belongs to the unmerged branch `feat/portal-title-refunds-off-block-cheaper`, as the spec asked. The gap closes the moment that branch is on main. Not a code problem, and I did not edit the test. **Merge the V281 branch first** (or tell me to renumber A3 to V281 / V282 if that branch is to wait). |

Nothing else is red. AdminMerchantsHttpAppUserTest, AdminHealthHttpAppUserTest, AdminStockSyncHttpAppUserTest,
AdminPlatformHealthHatchTest, AdminA3SchemaTest, HealthRulesTest, ActivityStatusTest, BazarSellersTest and every
guard test are green.

**Frontend:** `tsc`, `vite build` and `vite build --config vite.admin.config.ts` are OK. `vitest run`: 322 files /
2711 tests green.
- Two earlier runs happened while the backend suite was using the machine. Each had 1–2 different timing-based reds:
  bazarB6c "no answer: Complete is re-sent…", then bazarC1 "network failure: Checking…" and printJobs "progress…".
  Each was green alone (bazarB6c 3 / 3), and the full run on a quiet machine was all green.
- A3 changes no file those tests touch. I'm noting them as load flakes, not as A3 reds.

## Not done / for you

- **Not merged** (as asked).
- `MigrationVersionGuardTest`: merge order (above).
- Deploy: `docs/runbooks/admin-a3-rollout.md`. It covers the hatch #19 check SQL, the `pg_read_all_stats` check for the
  hatch owner, the post-deploy checks, flagging The Snouts in the UI, then `ADMIN_ALERTS_ENABLED=true` + recreate.
- Not attempted (out of scope / A4): a retry button on Stock sync, live Shopify reads, card / chart views beyond the
  artboards' tables.

---

## Review round (2026-12-05, after approval)

1. **Merged origin/main** (V281 returns portal + billing test tools) into admin-a3. No renumber: A3 keeps V282 / V283.
   The only conflicts were the migration counts (resolved to MigrationSmokeTest 282 files, NotTracedBackfillTest 227)
   and the two new top entries of `docs/PROGRESS.md` (both kept). MigrationVersionGuardTest is green.
2. **JobRunr-present test** `AdminPlatformHealthHatchTest.h7`: with the V18 JobRunr tables present, `jobrunr` is a
   non-null object even when they are empty (servers 0, no states). With 2 servers and jobs in 3 states, the server
   count and each state's count are exact.
   - Revert checks: the part's guard forced off (`IF false`, always null) → h7 (+ h4) red; states counted with
     `count(DISTINCT state)` → h7 (+ h4) red; servers capped at 1 → h7 red.
3. **Stock page drift as-of + stale.**
   - Each merchant row, the drill-down facts and the Drift section now show "Drift as of <sweep completed time>". That
     time is `finished_at`, else `started_at`, of the latest completed sweep.
   - An amber "stale" chip (`adm-chip-warn`) appears when the sweep is older than 24 h. The server decides it
     (`StockSyncFacts.DRIFT_STALE_AFTER`, `drift.stale`); the merchant's level is unchanged.
   - Tests: `AdminStockSyncHttpAppUserTest.s1` checks a 1 h old sweep → stale false with its time, and a 2 day old
     sweep → stale true (revert: comparison inverted → s1 red). `stock.test.tsx` checks "Drift as of …" and the stale
     chip only on the old sweep.
4. **The demo_leads policy** (V282, line 41), verbatim:

   ```sql
   CREATE POLICY admin_read ON demo_leads FOR SELECT TO traced_admin USING (true);
   ```

   - It is FOR SELECT, TO traced_admin only. `AdminA3SchemaTest.x4` now pins its command and role list exactly
     (`r:traced_admin`).
   - Revert checks: `TO traced_admin, app_user` → x4 red (before this round it stayed green, so the assertion was
     tightened); `FOR ALL` → x4 red.

**Full suites after the review round (a921c142, 2026-12-05/06):**
- Backend: `mvn -o clean test` ran 5926 tests with 5 failures.
  - ExchangeBackfillTest and ShopifyNativeReturnsMirrorTest.z1: allowed.
  - GenericG3IsolationGoldenTest g1 / g2: ran in the 23:00–midnight Cairo window CLAUDE.md lists. Green when rerun
    alone after midnight (3 / 3).
  - PortalOnDemandLookupTest.e1: the known class-level race. Green when rerun alone (27 / 27).
  - MigrationVersionGuardTest: green.
- Frontend: 328 files / 2746 tests green; `tsc`, `build` and `build:admin` OK.


---

## Founder alerts vs the new email code (2026-12-06, after merging main's billing mail retry)

What main changed: `SmtpEmailGateway.send` now throws a classified `EmailSendException` (QUOTA / RATE_LIMITED /
CONNECTION / REFUSED / UNKNOWN, sanitized reason). `MailSendLimiter` is new; it spaces sends.

**Before this round the alerts were unsafe against it.**
- `apply()` stamped `last_notified_at` in the state transaction BEFORE any send.
- The sends ran later on AdminMailer's fire-and-forget thread, and a failure there was only logged.
- So a rate-limited or refused e-mail was recorded as notified and never retried (silent for 2 h, or for good on a
  RESOLVED notice).
- One e-mail per rule per founder, outside the limiter.

**Now:**
- **Notices are pending until delivered.** V283's `admin_alert_state` gained `pending_notice` ('firing' |
  'still_firing' | 'resolved'), `pending_since` and `notice_sent_to uuid[]`. These are new columns in A3's own
  not-yet-deployed table, so V283 is edited in place and stays additive.
  - `apply()` only decides the notice.
  - `deliver()` runs after the commit, on the run's own thread (`AdminMailer.sendAlertNow`, synchronous). It adds a
    founder to `notice_sent_to` only after the gateway returned, guarded on the same notice kind and `pending_since`.
  - Once every active founder has it, the notice is done: `last_notified_at` / `resolve_notified_at` = now, pending
    cleared.
  - A failed send is logged with `EmailSendException.describe` (never the address) and skipped. The notice stays
    pending, and the next run (2 min) retries only the founders who don't have it.
- **The job never dies.** `FounderAlertsJob.run` catches everything (the run itself failing, e.g. the health read).
  `deliver()` never throws.
- **One founder's failure doesn't stop the others.** The loop continues, and founders already recorded are never
  e-mailed again.
- **A resolve before anyone was told** (the firing e-mail never got out) is resolved quietly, with no "RESOLVED" for an
  alert nobody heard of.
- **Tests** (`AdminHealthHttpAppUserTest`, all green, 10 / 10):
  - a7: rate-limited → not marked; retried and marked on the next run; nothing after.
  - a8: send throws REFUSED and the run itself throws → `FounderAlertsJob.run` doesn't throw; the next job run delivers.
  - a9: two founders, the first fails → the second gets it and is recorded; the next run e-mails only the first, then
    completes.
  - a1: now asserts ONE digest per founder carrying all 4 firing alerts, with exactly one limiter slot.
- **Revert checks, all red:**
  - failed send still marked → a7, a8, a9;
  - `break` instead of `continue` → a9;
  - job catch narrowed → a8;
  - `limiter.acquire()` removed → a1;
  - the already-sent filter removed → a9.

**Limiter limits.**
- `MailSendLimiter` = `traced.mail.billing-per-second`, default 2 sends / second (Resend's account-wide rate).
- In memory, one per JVM (one app container in prod), shared by billing notices, receipts, billing ops alerts and now
  founder alerts.
- It never drops or throws: `acquire()` blocks until the caller's slot.
- So "throttled by the limiter" means delayed, never lost. A throttle by Resend itself arrives as EmailSendException
  RATE_LIMITED and is handled above (a7).

**Burst: 5 rules × 3 founders.**
- The old design sent 15 e-mails in one go, with no limiter, from a background thread. That is well over Resend's
  2 / s, so some would get 429 and (old code) be lost.
- With batching (done): 3 e-mails, one per founder, through the limiter: about 1–1.5 s of spacing, under the limit. A
  digest's size doesn't depend on how many rules fire.
- Worst steady state: one digest per founder per 2-minute run, only when something new is owed. Still-firing reminders
  come every 2 h per alert.
- Billing mail shares the same limiter, so the two never exceed 2 / s together. Other mail (welcome, exception digests)
  doesn't use the limiter, unchanged from main.
- Daily quota: a QUOTA failure leaves the notice pending and it is retried every 2 minutes until Resend accepts again
  (one failed SMTP attempt per founder per run; no backoff — accepted, since founder alerts are few).

**Full suites after the alert rework (2c3f9a5d, merged tree, 2026-12-06):** backend 5956 tests, 2 failures —
ExchangeBackfillTest and ShopifyNativeReturnsMirrorTest.z1 (allowed), nothing else. Frontend 330 files / 2750 tests
green; `tsc`, `build`, `build:admin` OK. Merged to main.
