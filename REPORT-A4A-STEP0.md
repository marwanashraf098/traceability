# Super admin A4a — Step 0 report (investigation only, no code)

Branch `admin-a4a` (worktree `~/Documents/traceability-admin-a4a`, from origin/main d02e80db).
ClickUp 123ru7v4fja (epic 123ru7v3bxy). 2026-12-08.

**Next free migration: V287.** Prod and origin/main end at V286 (`shopify_refund_record`). No local branch, remote
branch or worktree has a V287+ file (checked: every `origin/*` branch, every local branch, both worktrees). I'll fetch
again before the merge.

The catalog facts below come from a local Postgres 16 migrated V1 → V286 with the real migration files (Flyway 10,
out-of-order, session lock): 135 tables with `tenant_id`, 21 public tables without it, 0 views with data, every table
owned by `postgres`.

---

## 1. How purges are done today

There is **no purge path in the application**. No `/api/v1/ops/*` endpoint, job or SQL function deletes a tenant. Every
purge so far was a **hand-made psql kit run as `postgres`** (BYPASSRLS, table owner) through the session pooler (5432).

| Date | What | Kit | Backup |
|---|---|---|---|
| 2026-10-02 | 23 test / reviewer tenants | `~/Documents/traced-backups/purge_commit.sql` + `verify.sql` | `pg_dump -n public -Fc` on the Mac, restore checked |
| 2026-10-10 | Jumi Worldwide (07fc572c) | `jumi_purge_{dryrun,commit,postcheck}.sql` | 2 full dumps (10-08, 10-10) |
| 2026-10-23 | Dolt.eg ×2 (c8236578 live + a93414d0 duplicate) | `dolt-2026-10-23/` (revoke, dry run, commit, JobRunr cleanup, postcheck) | full dump, restore checked |
| — | Review tenant | `scripts/ops/review-tenant-reset.sql` (in repo) — a **reset**, not a purge: keeps tenant, users, locations, placeholder store, flag | none |

**The Dolt kit is the current pattern** (A4a should copy its checks, not its delivery):

- **Step 1 — freeze** (`dolt_precommit_revoke.sql`, READ COMMITTED): revoke every refresh token, revoke scan pairings,
  set `users.active = false`, then **wait ≥ 30 min**. The JWT filter never reads the DB, so an access token already
  issued keeps working until it expires (`app.jwt.access-token-minutes = 30`).
- **Step 2 — purge** (REPEATABLE READ, `lock_timeout 10s`, `statement_timeout 15min`):
  - Lock the tenant row first: `SELECT … FROM tenants WHERE id = … FOR UPDATE`. Every insert into a tenant table takes
    `FOR KEY SHARE` on that row through its FK, so writers wait, then fail with an FK error once the purge commits.
  - Checks before deleting: the name, shop and owner emails match; not demo; not a pilot id; exactly one demo tenant.
  - **Coverage check:** catalog `tenant_id` tables = the hand-ordered delete list, or abort. No `tenant_id` table outside
    `public`.
  - No live JobRunr job mentions the tenant (`jobasjson LIKE`). No recurring job mentions it.
  - Snapshot: target counts per table; for every other tenant a count + md5 of `(ctid, xmin)` per table.
  - Exact counts compared with an `expected.json` taken right before the run.
  - Deletes children before parents, `WHERE tenant_id = ANY(targets)`; then `shopify_pending_links` by
    `consumed_by_tenant`, then `tenants`.
  - Post-checks: deleted = snapshot per table; 0 rows left; no uuid / uuid[] column anywhere still holds an id the target
    owned; every real FK still holds; every other tenant's count and hash unchanged; global uniques freed (shop domain,
    owner emails, courier row).
  - Any failure → `RAISE EXCEPTION 'PURGE_FAIL …'`, and the whole transaction rolls back.
- **Step 3 — JobRunr history**, a separate READ COMMITTED step (`dolt_jobrunr_cleanup.sql`).
- **Step 4 — postcheck** in a new session.

**DB role:** `postgres` (table owner, BYPASSRLS).

**Table order:** hand-ordered (73 tables at Dolt). It is now **out of date: 135 tables**, so every old kit would stop
at its own coverage check.

**Backup:** a whole-database `pg_dump` to Marawan's Mac. Nothing went to `ops_backup`, and nothing per tenant was kept
in the DB.

