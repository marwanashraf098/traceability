# Super admin A2a — global search rollout

**Status: DONE — merged (main d7647dca) and deployed 2026-12-05 ~03:00 Cairo. Night window not needed (prod sizes,
section 2); all nine indexes valid / ready on prod; smoke checks passed.**

What ships: hatch #18 (V269), nine search indexes (V270–V278, each `CREATE INDEX CONCURRENTLY` in its own
non-transactional migration), `GET /admin-api/search`, `POST /admin-api/reveal`, the Search screen, a path-only nginx
access log on the admin host, and the two A1b follow-ups (one HSTS header, HEAD on the panel's pages).

Order:
1. Recheck migration numbers at merge time (V268 = Kashier S7a, on main; renumber if anything else took V269–V278).
2. Env var `ADMIN_AUDIT_PEPPER`.
3. Standard deploy (nginx -t — nginx.conf changed; app-only rebuild; nginx restart). Flyway runs V269–V278 with the
   deploy — no night window (prod sizing 2026-12-05, section 2).
4. After the deploy: all nine indexes valid (section 2), smoke checks (section 3).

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

## 2. Indexes — with the normal deploy (no night window)

Prod sizing (read-only, 2026-12-05): `orders` ~52 k rows / 35 MB heap, `shipments` ~25 k / 12 MB, every other indexed
table < 4 k rows. `CREATE INDEX CONCURRENTLY` on those takes seconds, so V270–V278 run in the deploy's Flyway run.
Re-check the sizes (catalog only) if this rollout is delayed by months:

```sql
SELECT relname, pg_size_pretty(pg_relation_size(oid)) AS heap, reltuples::bigint AS rows_est
  FROM pg_class WHERE relname IN ('orders', 'shipments', 'return_requests', 'label_codes',
                                  'unlinked_bosta_deliveries', 'exchanges', 'users');
```

A night window is needed again only if `orders` heap passes ~1 GB.

**After the deploy — all nine must be valid.** A cancelled / failed CONCURRENTLY build leaves an INVALID index, and
`IF NOT EXISTS` would then skip it for ever (search would scan the table):

```sql
SELECT c.relname, i.indisvalid, i.indisready
  FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
 WHERE c.relname IN ('admin_orders_external_id_idx', 'admin_orders_number_idx', 'admin_shipments_generic_tracking_key_idx',
                     'admin_return_requests_reference_idx', 'admin_return_requests_customer_email_idx',
                     'admin_unlinked_bosta_tracking_idx', 'admin_exchanges_tracking_idx', 'admin_label_codes_code_idx',
                     'admin_users_lower_email_idx')
 ORDER BY 1;
-- expect 9 rows, all indisvalid = t. A missing or invalid one:
--   DROP INDEX CONCURRENTLY IF EXISTS <name>;  then run that migration's CREATE INDEX CONCURRENTLY by hand.
```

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
