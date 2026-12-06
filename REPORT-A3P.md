# Super admin A3p — Merchants / Health / Stock sync fast (background snapshot)

ClickUp 123ru7v47hm. Branch `admin-a3p` (from origin/main 47d38c3e). NOT merged.

## Step 1 — measured before optimising

Harness: `AdminA3pPerfHarnessTest` (opt-in, `-Dtraced.perf.harness=true`, never part of the normal suite). Seeds 120
tenants: 15 busy (connected store, 40 variants, 400 pieces received + 300 packed, 600 orders over 60 days with lines /
Bosta legs / pack events, 2,000 Shopify webhooks, 1,000 Bosta webhook events, 1,500 stock-sync claims, a reconcile
sweep, 8 open return requests, a Bosta account with open shipments), 105 bare signups (owner + main warehouse). Every
measurement is a cold page load (the 60 s page caches cleared first), 5 rounds, median / max, through MockMvc on the
admin host with a real founder session.

Prod's slowness is round trips, not query time (the admin queries themselves are fast): each tenant costs ~10–20 short
statements on app_user (tx begin + tenant GUC, statement_timeout, the queries, commit). The harness therefore runs the
app's pool and the admin pool through an in-test TCP proxy that delays every client → server packet by a fixed amount
(`-Dtraced.perf.rtt-ms`, default 5) — no new dependency. 0 ms = raw query cost on a local tmpfs Postgres.

### BEFORE (A3 as deployed)

| View | 0 ms RTT median / max | 5 ms RTT median / max |
|---|---|---|
| GET /admin-api/merchants | 325 / 338 ms | 8,151 / 8,291 ms |
| GET /admin-api/merchants/signups | 312 / 604 ms | 8,166 / 8,476 ms |
| GET /admin-api/health | 186 / 250 ms | 6,089 / 6,297 ms |
| GET /admin-api/stock | 311 / 326 ms | 13,366 / 13,610 ms |
| founder alert run (every 2 min) | 205 / 209 ms | 5,984 / 6,201 ms |

Per-group totals for one cold load at 0 ms (from the new timing logs): merchants.tenant ≈ 28 ms, merchants.orders30 ≈
118 ms; health.webhooks ≈ 54 ms, health.bosta ≈ 27 ms, health.disconnected ≈ 21 ms; stock.batches ≈ 56 ms,
stock.last_error ≈ 47 ms, stock.adjustments ≈ 36 ms, stock.hold ≈ 35 ms, rest ≈ 20 ms each.

### Timing logs (added in Step 1, kept)

No PII, no tenant names — tenant ids only:
- `admin endpoint timing view=<merchants|signups|health|stock> ms=<n>` (logger `com.traceability.admin.timing` / the
  health service), `admin alerts timing run ms=<n>`;
- per cross-tenant loop: `admin <what> timing loop tenants=<n> ms=<n> slowest=[<tenant id>=<ms>,…] groups={<group>=<ms>,…}`
  (INFO), and `admin <what> timing tenant=<id> ms=<n>` at DEBUG;
- query groups via `admin.platform.AdminTimings` (a per-thread accumulator).

## Step 2 — background snapshot (what was built)

- **V284** `admin_tenant_snapshot` (tenant_id PK → tenants ON DELETE CASCADE, computed_at, tier, metrics jsonb, error):
  RLS + FORCE, policy TO traced_admin, SELECT / INSERT / UPDATE / DELETE to traced_admin only; PUBLIC / app_user /
  anon / authenticated nothing. Migration number: **V284** (prod at V283; origin/main and the
  `fix/stocktake-out-of-scope-reasons` worktree had nothing past V283 / V278; no remote branch held V284+).
- **`admin.snapshot.TenantSnapshots`** — the ONE writer. `run(force)`: sequential, one tenant at a time; each section
  (merchants / health / stock) read under `TenantContext.runAs(tenant)` by the SAME A3 readers (`MerchantFacts`,
  `TenantHealthFacts`, `StockSyncFacts` — each its own read-only transaction with the 5 s statement timeout), so the
  numbers are the same by construction. A failed section is left out and named in `error` ("health:IllegalStateException");
  the run moves on. No overlap: an in-JVM `AtomicBoolean` (the app runs as one instance) — a run that finds one going is
  skipped and logged.