**Append-only tables:** `piece_events`, `return_refunds`, `return_request_events` and `shipment_status_history` are
append-only only through REVOKEs on `app_user`. The owner can DELETE them; "a whole-tenant purge is the only allowed
exception" (the kits' header). In October no table had a trigger that refused the owner. **Today one does:**
`billing_events` (see §2).

**FKs:** ordering only. 5 FKs to `tenants` are ON DELETE CASCADE (`admin_alert_state`, `admin_tenant_flags`,
`admin_tenant_snapshot`, `main_reconcile_variant_state`, `tenant_ad_attribution`). The kits still delete them
explicitly so the counts line up.

**Shopify / Bosta / Kashier:** **the purges made no external call.**
- Shopify: the app stays installed unless the merchant removes it. Its webhooks are acked and dropped (NotLinked). The
  "Traced Main Warehouse" location stays in the merchant's Shopify, because `locationAdd` makes it merchant-owned; the
  merchant deletes it.
- Bosta: the webhook Traced registered stays in the merchant's Bosta dashboard and gets 401 "unknown secret" until they
  delete it.
- Kashier didn't exist yet.

**What went wrong before:**
1. **Cross-tenant FK** (10-02): 5 Jumi `unlinked_bosta_deliveries` rows pointed at `webhook_events` owned by test2.
   Both tenants had polled one Bosta account, and `webhook_events_idem` is UNIQUE (source, external_event_id) with no
   tenant. This is still possible today: 251 FKs between tenant tables don't include `tenant_id`, so a row can point at
   another tenant's row.
2. **JobRunr serialization failure** (10-23 dry run): a REPEATABLE READ `DELETE FROM jobrunr_jobs` failed because
   JobRunr's housekeeping kept updating finished jobs. It was moved to its own READ COMMITTED step.
3. **JobRunr stall** (10-09, memory `feedback_prod_heavy_queries`): a dry run that hashed every row's TEXT (about 40k
   jobrunr JSONs plus webhook payloads) and deleted jobrunr rows in one long transaction. 70 s in, JobRunr stopped
   heartbeating. Since then: hash `(ctid, xmin)` only, keep it short, check `jobrunr_backgroundjobservers.lastheartbeat`
   after.
4. **Leftovers outside the DB:** 64 jobrunr jobs naming purged ids (10-02). A stale `pg_dump` session idle in a
   transaction. Apps left installed. Shopify location and Bosta webhook left for the merchant.
5. **Restore gotcha:** `pg_restore` fails on `orders`' generated column (unqualified analytics functions under the
   dump's empty search_path).
6. **Soccer Corner** (9f7a8481): ~~still exists after a said purge~~. **Corrected (Marawan, 2026-12-08):** it WAS
   purged; the current tenant is a fresh re-signup created 2026-11-23 10:53, after the purge. Re-signups after a purge
   are expected; the wizard's duplicate hints show them.

## 2. Every table that holds tenant data

**135 tables with `tenant_id` (all `public`, all owned by postgres).** 84 of them `app_user` cannot DELETE.

### Group A — ordinary tenant rows (delete `WHERE tenant_id = $1`, children first)

The delete order comes from the FK graph between tenant tables: a table's level is the longest chain of child tables
below it, and lower levels are deleted first. **There are no cycles between different tables.** Three tables point at
themselves: `shipments.superseded_by_shipment_id`, `refresh_tokens.replaced_by` (SET NULL) and `bins` (parent). A
self-reference is checked at the end of the statement, so one DELETE per table works (already noted for bins in
PROGRESS).

