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