- **`AdminSnapshotJob`** — `@Recurring` `*/5 * * * *` UTC, `retries = 0`; one run enqueued at startup; `runFull()` for
  "Refresh now".
- **`SnapshotTiers`** (pure, `SnapshotTiersTest`) — first match wins: flagged (is_test / ignore_in_health) → quiet,
  cheap facts only; activity in 30 days (piece event, merchant order placed, or a live integration signal from the health
  facts) → active, every run; no connected store AND no pieces → quiet, every 60 min; else dormant, every 30 min. A
  change of flags makes the tenant due at once.
- **`TenantDirectory`** (memory only) — masked owner e-mail / phone, the duplicate-hint HMACs (key made at startup, as
  A3a) and store id → shop domain. Filled whenever the job reads a tenant, and for tenants not due by a cheap identity
  read once per process.
- **Pages** read one SELECT of the snapshot + the cheap reads they already did (tenant list via hatch #18, flags,
  alert state). Status is still classified at load time with fresh flags. Each page: "Updated N min ago"; a tenant with
  no row: "computing…". The live per-merchant views (merchant 360, stock drill-down) are unchanged.
- **Refresh now** — `POST /admin-api/snapshot/{tenantId}/refresh` (inline, that merchant), `POST /admin-api/snapshot/refresh`
  (queues a forced full run; 1 per 2 min across founders, else 429 `REFRESH_RATE_LIMITED`); `GET /admin-api/snapshot/{tenantId}`.
  Full sessions only, writes need Origin + `X-Admin-CSRF`. Audited `snapshot_refresh` {scope, tenant}.
- **Alerts** — system rules unchanged and live (hatch #19 read fresh every 2 min). Tenant rules read the snapshot; a
  tenant's row is used only while ≤ 10 min old, else the tenant is unknown (open alerts kept, never resolved on old
  data). New platform rule **`snapshot_stale`**: any non-ignored tenant's row missing or older than its tier allows
  (active > 10 min, dormant > 40, quiet > 70); "unknown" for the first 10 min after startup.
- **Hatch #19** cached 30 s for the Health page (`PlatformHealthService.PLATFORM_TTL`); the alert job's fresh read
  re-primes it.

## Step 3 — AFTER (warm snapshot), same harness

`warm()` runs one forced snapshot run before the rounds; every round still clears the page caches (incl. the 30 s
hatch #19 cache — so Health below includes a fresh hatch read each time).

| View | BEFORE 0 ms RTT | AFTER 0 ms RTT | BEFORE 5 ms RTT | **AFTER 5 ms RTT** |
|---|---|---|---|---|
| GET /admin-api/merchants | 325 / 338 | 12 / 15 | 8,151 / 8,291 | **50 / 53** |
| GET /admin-api/merchants/signups | 312 / 604 | 8 / 11 | 8,166 / 8,476 | **48 / 51** |
| GET /admin-api/health | 186 / 250 | 10 / 17 | 6,089 / 6,297 | **76 / 82** |
| GET /admin-api/stock | 311 / 326 | 6 / 8 | 13,366 / 13,610 | **39 / 40** |
| founder alert run (every 2 min) | 205 / 209 | 7 / 11 | 5,984 / 6,201 | **84 / 101** |
| snapshot run, forced (all 120) | — | 876 / 1,009 | — | 29,740 / 30,208 |
| snapshot run, steady state (due only) | — | 145 / 157 | — | 4,002 / 4,238 |

(median / max ms, 5 rounds.) Target < 500 ms per page with a warm snapshot: met with a wide margin. The per-tenant cost
moved to the job: a forced run of all 120 tenants is ~30 s at 5 ms RTT (well inside its 5-minute slot); a normal run
computes the 15 active tenants and skips the rest (~4 s). On prod (122 tenants, ~10–20 statements each) expect the
same shape; `admin snapshot timing run … ms=` reports it every 5 min.

## Tests

New:
- `SnapshotTiersTest` (pure, 7): t1 flagged → quiet / cheap; t2 activity in 30 days (incl. a live integration signal
  with no store) → active; t3 no store + no pieces → quiet, else dormant; t4 due (no row / flag change / active always /
  dormant 30 min / quiet 60 min); t5 overdue; t6 alerts use rows ≤ 10 min; r1 refresh limiter 1 per 2 min.
- `AdminSnapshotHttpAppUserTest` (app_user + admin pool, 10): g1 RLS + FORCE, grants exactly traced_admin S/I/U/D,
  app_user 42501; **e1 equivalence** — every tenant's stored merchants / health / stock sections equal the A3 live
  readers' output (stripped), plus spot-checked real numbers; flagged tenant: core only, health never read; f1 a failing
  tenant's row carries "health:IllegalStateException", every other tenant computed; k1 tiers + cadence (non-forced run
  recomputes only the active tenant); o1 no overlapping runs; p1 PII guard — every stored key path in an allowlist, no
  owner e-mail / phone / shop domain / name stored, `error` only "section:Class"; q1 a row > 10 min old is never used
  (an open alert is kept, not resolved on old "fine" data) and `snapshot_stale` fires, then resolves after a fresh run;
  r1 refresh one (200, audited with tenant id) / all (202 → 429 within 2 min), audit carries no PII; h1 hatch #19
  cached for the second Health load, and no page reads tenant facts; m1 a tenant with no row → "computing" on all three
  pages.
