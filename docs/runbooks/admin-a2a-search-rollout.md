# Super admin A2a — global search rollout

**Status: built on `feat/admin-a2a-search`, not merged, not deployed.**

What ships: hatch #18 (V269), nine search indexes (V270–V278, each `CREATE INDEX CONCURRENTLY` in its own
non-transactional migration), `GET /admin-api/search`, `POST /admin-api/reveal`, the Search screen, a path-only nginx
access log on the admin host, and the two A1b follow-ups (one HSTS header, HEAD on the panel's pages).

Order:
1. Recheck migration numbers at merge time (V268 = Kashier S7a, on main; renumber if anything else took V269–V278).
2. **Night window: build the two `orders` indexes by hand (V270, V271)** — section 2. Everything else is small.
3. Env var `ADMIN_AUDIT_PEPPER`.
4. Standard deploy (nginx -t; app-only rebuild; nginx restart). Flyway then runs V269–V278: V270 / V271 find their
   index already there (`IF NOT EXISTS`) and finish at once.
5. Smoke checks.

Never paste a secret into chat, a ticket or a screenshot. Check secrets by length only.

## 1. `ADMIN_AUDIT_PEPPER`

| Variable | Value |
|---|---|
| `ADMIN_AUDIT_PEPPER` | `openssl rand -base64 48` (≥ 32 chars). Keyed hash of a phone / email typed into search, stored in `admin_audit_log`. **Never rotate it casually**: hashes made before and after a rotation no longer compare. It is deliberately NOT `ADMIN_SESSION_PEPPER` — that one is rotated to log every admin out. |
| `ADMIN_SEARCH_PER_MINUTE` | Optional, default 60 searches per admin per minute. |

```bash
grep '^ADMIN_AUDIT_PEPPER=' .env | cut -d= -f2- | tr -d '\n' | wc -c   # ≥ 32
```

Missing / short → search answers 503 `ADMIN_SEARCH_NOT_CONFIGURED` (the Search screen says so); the rest of the panel
and the app are unaffected (not a startup requirement on purpose). Env changes need
`docker compose -f deploy/docker-compose.yml up -d --force-recreate app`, not `restart`.

## 2. The `orders` indexes — night window (Cairo 02:00–05:00)

| Migration | Index |
|---|---|
| V270 | `admin_orders_external_id_idx ON orders (external_id)` |
| V271 | `admin_orders_number_idx ON orders (ltrim(number, '#'))` |

`CREATE INDEX CONCURRENTLY` takes no lock that blocks writes, but it scans `orders` twice and sorts it, and it waits
for every transaction older than itself at two points. On the busy hours that means extra I/O on the same Supabase
instance JobRunr and the webhook jobs use (2026-10-09: a long prod transaction stalled JobRunr). So: at night, one at a
time, by hand, before the deploy.

### 2a. Rehearsal (read-only, any time)

Sizes and row counts (no lock, catalog only):

```sql
SELECT relname, pg_size_pretty(pg_relation_size(oid)) AS heap, pg_size_pretty(pg_total_relation_size(oid)) AS total,
       reltuples::bigint AS rows_est
  FROM pg_class WHERE relname IN ('orders', 'shipments', 'pieces', 'return_requests', 'label_codes',
                                  'unlinked_bosta_deliveries', 'exchanges', 'users');
SELECT indexrelid::regclass, pg_size_pretty(pg_relation_size(indexrelid))
  FROM pg_index WHERE indrelid = 'orders'::regclass ORDER BY pg_relation_size(indexrelid) DESC;
SELECT avg(length(external_id))::int AS avg_ext, avg(length(number))::int AS avg_num
  FROM (SELECT external_id, number FROM orders TABLESAMPLE SYSTEM (1)) s;   -- a 1 % sample, read-only
```

Estimate: each index ≈ rows × (avg key + ~16 bytes) — e.g. 100 k orders ≈ 5 MB (external_id) and 2 MB (number). Build
time is dominated by the two heap scans: on this instance an existing `orders` btree of similar size is the reference
— time a local rehearsal on a restored copy (or a generated table of the same row count) with
`\timing on` + the exact statement below, and double it as the prod budget. Abort criteria: rehearsal > 5 min, or
prod `orders` heap > 2 GB → split further / ask.

### 2b. The build (psql as postgres — one-off `postgres:16-alpine` container, see the prod deploy reference)

```sql
SET lock_timeout = '5s';          -- never queue behind a long lock
SET statement_timeout = 0;        -- the build itself may take minutes; the 120 s default would cancel it
\timing on
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_orders_external_id_idx ON public.orders (external_id);
-- check the JobRunr heartbeat (below) before the second one
CREATE INDEX CONCURRENTLY IF NOT EXISTS admin_orders_number_idx ON public.orders (ltrim(number, '#'));
```

The statements are byte-for-byte the migrations' (V270 / V271), so Flyway's later run is a no-op.

### 2c. After each build

```sql
-- MUST be valid: a cancelled / failed CONCURRENTLY build leaves an INVALID index, and IF NOT EXISTS would then skip it
-- for ever (search would scan orders).
SELECT indexrelid::regclass, indisvalid, indisready FROM pg_index
 WHERE indexrelid::regclass::text IN ('admin_orders_external_id_idx', 'admin_orders_number_idx');
-- If indisvalid = false:  DROP INDEX CONCURRENTLY admin_orders_<…>_idx;  then build it again.

-- JobRunr still beating (last heartbeat within the last minute):
SELECT id, lastheartbeat FROM jobrunr_backgroundjobservers ORDER BY lastheartbeat DESC LIMIT 3;
```

### 2d. The other seven (V272–V278)

`shipments` (partial: generic legs only), `return_requests`, `unlinked_bosta_deliveries`, `exchanges`, `label_codes`,
`users` — small, or partial with few rows; they build during the deploy's Flyway run. If the rehearsal shows
`label_codes` or `shipments` above ~1 M rows, build those by hand in the same window too (same statements as the files).

## 3. Smoke checks (after the deploy)

```bash
curl -sI https://admin.tracedtech.com/sign-in | grep -ci strict-transport-security   # 1 (was 2)
curl -sI https://admin.tracedtech.com/sign-in | head -1                               # HTTP/2 200 (HEAD was 401)
```

In the panel: Search → a known AWB → its merchant and shipment; a phone → masked only; Reveal → asks for the passkey
when the sign-in is > 5 minutes old. Audit log: a `search` row per search; for a phone `termHash` + `termMasked`, no
`term`. nginx access log: `/admin-api/search` with no query string.

```sql
-- No phone / email typed as text in the audit (expect 0):
SELECT count(*) FROM admin_audit_log WHERE action = 'search' AND details ? 'term'
   AND (details->'types') ?| array['phone', 'email'];
```