- **L0:** admin_alert_state, admin_tenant_flags, admin_tenant_snapshot, allocations, analytics_inventory_sync,
  analytics_settings, audit_log, bazar_day_closes, bazar_event_prices, bazar_event_product_numbers, bazar_event_sellers,
  bazar_payments, bazar_sale_counters, bazar_seller_invites, billing_customers, **billing_events**,
  billing_keep_selections, billing_limit_states, billing_notices, **billing_receipts**, **billing_trial_claims**,
  billing_webhook_events, bin_counters, bin_events, blocklist, bosta_discovery_failures, customer_data_requests,
  exception_notifications, exception_resolutions, exchange_items, generic_conflict_scans, label_reprints,
  magic_link_tokens, main_reconcile_diffs, main_reconcile_part1_claims, main_reconcile_variant_state,
  main_reconcile_writes, order_fulfillment_tracking, order_notes, pack_print_batch_items, pack_print_job_parts,
  pack_session_orders, paid_plans_announcement_state, password_reset_codes, pickup_shipments, piece_counters,
  piece_events, place_count_scans, plan_hold_shopify_syncs, portal_fee_area_overrides, portal_fee_rules,
  portal_lookup_attempts, put_away_session_pieces, receipt_factory_scans, receipt_lines, refresh_tokens, return_refunds,
  return_request_amounts, return_request_events, return_request_photos, return_session_shipments, scan_relay_events,
  shipment_status_history, shipment_tracking_changes, shopify_exchange_shadow_lines, shopify_fulfillment_orders,
  shopify_inventory_adjustments, shopify_oauth_state, shopify_return_actions, shopify_return_intakes,
  shopify_rfo_dispositions, shopify_webhook_events, stock_take_expected, stock_take_scans, stock_take_scope_variants,
  stock_take_shopify_syncs, stock_take_untagged_counts, tenant_ad_attribution, tenant_courier_simulation,
  transfer_send_batch_items, transfer_shopify_syncs, unlinked_bosta_deliveries, untracked_unit_piece_links,
  user_ui_state, variant_shopify_levels
- **L1:** bazar_sales, billing_charge_attempts, billing_keep_runs, exchanges, label_codes, main_reconcile_runs,
  pack_print_jobs, pickups, place_counts, portal_assets, put_away_sessions, return_session_items, scan_pairings,
  shopify_exchange_lines, shopify_exchange_shadows, shopify_return_lines, stock_take_sessions, untracked_unit_intakes,
  webhook_events
- **L2:** bazar_receipts, billing_payment_methods, billing_periods, label_code_batches, label_run_lines,
  pack_print_batches, pack_sessions, return_request_items, return_sessions, shopify_returns, transfer_pieces
- **L3:** bazar_events, billing_subscriptions, order_items, pieces, return_requests, tag_sessions, transfer_lines,
  transfer_send_batches
- **L4:** bins, receipts, shipments, transfers, variants
- **L5:** courier_accounts, label_runs, locations, orders, products
- **L6:** stores
- **L7:** users → then `shopify_pending_links` (by `consumed_by_tenant`) → `tenants`

**app_user has no DELETE on 84 of these.** That doesn't matter to a definer function owned by postgres, but it rules
out doing the purge as app_user under RLS. Those 84: admin_alert_state, admin_tenant_flags, admin_tenant_snapshot,
analytics_inventory_sync, analytics_settings, audit_log, every bazar_* table (10), every billing_* table with tenant_id
(14), bin_counters, bin_events, bins, customer_data_requests, exchange_items, generic_conflict_scans, label_code_batches,
label_codes, label_run_lines, label_runs, magic_link_tokens, main_reconcile_part1_claims, main_reconcile_variant_state,
main_reconcile_writes, order_fulfillment_tracking, pack_print_batch_items, pack_print_batches, pack_print_jobs,
pack_session_orders, pack_sessions, paid_plans_announcement_state, password_reset_codes, **piece_events**,
place_count_scans, place_counts, plan_hold_shopify_syncs, portal_fee_rules, put_away_session_pieces,
put_away_sessions, receipt_factory_scans, **return_refunds**, return_request_amounts, **return_request_events**,
scan_pairings, scan_relay_events, shipment_tracking_changes, every shopify_return / exchange / fulfillment mirror table
(9), shopify_oauth_state, tag_sessions, tenant_ad_attribution, tenant_courier_simulation, transfer_send_batch_items,
transfer_send_batches, transfer_shopify_syncs, untracked_unit_intakes, untracked_unit_piece_links, user_ui_state.

### Group B — append-only by REVOKE only

`piece_events`, `return_refunds`, `return_request_events`, `shipment_status_history`, `audit_log`, `billing_receipts`
(its trigger is BEFORE UPDATE only). The owner can delete these. A whole-tenant purge stays the one exception, as in the
October kits.

### Group C — append-only by TRIGGER, even for the owner → NEEDS A DECISION

`billing_events` (`billing_events_append_only`, BEFORE UPDATE OR DELETE, plus a no-truncate trigger). Its FK to
`tenants` has no cascade, so **a tenant with any ledger row cannot be purged at all today**. After 10 Dec every real
tenant gets one: `trial_ended` / `moved_to_free_at_paid_start` / `trial_forfeited`. Ways out, best first:

- **(a) Recommended:** V287 changes the trigger function to let a DELETE through only when the transaction-local GUC
  `traced.purge_tenant` equals `OLD.tenant_id::text`. Only the purge function sets it (`set_config(…, true)`). `app_user`
  has no DELETE on the table, so only an owner-privileged session ever reaches the trigger — the same people who could
  drop it anyway. UPDATE and TRUNCATE stay refused for everyone.
- (b) `ALTER TABLE … DISABLE TRIGGER` inside the function: an ACCESS EXCLUSIVE lock on the whole ledger for every tenant
  for the length of the purge. No.
- (c) Never purge a tenant with ledger rows: after 10 Dec that is every tenant.

### Group D — money records → NEEDS A DECISION

`billing_receipts` are gap-free numbered receipts (`TRC-2026-000001`, from the global `billing_receipt_counters`, which
refuses DELETE). Deleting a paid tenant's receipts leaves holes in the series, and accounting / tax records normally
have to be kept for years.

**Recommendation for A4a:** a release check refuses any tenant that ever paid — any receipt, any succeeded charge
attempt, any `paid` period. A4a then purges only never-paid tenants: duplicates, test signups, abandoned trials (every
purge so far was one of these). Deleting a tenant that paid, with the money records kept anonymised, is its own later
design.

### Group E — kept-forever anti-abuse row → NEEDS A DECISION

`billing_trial_claims` ("claims are kept forever; account deletion is a future design" — CLAUDE.md S8). It has a plain
FK to `tenants`, so it can't outlive the tenant today. Options:

- **(a) Recommended:** V287 drops that one FK. The claim stays as a tombstone with a dangling `tenant_id`; the purge
  leaves it, the zero-rows check skips it by name, and it is backed up anyway. A re-signup on the same shop then gets
  `shop_already_claimed`, so no second trial — the anti-abuse rule holds.
- Add a wizard option "let this shop have a trial again" (deletes the claim). That is for the duplicate-account case,
  where the purged duplicate held the claim and the merchant's real account would otherwise lose its trial. My
  suggestion: offer it, default off, and record the choice in the run's params.

### Group F — admin / derived state (ON DELETE CASCADE from tenants)

`admin_alert_state` (rows with this tenant_id; global rows have NULL), `admin_tenant_flags`, `admin_tenant_snapshot`,
`main_reconcile_variant_state`, `tenant_ad_attribution`. All deleted explicitly. Snapshot and alert state are not worth
backing up but are cheap — backed up for uniformity.

### Group G — nullable `tenant_id`

- `webhook_events`: Bosta rows with no tenant are not this tenant's and stay.
- `shopify_oauth_state`: no FK; short-lived.

### Group H — no `tenant_id` column, still about the tenant

| Where | What | Purge does |
|---|---|---|
| `tenants` | the row | delete last |
| `shopify_pending_links.consumed_by_tenant` | FK, no cascade | delete |
| `admin_audit_log.details` | tenant ids in jsonb, append-only even for owner | **KEEP** (as asked) |
| `jobrunr_jobs.jobasjson` | tenant id in job args (no PII) | live jobs = release check; finished history left to JobRunr retention (6 h succeeded / 24 h deleted; FAILED stay — optional READ COMMITTED cleanup, never inside the purge transaction) |
| `billing_receipt_counters`, `billing_plans`, `bosta_*`, `ndr_codes`, `demo_leads`, `embedded_onboarding_attempts` | global / no tenant | untouched |
| In-memory | `TenantDirectory` (masked contact + dup HMACs), plan-usage cache (60 s), `TtlCache`s, Shopify PII-tier / scope caches per shop, token cache | expire on their own; `TenantDirectory.remove(tenant)` called after the purge |
| Shopify | app install, Traced location (merchant-owned), webhooks | not touched (no Shopify write); release check (§4) |
| Bosta | Traced webhook in merchant dashboard; booked CRP / exchange pickups | release check: nothing booked / in transit; merchant deletes the webhook |
| Kashier | customer ref, saved card tokens, agreement | release check: billing closed (cards `deleted` → token deleted at Kashier by the existing close-billing path) |

Global uniques freed by a purge: `users_email_unique` (owner/worker emails), `stores_shop_domain_key`, portal slug,
`shipments.tracking_number`, `webhook_events_idem`.

## 3. Proposed execution path