- `SnapshotErrorTextTest` (pure, 4, approved guard on deviation 2): s1 `shpat_` / `shpca_` tokens, Bearer / Basic
  credentials, key=value secrets and URL query strings become `[redacted]`; s2 a plain message is unchanged (incl. a
  bare "?"), null stays null; s3 capped at 300 chars; s4 `TenantSnapshots.strip` scrubs the stored stock summary's
  message and keeps the error class.
- Existing A3 tests adapted, setup only (see deviation 8): AdminHealthHttpAppUserTest 10/10,
  AdminMerchantsHttpAppUserTest 8/8, AdminStockSyncHttpAppUserTest 5/5, HealthRulesTest 12/12 unchanged.

### Revert-to-confirm (each mutation alone, restored from HEAD + touched after)

| # | Mutation | Red test |
|---|---|---|
| R1 | a failing section's exception not caught | f1 |
| R2 | overlap guard removed | o1 |
| R3 | alerts use snapshot rows of any age | q1 (first version of q1 stayed green — rewritten so an old "fine" row would resolve the alert; now red) |
| R4 | `snapshot_stale` never fires | q1 |
| R5 | refresh rate limit removed | r1 |
| R6 | owner e-mail / phone written to the snapshot | p1 |
| R7 | Health page reads hatch #19 on every load | h1 |
| R8 | "no store, no pieces" checked before activity | SnapshotTiersTest.t2 |
| R9 | dormant recomputed every run | SnapshotTiersTest.t4 + k1 |
| R10 | Merchants page drops the snapshot's facts | AdminMerchantsHttpAppUserTest.m1 (e1 alone stays green — it checks the stored row, not the page) |
| R11 | `SnapshotErrorText.scrub` returns its input | SnapshotErrorTextTest (red; green again once restored) |

## Deviations / decisions to review

1. **No owner contact or shop domain in the table** (stricter than "no PII": the spec allowed ids only, and shop
   domains / masked contacts aren't ids). They live in `TenantDirectory` (memory). Effect: right after a restart the
   Signups tab's masked contacts / shop domains and the duplicate hints fill in during the first run (a cheap identity
   read per tenant not due). **Approved, with a startup run** — already in place: `AdminSnapshotJob.onApplicationReady`
   (ApplicationReadyEvent, after Flyway) enqueues one run without blocking startup, and that run fills the directory
   for every tenant, so Signups isn't empty after a deploy.
2. **Stock `lastError.message` is stored** — the stored Shopify / gateway error text of the newest failed stock push
   (what A3 already showed, never a customer field). If you want it out of the table, the page would show the class
   only (or the message read live on the drill-down). **Approved with a guard (built):** before it is stored the
   message goes through `SnapshotErrorText.scrub` — Shopify tokens (`shp??_…`), Bearer / Basic / Token credentials,
   key=value secrets and URL query strings → `[redacted]`, then capped at 300 chars (`SnapshotErrorTextTest`).
