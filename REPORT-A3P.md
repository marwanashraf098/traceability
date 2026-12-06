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

## Deviations / decisions to review

1. **No owner contact or shop domain in the table** (stricter than "no PII": the spec allowed ids only, and shop
   domains / masked contacts aren't ids). They live in `TenantDirectory` (memory). Effect: right after a restart the
   Signups tab's masked contacts / shop domains and the duplicate hints fill in during the first run (a cheap identity
   read per tenant not due).
2. **Stock `lastError.message` is stored** — the stored Shopify / gateway error text of the newest failed stock push
   (what A3 already showed, never a customer field). If you want it out of the table, the page would show the class
   only (or the message read live on the drill-down).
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