### Shape — hatch #20, two functions (like #18), both `SECURITY DEFINER`, owned by postgres (BYPASSRLS — the migration
refuses otherwise, the #18 pattern), `SET search_path = pg_catalog, public`, every relation schema-qualified,
EXECUTE **traced_admin only** (REVOKE from PUBLIC / app_user / anon / authenticated / service_role).

```
admin_purge_preview(p_tenant uuid) RETURNS jsonb      -- STABLE, read-only
admin_purge_execute(p_run uuid, p_tenant uuid) RETURNS jsonb   -- VOLATILE
```

**Why a preview function too.** The dry run and the release checks need cross-tenant reads that traced_admin can't do
(it has no privilege on any tenant table — CLAUDE.md A1b) and RLS can't give: other tenants' rows pointing at this one,
JobRunr, catalog counts over 135 tables. The preview returns **aggregates only**, under a key allowlist (#19's rule):
- per table: rows + estimated bytes;
- each release check: key, pass/fail, a count;
- the tenant's name, creation date and shop domains (all already shown by `admin_tenant_list` / `admin_resolve`);
- never a customer, phone, email or token.

`dry_run_hash` = sha256 of its canonical jsonb (keys sorted, `jsonb::text` is already canonical). It is computed **in
SQL** by one function (`admin_purge_preview_hash(jsonb)`, internal, no EXECUTE grant) so Java and SQL can never
disagree.

### `admin_purge_execute(p_run, p_tenant)` — exactly one transaction, nothing committed unless everything passes

1. `SET LOCAL lock_timeout = '5s'`.
   - The caller (`AdminDb`, Java) sets `statement_timeout` (e.g. `10min`) before the call. A timeout set inside a
     function doesn't re-arm the running statement's timer.
   - `set_config('traced.purge_tenant', p_tenant::text, true)`.
2. **Run row:** `SELECT … FROM admin_action_runs WHERE id = p_run FOR UPDATE`. Refuse with a distinct SQLSTATE /
   message code (`P0001`, `A4A_*`) unless:
   - it exists;
   - `kind = 'tenant_purge'`;
   - `tenant_id = p_tenant`;
   - `status = 'confirmed'`;
   - `executed_at IS NULL`;
   - `confirmed_at > now() - interval '10 minutes'` (the run's expiry);
   - **the step-up is checked in the DB, not trusted from Java:**
     - `confirm_session_id` → `admin_sessions` row of `created_by`, `stage = 'full'`, `revoked_at IS NULL`, not past
       `absolute_expires_at`, `step_up_at >= now() - interval '5 minutes'`;
     - `confirm_credential_id` → an `admin_webauthn_credentials` row of that admin that isn't disabled;
     - the admin's `admin_users` row is active.
3. **Tenant:** `SELECT … FROM tenants WHERE id = p_tenant FOR UPDATE` (the FK-writer fence, as in the kits). Refuse when
   any of these holds:
   - missing;
   - `is_demo`;
   - the DemoSeeder id;
   - in `tenant_courier_simulation` (review tenants have their own reset script);
   - on the protected list (pilot ids, frozen in the function).
4. **Re-run the preview inside the transaction**, after the lock: `admin_purge_preview(p_tenant)` → hash.
   - Different from `run.dry_run_hash` → `A4A_DRY_RUN_CHANGED` ("data changed — review again").
   - Any failed release check → `A4A_RELEASE_CHECK_FAILED` naming the check key.
   - Total rows over the cap (see risk 1) → `A4A_TOO_LARGE`.
5. **Coverage:** the function's frozen table list must equal the catalog's `tenant_id` tables (minus the documented
   keep-list: `billing_trial_claims` if decision E(a)). Otherwise refuse `A4A_COVERAGE` — a new table without a purge
   decision blocks every purge. The same assertion is a CI test (`AdminPurgeCoverageTest`, like `RlsTableCoverageTest`).
6. **Backup into schema `ops_backup`** — ONE table, not 135:
   - Table: `ops_backup.tenant_purge_rows(run_id uuid, tenant_id uuid, table_name text, row jsonb, backed_up_at
     timestamptz)`.
   - Created in V287, `REVOKE ALL … FROM app_user, anon, authenticated, traced_admin`, owner only — the CLAUDE.md rule.
   - Filled with `INSERT … SELECT p_run, p_tenant, '<t>', to_jsonb(x) FROM public.<t> x WHERE tenant_id = p_tenant`.
   - **Secrets nulled in the copy** (`row - 'access_token_encrypted' - …`): Shopify / Bosta tokens and keys, refresh
     token hashes, magic-link / reset codes, card tokens / agreement ids, scan-pairing secrets. Restoring the copy then
     means reconnecting, never reusing a dead credential. *(Decision — alternative: copy everything.)*
   - Restore = `jsonb_populate_record(null::public.<t>, row)` table by table, parents first. The runbook carries the
     script.
   - Retention: 30 days. A later registered action (or the runbook's SQL) drops the run's rows. CLAUDE.md: "drop the
     backup once the repair is confirmed".
7. **Delete**, in the frozen L0 → L7 order:
   - `WITH d AS (DELETE FROM public.<t> WHERE tenant_id = p_tenant RETURNING 1) SELECT count(*)`;
   - then `shopify_pending_links`, then `tenants`;
   - deleted must equal backed-up for every table, else `A4A_COUNT_MISMATCH`.
8. **Verify, still inside the transaction:**
   - 0 rows with `tenant_id = p_tenant` in every catalog table (keep-list excepted);
   - 0 `tenants` rows;
   - 0 `shopify_pending_links` rows for it.
   - No "other tenants unchanged" hash: every DELETE is `WHERE tenant_id = p_tenant` by construction, an FK from
     another tenant's row makes the DELETE itself fail (rollback), and row-text hashing is what stalled JobRunr. Proof
     that other tenants stay untouched lives in the test suite (counts and hashes before / after).
9. **Write the result:** `UPDATE admin_action_runs SET status = 'done', executed_at = now(), result = {per-table counts,
   backup rows, elapsed ms}`. Return the result.

**Fails safely mid-way = fully transactional.**
- Any error at any step rolls everything back: backup rows, deletes and the run row's status alike.
- Java then marks the run `failed`, in a NEW admin transaction, with `error` = SQLSTATE + our `A4A_*` code or constraint
  name only. It never copies Postgres's message text, which can contain values.
- A failed run is terminal: a new attempt is a new run with a new dry run and a new confirm.
- There is no partial state, so nothing to resume.
- Tested by forcing a failure late (a test-only planted row of another tenant pointing at the target, so the FK fails
  on the parent delete) and asserting: every count unchanged, no backup rows, run `failed`.

**Where it runs:** the admin pool (`AdminDb`, traced_admin), so admin_action_runs updates and the definer call share one
connection and one transaction.

### Freeze before purge → NEEDS A DECISION

The kits signed everyone out, then waited ≥ 30 min. Without that, a signed-in user's access token keeps working for up
to 30 min after the purge; every write fails with an FK error (500s in the log, no harm to data). Options:

- **(a) Recommended: registered action `tenant_freeze`** (same framework, passkey + typed name), executed by the same
  hatch as a second kind. `admin_purge_execute` dispatches on `kind`; or a third function `admin_tenant_freeze(p_run,
  p_tenant)` with the same run checks. It does exactly the Dolt revoke:
  - refresh tokens revoked (`revoked_reason = 'admin_freeze'` — V287 widens the CHECK if needed);
  - scan pairings revoked;
  - users inactive.
  
  The purge's release check then requires a done freeze run for that tenant ≥ 30 min old, and no refresh token issued
  since.
- (b) No freeze; accept up to 30 min of FK errors from a signed-in user.

## 4. Release checks — every one must pass, each shown with its count

Computed by `admin_purge_preview`, re-checked inside execute.

1. **Allowed tenant:**
   - not demo or the DemoSeeder id;
   - not simulated (review tenants → `review-tenant-reset.sql`);
   - not on the protected pilot list;
   - not flagged "keep" (if wanted: an `admin_tenant_flags` column — not proposed now).
2. **Frozen** (if decision 3a): a done `tenant_freeze` run ≥ 30 min ago; 0 active users; 0 unrevoked refresh tokens;
   0 live scan pairings.
3. **Shopify:**
   - no store row in `connected` / `error`;
   - every OAuth store row `disconnected` with `disconnect_reason = 'app_uninstalled'` (the app is gone from the shop,
     so no webhooks and no token use) — a "paused" store blocks: ask the merchant to uninstall;
   - custom-app rows: disconnected.
4. **No live courier work:**
   - no forward or return leg in `with_courier` / `returning` / `exception` (Bosta or generic);
   - no return request with `booking_status IN ('pending','failed_ambiguous')` or status `pickup_booked`;
   - no Bosta pickup scheduled for today or later.
5. **Billing (Kashier):**
   - no subscription in `active` / `past_due`;
   - no charge attempt `pending` / `failed_ambiguous` / `needs_review`;
   - no payment method with status `active` — run close-billing first; it deletes the token at Kashier;
   - no receipt or notice in `sending`;
   - **never paid:** 0 receipts, 0 succeeded attempts, 0 paid periods (decision D).
6. **No open sessions:**
   - no bazar event live (open / started);
   - no open pack / pickup / return / stock-take / put-away / tag session;
   - no transfer not closed / cancelled;
   - no piece `out_on_transfer`.
7. **Inbound queues drained:**
   - 0 `shopify_webhook_events` / `webhook_events` of the tenant not processed (`pending` / `processing` / `failed` with
     retries left);
   - 0 JobRunr jobs in ENQUEUED / SCHEDULED / PROCESSING / AWAITING naming the tenant — scan only those states (index
     on state, small set), never the history;
   - no recurring job naming it.
8. **Outbound Shopify writes settled:** no stock-sync claim `pending` (a write in flight with a token that may still
   work). `failed_ambiguous` is fine — the merchant is leaving.
9. **No cross-tenant references:** 0 rows of OTHER tenants in any of the 251 non-tenant-scoped FKs pointing at this
   tenant's rows (the 10-02 Jumi / test2 case). Generated from the catalog in the preview.
10. **Size within the A4a cap** (see risk 1).

**Shown, not blocking** — a merchant to-do list for the done screen:
- Traced location still in the Shopify admin;
- Bosta webhook to delete in the Bosta dashboard;
- trial claim kept / released.

## Risks found

1. **Speed: 268 FK columns have no index.** Examples: `piece_events.order_id`, `pieces.current_order_id`,
   `order_items.variant_id`, `pickup_shipments.shipment_id`, every `*_by` → users.
   - Deleting a parent row makes Postgres scan each such child table once per deleted row (the children are already
     gone, but the check still runs). Dolt (287 orders, 11k rows) took 14.5 s. A tenant with ~30k orders could take tens
     of minutes and hold its locks for that long.
   - Proposal:
     - rehearse on a prod-sized local restore and **set a row cap from that timing** (purge refuses `A4A_TOO_LARGE`
       above it; such tenants stay an ops kit);
     - `statement_timeout` 10 min;
     - after every purge, check JobRunr's heartbeat (the runbook does).
   - `SET session_replication_role = replica` (skip FK checks) is not an option: it needs superuser, and Supabase's
     postgres isn't one. Adding the indexes is a separate perf ticket.
2. **Admin pool statement timeout:** `AdminDb` sets its own `statement_timeout`. The purge call needs a per-call
   override (SET LOCAL before the call); I'll check `AdminDb` at build time.
3. **`webhook_events_idem` has no tenant:** a purged tenant's Bosta keys free up, and a re-signup on the same Bosta
   account will re-ingest. That's the intended behaviour (the Dolt re-signup worked).
4. ~~Soccer Corner~~ — was purged; the current tenant is a re-signup (corrected 2026-12-08).

## Decisions I need before writing the purge execution code

| # | Question | My recommendation |
|---|---|---|
| D1 | Hatch #20 = `admin_purge_preview` + `admin_purge_execute` (+ `admin_tenant_freeze` if D4a), owned by postgres, EXECUTE traced_admin only | approve |
| D2 | `billing_events` trigger lets DELETE through only under `traced.purge_tenant = OLD.tenant_id` (V287) | (a) approve |
| D3 | Refuse tenants that ever paid (receipts / succeeded charges / paid periods) in A4a | approve |
| D4 | Freeze action + 30-min wait before purge | (a) approve |
| D5 | Trial claim: drop the FK, keep the claim as a tombstone; wizard option to release it (default off) | approve |
| D6 | Backup = one `ops_backup.tenant_purge_rows` table, secrets nulled in the copy, 30-day retention | approve |
| D7 | Row cap set from a prod-sized rehearsal; bigger tenants stay an ops kit | approve |
| D8 | Shopify: require `app_uninstalled` on every OAuth store (block a paused store) | approve |

Step 1 (the `admin_action_runs` framework) does not depend on D2, D3, D5, D6 or D7. It does depend on D1 and D4: the
run row carries `confirm_session_id` for the in-DB step-up check, and `tenant_freeze` would be a second kind. I can
start Step 1 as soon as you answer those two.