3. **Flagged tenants (Test account / Ignore in health) get cheap facts only**: no last-30-days packed / barcoded
   numbers ("—", row marked `partial`), Stock sync row "not checked". A3 computed them. Status / flags / pieces / stores
   / couriers / last activity unchanged.
4. **Tier order**: activity is checked before "no store and no pieces", so a tenant with a disconnected store still
   receiving webhooks is active (alerts on it stay fresh). The spec listed quiet first.
5. **No-overlap is in-JVM** (AtomicBoolean), not a DB lock — the app is one instance. A second instance would need a
   `pg_try_advisory_lock` on the admin pool.
6. **`snapshot_stale` is a platform alert counted over all non-ignored tenants**, not one alert per tenant.
7. **Drift `stale` and "oldest unprocessed minutes"** are computed when the row is computed / when the page loads
   respectively: drift's `stale` flag can lag by up to the tier interval (drift goes stale after 24 h).
8. **Existing tests changed — setup only, no assertion changed** (13 inserted lines): `AdminHealthHttpAppUserTest`
   (`snapshots.run(true)` in `runAndCollect()` and at the start of a0, a7 (after `stallAgain()`), a8, a9),
   `AdminMerchantsHttpAppUserTest` and `AdminStockSyncHttpAppUserTest` (one `snapshots.run(true)` at the end of
   `@BeforeAll`). `TenantHealthFacts.DisconnectedStore` keeps its 3-argument constructor so `HealthRulesTest` is untouched.

## Full suites (2026-12-06)

**Backend, first run** (`mvn -o test`, 3 JVMs, alongside other worktrees' suites): 5,972 tests, 5 failures + 1 error:
- ExchangeBackfillTest — allowed (expected red).
- ShopifyNativeReturnsMirrorTest.z1 — allowed.
- **MigrationSmokeTest** (expected 282 files, was 283) and **NotTracedBackfillTest** (expected 227 pending after V56,
  was 228) — the per-migration count pins; V284 adds one. **Bumped with approval** (282 → 283, 227 → 228; f8e6a6d3).
- GenericG4bIsolationGoldenTest — the context didn't load after 288 s in the full run; alone: 3/3 green.
- RlsCoverageTest.analyticsFinances_reflectSeededOrder — red in the full run; alone: 96/96 green. Not on the CLAUDE.md
  flake list; not touched by A3p (analytics, merchant side).

**Backend, second run** (after the scrub guard + count bumps, f8e6a6d3; started only once the other worktrees' Maven
runs had finished): **5,978 tests, 2 failures — ExchangeBackfillTest and ShopifyNativeReturnsMirrorTest.z1 (both
allowed); everything else green**, including MigrationSmokeTest, NotTracedBackfillTest, GenericG4bIsolationGoldenTest
and RlsCoverageTest. **RlsCoverageTest.analyticsFinances_reflectSeededOrder: suspected flake** — red once in a full run
that shared the machine with two other suites, green alone (96/96) and green in this full run. Not added to the CLAUDE.md
flake list on one sighting; watch it.

**Frontend** (`vitest run`): first run (alongside the backend suite) 2 failures in bazarC1.test.tsx / printJobs.test.tsx
(files A3p doesn't touch); both green alone, and the whole suite re-run without the backend load: 330 files / 2,750
tests, all green.

## Merge of origin/main 3a8aebdf (PR #17 "Order status follows the waybill") into admin-a3p (2026-12-06)

Conflict hunks, and how each was resolved:

| File | Hunk | Resolution |
|---|---|---|
| `docs/PROGRESS.md` | "Current state" top: A3p's block vs PR #17's block, both inserted at the same place | Kept both, unchanged — A3p first, PR #17 right after. The only textual conflict. |
| `frontend/src/admin/records.tsx` | no conflict — auto-merged (different hunks) | Both kept: A3p's `import { MerchantSnapshot }` + `<MerchantSnapshot tenantId=… />` ("Updated N min ago", Refresh now) under the flags; PR #17's "Last orders" status cell as a toned chip (`statusTone`). |
| `frontend/src/api.ts` | no conflict — A3p never changed this file (A3p's API changes are in `frontend/src/admin/api.ts`) | PR #17's version taken as is (`status` filter removed from `OrderListParams` / `listOrders`). |

Checked against PR #17's new rule (orders.status is the pipeline field; admin views read OrderStatusDeriver):
- A3p's reads never show an order status: `MerchantFacts` reads `max(placed_at)` (last order) and counts with
  `o.status <> 'cancelled'` (the allowed cancelled comparison); `OrderStatusRawReadGuardTest` 4/4 green on the merge.
- `AdminRecordReads` (PR #17's L5 change: "Last orders" through `OrderDetailService.detail`) and the order view header
  (`derivedStatus`) — nothing asserted the status shown, so **new `AdminOrderStatusDerivedHttpAppUserTest`** (2):
  d1 order view header = `status.delivered` for a stored-`awaiting_pickup` order whose leg was delivered, + a tone, and
  the why-stuck line still answers ("Nothing blocking found"); d2 the merchant 360's "Last orders" row = the derived
  key + tone, and a stored-`new` order with the courier never reads "new". Revert check: the header / row status set
  back to the stored column → d1 and d2 red; restored → green.
- Targeted after the merge, all green: AdminOrderStatusDerived 2, AdminRecords 10, AdminRecordsReadOnly 3,
  OrderStatusRawReadGuard 4, OrderStatusFollowsWaybill 4, Day7 8, AdminSnapshot 10, AdminMerchants 8, AdminHealth 10,
  AdminStockSync 5, SnapshotErrorText 4, SnapshotTiers 7, HealthRules 12, MigrationSmoke 2, NotTracedBackfill 1,
  AdminEndpointCoverage 6, OrdersTableAccessGuard 3.
- Migrations: PR #17 adds none; origin/main still ends at V283 — V284 free.
- Full suites on the merge (c53366bc): **backend 5,988 tests, 2 red — ExchangeBackfillTest and
  ShopifyNativeReturnsMirrorTest.z1 (both allowed); RlsCoverageTest green.** Frontend 331 files / 2,754 tests: 2 red under
  the full run — bazarC1.test.tsx "network failure: Checking…" (on the CLAUDE.md known-flake list) and printJobs.test.tsx
  "Preparing waybills… 98 of 245" (seen under load in the first A3p run too) — both files green on rerun alone (27/27).

## Files

- Migration: `V284__admin_a3p_tenant_snapshot.sql`.
- New: `admin/snapshot/{SnapshotTiers, TenantSnapshots, TenantDirectory, AdminSnapshotJob, AdminSnapshotController,
  SnapshotRefreshLimiter, SnapshotErrorText}.java`, `admin/platform/AdminTimings.java`; frontend `admin/snapshot.tsx`.
- Changed: `MerchantFacts` (store ids, core / identity reads, last order), `MerchantsService`, `PlatformHealthService`,
  `HealthRules` (+ `snapshot_stale`), `FounderAlerts`, `TenantHealthFacts` (store id), `StockSyncService`,
  `AdminTenantLoop` (timings); frontend `api.ts`, `merchants.tsx`, `health.tsx`, `stock.tsx`, `records.tsx`.
- Tests: new `SnapshotTiersTest`, `AdminSnapshotHttpAppUserTest`, `SnapshotErrorTextTest`, `AdminA3pPerfHarnessTest`
  (opt-in); setup-only edits to the three A3 HTTP tests; count pins in `MigrationSmokeTest` (283) and
  `NotTracedBackfillTest` (228), approved; new `AdminOrderStatusDerivedHttpAppUserTest` (after the PR #17 merge).
- Docs: `docs/runbooks/admin-a3p-rollout.md`, `docs/PROGRESS.md`, `docs/requirements-checklist.md`.

Merged to main 2026-12-06 (not deployed yet — `docs/runbooks/admin-a3p-rollout.md`). Commits on `admin-a3p`: 5cf40eb4
(step 1), a12d6fc4 (step 2), f8e6a6d3 (scrub guard + count pins), + test / docs commits.
