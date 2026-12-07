# Billing end to end — Kashier TEST mode on prod (test tenants only)

Status: **ready to run (tools built 2026-12-05, branch `feat/billing-test-tools`).** Tests marked **[needs X1–X4]**
use the test-only ops tools in §2 — deploy that build and set `TRACED_BILLING_TEST_TOOLS_ENABLED=true` first. Nothing
here charges real money. Kashier runs in
`KASHIER_MODE=test` with `KASHIER_ALLOW_TEST_IN_PRODUCTION=true`.

Read first: CLAUDE.md "Billing (Kashier)" (S1–S8), docs/PROGRESS.md (Kashier entries).

---

## 0. Ground rules

- **Who:** Marawan sets env vars, clicks the UI and enters test cards. Claude runs the read-only verify SQL and the ops
  calls Marawan approves.
- **Env changes:** edit `~/traceability/.env`, then
  `docker compose -f deploy/docker-compose.yml up -d --force-recreate app`. Use `--force-recreate`: a plain restart
  doesn't re-read env_file. Each test lists only the switches that change. Group the changes so you recreate as rarely
  as possible (§3 Phases).
- **SQL:** `docker run --rm postgres:16-alpine psql "<owner conn>" -v ON_ERROR_STOP=1 -c "…"`. All verify SQL is
  read-only (SELECT). The only writes are through the app (UI, ops endpoints, tools X1–X4).
- **Ops calls:**
  `curl -sS -X POST https://app.tracedtech.com/api/v1/ops/billing/<path> -H "X-Ops-Secret: $OPS" -H 'Content-Type: application/json' -d '<body>'`.
  Run every apply-able call **as a dry run first** (no `apply`), read the answer, then send `{"apply":true}`.
- **Never print key material.** No card token, agreement id, API key or Kashier body in chat or logs. Check logs only
  with the leak grep in §4.
- **Variables used below:** `A` = the existing test tenant "marwan" (active Plus, test card) — its id:
  `SELECT id FROM tenants WHERE name = 'marwan';` (ids and logins stay out of this file). `<A>` below = that id. `B` and `C` = fresh test tenants (§1.2).
- **Stop rule:** if something doesn't match "Expect", stop, don't retry, and report it with the verify output.
- **Kashier test card:** use the test Visa you used for S4 (ends 1019). A second test card number is needed for
  "another card" (T8.4); any Kashier test card that saves works.

### 0.1 The two switches that reach every real merchant today

Both are already ON in prod and stay on during the test. Neither changes what real merchants can do, because their
limits come from `Entitlements` and that is gated by the rollout list:
- `TRACED_BILLING_ANNOUNCEMENT_ENABLED=true` shows the bar and popup to every real merchant. This is intended.
- `TRACED_BILLING_TRIAL_ENABLED=true` creates trial rows for every new real signup and shows no bar to them (the bar
  needs the rollout list).

**`TRACED_BILLING_TRIAL_END_DRY_RUN=false` (used in T12) writes to every real merchant**: trial rows move to Free, and
tenants with no row get a Free row once their paid start date passes. **Safe window: before 2026-12-10 00:00 Cairo**,
no real merchant is due: the first real trial ends 13 Dec, and no tenant without a row reaches its paid start date
before 10 Dec. After that it does what go-live intends anyway (PROGRESS S8 follow-up (a): it must be false before
13 Dec). If the test runs past 10 Dec, decide before flipping it.

---

## 1. Setup

### 1.1 Preconditions (verify SQL, Claude)

```sql
-- P1: current state of A
SELECT s.state, s.plan_code, s.interval, s.plan_version, s.mode, s.anchor_at, s.current_period_start,
       s.current_period_end, s.cancel_at_period_end, s.scheduled_plan_code, s.past_due_since
  FROM billing_subscriptions s WHERE s.tenant_id = '<A>';
SELECT id, status, mode, brand, last4, exp_month, exp_year FROM billing_payment_methods
 WHERE tenant_id = '<A>' ORDER BY created_at;
SELECT kind, status, count(*) FROM billing_charge_attempts
 WHERE tenant_id = '<A>' GROUP BY 1, 2;
-- P2: nothing in flight / in review anywhere (must be 0 rows before starting)
SELECT tenant_id, kind, status FROM billing_charge_attempts
 WHERE status IN ('pending', 'failed_ambiguous', 'needs_review');
-- P3: no LIVE billing row exists (must be 0)
SELECT 'sub' t, count(*) FROM billing_subscriptions WHERE mode = 'live'
UNION ALL SELECT 'pm', count(*) FROM billing_payment_methods WHERE mode = 'live';
-- P4: A's Shopify store — plan-hold Shopify (T6) runs ONLY if this is a test store
SELECT shop_domain, status, connection_type FROM stores WHERE tenant_id = '<A>';
-- P6 (not SQL): Resend is on a PAID plan. The free plan's 100 emails / day runs out during a full run (2026-12-05:
--     quota reached at ~23:20 Cairo; every later billing email failed). Since 2026-12-05 the sweeps resend failed
--     emails (backoff ≥ 1 h after a quota error, 11 tries over ~57 h) and ops get ONE quota alert a day — but on the
--     free plan the run's email checks (V-NOTICE / V-RECEIPT "sent") fail until the quota resets (midnight UTC).
-- P5: A's usage (pieces counted toward the limit / active users / live locations)
SELECT (SELECT count(*) FROM pieces WHERE tenant_id = '<A>'
          AND status IN ('available','reserved','packed','awaiting_pickup','return_pending_inspection','damaged',
                         'on_hold','out_on_transfer','lost','destroyed')) pieces,
       (SELECT count(*) FROM users WHERE tenant_id = '<A>' AND active) users,
       (SELECT count(*) FROM locations WHERE tenant_id = '<A>'
          AND archived_at IS NULL) locations;
```

**STOP** if P2 or P3 returns any row. If P4 is not a test / dev store, **skip every plan-hold-Shopify step**: keep
`TRACED_BILLING_PLAN_HOLD_SHOPIFY_ENABLED=false`.

Before you start, save P1 and P5. The reset (§5) compares against them.

### 1.2 Test tenants

- **A ("marwan")**: renewals, decline, Pay now, upgrade, scheduled change, cancel, uninstall, keep, 3 AM downgrade.
- **B (new)**: sign up normally at `https://app.tracedtech.com/signup` with an address you control, e.g.
  `<test-login>+billing-b@…` (plus-addressing on the owner login you use for test tenants). It gets a trial now (trial switch on), ending at `BillingLaunch.trialEndsAt` = 19 Dec 00:00
  Cairo. B covers: trial bar, reminders, trial end → Free, Free limits, checkout from Free, chargeback.
- **C (new, optional, recommended)**: sign up the same way. C covers trial → paid directly (checkout while trialing).

`TRACED_BILLING_TENANTS` takes a comma-separated list of tenant UUIDs, spaces allowed. A bad entry **stops startup**
(`BillingRollout.parse`):

```
TRACED_BILLING_TENANTS=<A>,<B uuid>,<C uuid>
```

Get the ids with:
`SELECT id, name, created_at FROM tenants WHERE id IN (SELECT tenant_id FROM users WHERE email ILIKE '<test-login>+billing-%');`
Check that each one has a trial row:

```sql
SELECT tenant_id, state, trial_started_at, trial_ends_at FROM billing_subscriptions
 WHERE tenant_id IN ('<B>', '<C>');    -- expect trialing, trial_ends_at = 2026-12-18 22:00:00+00
```

B and C have no Shopify store, so no shop claim. A's shop already has its claim from V280.

---

## 2. Test-only ops tools (X1–X4) — BUILT

`billing.testtools.BillingTestToolsController` under `/api/v1/ops/billing/test/**`. No migration. Every endpoint:
1. Answers **404** before the body is read unless `TRACED_BILLING_TEST_TOOLS_ENABLED=true` (default false) —
   `BillingTestToolsOffFilter`.
2. Needs `X-Ops-Secret` (`OpsSecretGuard`: secret unset → 404, wrong → 403).
3. **Live guard, two layers.** Startup: with `KASHIER_MODE=live` the tools are OFF whatever the switch says (an ERROR
   line `TRACED_BILLING_TEST_TOOLS_ENABLED=true is ignored: KASHIER_MODE=live` — the app still starts, so a forgotten
   switch never blocks go-live). Per call: **409 `LIVE_MODE_REFUSED`** unless the RUNNING `KashierMode` is TEST
   (409 `KASHIER_OFF` when Kashier isn't configured), before any database or Kashier work.
4. **409 `NOT_IN_ROLLOUT`** unless `BillingRollout.on(tenant)` (under the tenant's RLS; demo / review never).
5. **409 `LIVE_SUBSCRIPTION_REFUSED`** if the tenant has ANY `mode = 'live'` row (subscription, payment method,
   customer, charge attempt).
6. Dry run unless `{"apply":true}` — the dry run answers what it would do and writes nothing.
7. Applied: ONE `billing_events` row (actor `ops`, type `test_tool_delete_card_token` | `test_tool_end_period_now` |
   `test_tool_backdate` | `test_tool_run_daily`, details = before / after values, never a token).
8. Never charges, refunds or writes to Shopify; subscription changes only through `BillingSubscriptionWriter`
   (`testReanchor`, `testSetPastDueSince`, `testSetTrialEnd` — guarded on the value read, `mode = 'test'`).

Call shape (on the server, never paste the secret into chat):
```bash
curl -sS -X POST https://app.tracedtech.com/api/v1/ops/billing/test/<tool> \
  -H "X-Ops-Secret: $TRACED_OPS_SECRET" -H 'Content-Type: application/json' \
  -d '{"tenantId":"<id>", ... }'            # add "apply":true after reading the dry run
```

- **X1 `delete-card-token {tenantId, apply}`**: decrypts the ACTIVE test card in memory and calls Kashier
  `deleteToken` once, with no transaction open. The payment method stays **active**, so the next `payWithToken` gets
  400 `invalid_card` → DECLINED → past_due (Kashier test has no declining card). Answers `outcome` (`DELETED`; anything
  else → 502 `KASHIER_DELETE_FAILED`, still one ledger row). Refused `ATTEMPT_IN_FLIGHT` / `NO_ACTIVE_TEST_CARD`.
- **X2 `end-period-now {tenantId, inDays?, apply}`**: re-anchors an ACTIVE test subscription: `current_period_end` =
  `anchor_at` = now − 1 min (`inDays` 0, the default) or now + `inDays` days (1–60; e.g. 10 for T3), and
  `current_period_start` = that end − 1 interval on the Cairo calendar. The next period is then exactly
  [end, end + 1 interval]. No period row changes. Refused `NOT_ACTIVE` (trialing / past_due / free),
  `ATTEMPT_IN_FLIGHT`, `OPEN_PERIOD`, `BAD_DAYS`. A scheduled change / cancel then "ends" at the next :20 / hourly run;
  `renew-now` is no longer NOT_DUE.
- **X3 `backdate {tenantId, what, days?, month?, year?, apply}`**, `what` ∈
  - `past_due_since` → now − (grace + 25 h), so `BillingDowngrade.downgradeAt` is already past (the answer shows it).
    past_due test subscriptions only (`NOT_PAST_DUE`).
  - `trial_ends_at` → `days` 0: now − 1 min; N (1–60): now + N days. Trialing rows only (`NOT_TRIALING`).
  - `card_expiry` → the active test card expires the month BEFORE the next renewal's month (Cairo), so the renewal is
    after the card's end; or `month` + `year` given (use this to put P1's values back).
  - ~~`keep_due`~~ **not built** (decision 2026-12-05): app_user may not UPDATE `billing_keep_runs.due_at` (V279 column
    grant) and no migration was wanted. A keep run after a move to Free applies at its real due time (7 days later);
    the keep step itself is tested at a boundary in T6 (it runs in the same transaction as the plan switch).
- **X4 `run-daily {tenantId, job, apply}`**, `job` ∈ `trial-reminders`, `card-expiry`, `plan-usage-notices`: runs the
  daily job's step for this one tenant now (`BillingTrialReminderService.remindTenant`,
  `BillingCardExpiryJob.scanTenant`, `PlanLimitNotices.sweepTenant`) — the job's own switches, rules and notice keys,
  so a second run queues nothing. Answers `queued`. Hourly jobs are not covered: wait for their minute (:05 trial end,
  :15 downgrade catch-up, :20 scheduled changes, :25 keep).

Tests: `BillingTestToolsHttpAppUserTest` (whole app as app_user: not in rollout → 409 and nothing changes, a live row
→ 409, ops secret, every dry run writes nothing, each tool applied), `BillingTestToolsLiveGuardTest` (running mode LIVE
→ 409 before any DB / Kashier / job call, for every tool; KASHIER_MODE=live → off at startup; switch off → 404 before
the body), `BillingTestToolsGuardTest` (source scans). Revert-checked: dropping the live-mode refusal, the rollout
check or the live-row check turns them red.

---

## 3. Phases (switch sets — recreate once per phase)

| Switch | Today (prod) | Phase 1 | Phase 2 | Phase 3 | Phase 4 |
|---|---|---|---|---|---|
| `TRACED_BILLING_TENANTS` | A | **A,B,C** | = | = | = |
| `TRACED_BILLING_TEST_TOOLS_ENABLED` (new) | — | **true** | = | = | = |
| `KASHIER_RENEWALS_ENABLED` / `TRACED_BILLING_RENEWALS_DRY_RUN` | true / true | = | = | = | = |
| `TRACED_BILLING_NOTICES_ENABLED` | false | **true** | = | = | = |
| `TRACED_BILLING_PAY_NOW_ENABLED` | false | **true** | = | = | = |
| `TRACED_BILLING_CARD_UPDATE_ENABLED` (new) | false | **true** | = | = | = |
| `TRACED_BILLING_PLAN_CHANGES_ENABLED` / `_DRY_RUN` | false / true | **true / false** | = | = | = |
| `TRACED_BILLING_UNINSTALL_CANCEL_ENABLED` | false | **true** | = | = | = |
| `TRACED_ENTITLEMENTS_ENFORCED` / `_DRY_RUN` | false / true | = | = | **true / false** | = |
| `TRACED_ENTITLEMENTS_NOTICES_ENABLED` | false | **true** | = | = | = |
| `TRACED_BILLING_KEEP_APPLY_ENABLED` / `_DRY_RUN` | false / true | **true / true** | **true / false** | = | = |
| `TRACED_BILLING_PLAN_HOLD_SHOPIFY_ENABLED` | false | false | **true** (only if P4 = test store) | = | = |
| `TRACED_BILLING_DOWNGRADE_ENABLED` / `_DRY_RUN` | false / true | **true / true** | = | = | **true / false** |
| `TRACED_BILLING_TRIAL_ENABLED` | true | = | = | = | = |
| `TRACED_BILLING_TRIAL_END_DRY_RUN` | true | = | = | = | **false** (§0.1 window) |
| `TRACED_BILLING_TRIAL_NOTICES_ENABLED` | false | **true** | = | = | = |
| `TRACED_BILLING_ANNOUNCEMENT_ENABLED` | true | = | = | = | = |

The renewal **daily job stays in dry run** for the whole test. Every real charge is made by `renew-now`, which
bypasses the renewals switch but still checks the rollout, mode and claim rules. So nothing is charged at 10:00 by
surprise. (The keep tests could run on Phase 1 alone, in dry run, if you'd rather not do Phase 2.)

Order: Phase 1 → T1–T5, T10 (dry run), T11 → Phase 2 → T6 → Phase 3 → T10 (enforced) → Phase 4 → T7–T9, T12–T14 →
§5 reset.

---

## 4. Test cases

Each test below lists: **S** switches (beyond its phase) · **Do** · **Expect** · **Verify** (Claude) · **Undo**.

Common verify snippets (`$T` = tenant id):

```sql
-- V-SUB
SELECT state, plan_code, interval, plan_version, mode, anchor_at, current_period_start, current_period_end,
       cancel_at_period_end, cancel_source, scheduled_plan_code, scheduled_interval, scheduled_plan_version,
       past_due_since, trial_ends_at, trial_end_reason FROM billing_subscriptions WHERE tenant_id = '$T';
-- V-ATT (latest 5)
SELECT id, kind, status, response_code, amount_minor, settled_by, send_started_at, charged_back_at, created_at
  FROM billing_charge_attempts WHERE tenant_id = '$T' ORDER BY created_at DESC LIMIT 5;
-- V-LEDGER (latest 10)
SELECT created_at, type, actor_type, details FROM billing_events WHERE tenant_id = '$T'
 ORDER BY created_at DESC LIMIT 10;
-- V-NOTICE
SELECT kind, notice_key, send_status, sent_at FROM billing_notices WHERE tenant_id = '$T' ORDER BY created_at DESC LIMIT 5;
-- V-RECEIPT
SELECT receipt_number, kind, amount_minor, card_last4, send_status, sent_at FROM billing_receipts
 WHERE tenant_id = '$T' ORDER BY issued_at DESC LIMIT 3;
-- V-PM
SELECT id, status, brand, last4, exp_month, exp_year, kashier_delete_requested_at, kashier_token_deleted_at,
       kashier_delete_error FROM billing_payment_methods WHERE tenant_id = '$T' ORDER BY created_at;
-- V-KEEP
SELECT trigger, boundary_key, due_at, status, plan_code, held_pieces, deactivated_users, archived_locations,
       released_pieces, reactivated_users, unarchived_locations FROM billing_keep_runs WHERE tenant_id = '$T'
 ORDER BY created_at DESC LIMIT 5;
```

Leak check after each test (Marawan runs it on the server). Expect **0**:
`docker compose -f deploy/docker-compose.yml logs app --since 30m | grep -ciE 'cardDataToken|ccvToken|agreementId|apiKey|ksk_'`

---

### T1 — Baseline + /me keys (Phase 1)
- **Do:** Sign in as A's owner, then as B's owner. Open Settings › Billing.
- **Expect:** A: plan Plus, next renewal date, usage bars, a Plan change panel. B: the trial bar (owner and manager),
  "Your trial ends 19 Dec", no announcement bar. A worker of B sees no bar.
- **Verify:** V-SUB for A and B. B: `trialing`. App log `billing trial` lines for B, none for real tenants.
- **Undo:** none.

### T2 — Renewal success + receipt + payment history (A)
- **Do:** `renew-now {"tenantId":"<A>"}`. It charges the next period early.
- **Expect:** 200 `outcome` = success, `attemptStatus: succeeded`, `currentPeriodEnd` +1 month. Receipt
  email `[TEST]` "Payment receipt" to A's oldest owner, Arabic first, `TRC-TEST-2026-…`. Settings › Billing › Payment
  history shows the renewal as paid.
- **Verify:** V-ATT (renewal succeeded, `settled_by` response or lookup), V-SUB (period advanced, anchor unchanged),
  V-RECEIPT (kind renewal, sent), V-LEDGER (`renewal_claimed`, `renewal_succeeded`, `subscription_advanced`, `receipt_issued`), `billing_periods` new row 'paid'.
- **Undo:** none (test money). The reset (§5) closes it.

### T3 — Card-expiry email (A) [needs X3, X4]
- **Do:** record P1's `exp_month` / `exp_year`. X2 `{"tenantId":"<A>","inDays":10}` → apply (the renewal is now
  within the 30-day horizon). X3 `{"tenantId":"<A>","what":"card_expiry"}` → apply. Then X4 `card-expiry`.
- **Expect:** a `card_expiring` notice to all of A's owners, sent once. Running X4 again queues nothing (same key).
- **Verify:** V-NOTICE (`card_expiring`, key `<pm_id>:<renewal month>`, sent), V-PM (exp = the month before the
  renewal).
- **Undo:** X3 `{"what":"card_expiry","month":<P1 month>,"year":<P1 year>}` → apply. (§5 closes the card anyway.)

### T4 — Upgrade with proration (A: Plus → Pro, monthly)
- **Do:** Settings › Billing › Change plan › Pro monthly. Read the quote, then confirm.
- **Expect:** the quote is (1199 − 999) × days left / days in period, floored to EGP. A charge with that amount
  succeeds. The plan becomes Pro now with the same period end. A receipt of kind `proration`. A charge under 5 EGP
  switches free of charge (ledger reason `under_minimum`).
- **Verify:** V-ATT (kind `proration`, succeeded, amount = quote), V-SUB (pro, plan_version 1, period unchanged),
  V-RECEIPT, V-LEDGER (`plan_upgraded`). Also `GET /billing/plan-change/quote` from the UI matches the amount.
- **Undo:** T5 goes back to Plus.

### T5 — Scheduled downgrade + undo + cancel at period end + undo (A, on Pro)
- **Do:** (a) Change plan › Plus monthly → "from <period end>". (b) Undo it. (c) Schedule Plus again. (d) In another
  run: Cancel plan → Undo.
- **Expect:** (a) `scheduled_plan_code = plus` and the version frozen; a `downgrade_scheduled` email. (b) cleared.
  (d) `cancel_at_period_end = true`, `cancel_source = owner`, a `cancel_scheduled` email; Undo clears it. A scheduled
  change and a cancel never exist together (CHECK).
- **Verify:** V-SUB after each step, V-LEDGER, V-NOTICE.
- **Undo:** leave (c) in place for T6.

### T6 — Choose what to keep + plan hold at the boundary (A: Pro → Plus) [needs X2]
A runs over Plus's limits. Plus allows 2 users and 1 location; A has P5 (5 users and 8 locations last time).
- **6.1 dry run (Phase 1, keep dry run on):** Settings › Billing › "Choose what to keep". Pick 2 users and the main
  location. Save. Then X2 → apply. **Then run `renew-now` for A at once** (2026-12-05 run): a scheduled change completes
  only when its renewal charges. The :20 job enqueues the renewal at the frozen Plus version, but with
  `TRACED_BILLING_RENEWALS_DRY_RUN=true` the renewal only logs `DRY RUN would charge` and nothing switches.
  - **Expect:** the renewal at 999 succeeds, plan → Plus. Keep run `dry_run`, log line
    `plan keep DRY RUN … WOULD DEACTIVATE users=3 WOULD ARCHIVE locations=7 …`. Nothing moved.
- **6.2 apply (Phase 2):** needs a fresh boundary. Upgrade back to Pro (T4), schedule Plus again, X2, then
  `renew-now` right away (as 6.1 — not the :20 job while renewals are a dry run).
  - **Expect:** keep run `applied`. Users not chosen → `deactivated_reason = 'plan'` and signed out. Locations not
  chosen → `archive_reason = 'plan'`. Their sellable pieces → `plan_held`. With hold-Shopify on: one
  `plan_hold_shopify_syncs` row `pushed`, −N per variant at Main only. A `pieces_held` email.
  - **Check by hand:** a pick scan of a held piece says "Held by your plan — upgrade to sell it". Lookup adjust gives
    409 `PIECE_PLAN_HELD`.
- **6.3 restore:** upgrade Plus → Pro (T4 flow).
  - **Expect:** up to 5 users and 3 locations restored, only those put aside by the plan. A user deactivated by hand
    stays deactivated. Pieces released at restored locations. `plan_release` +1 claims only for holds that were
    `pushed`. A `plan_restored` email.
- **Verify:**
```sql
SELECT id, email, active, deactivated_reason FROM users WHERE tenant_id = '<A>';
SELECT id, name, archived_at, archive_reason FROM locations WHERE tenant_id = '<A>';
SELECT status, count(*) FROM pieces WHERE tenant_id = '<A>' GROUP BY 1;
SELECT status, reason, deltas, attempt_count, error, pushed_at FROM plan_hold_shopify_syncs WHERE tenant_id = '<A>';
SELECT trigger_type, status, skip_reason, count(*) FROM shopify_inventory_adjustments
 WHERE tenant_id = '<A>' AND trigger_type IN ('plan_release') GROUP BY 1, 2, 3;
```
  Plus V-KEEP and V-LEDGER (`plan_keep_applied`, `plan_keep_restored`). In Shopify admin, check the test store's Traced
  Main on-hand moved −N and then +N.
- **Undo:** §5 upgrades A to Max before closing, which restores everything the plan put aside.

### T7 — Uninstall cancel (A, needs P4 = an OAuth test store)
- **Do:** In the test store's Shopify admin, uninstall Traced. Check the result. Then reinstall from the App Store
  listing (it relinks). Then Settings › Billing › Undo.
- **Expect:** `cancel_at_period_end = true`, `cancel_source = 'shopify_uninstall'`. The reinstall **does not** undo
  it (decided 2026-12-04). The owner's Undo clears it.
- **Verify:** V-SUB, V-LEDGER, `SELECT status, disconnect_reason, reconnected_at FROM stores WHERE tenant_id='<A>'`.
- **Undo:** reinstall + Undo (above).

### T8 — Decline → past_due → Pay now (saved card) → Pay now (another card) (A) [needs X1]
- **8.1** X1 `{"tenantId":"<A>"}` → dry run → apply. Expect `deleted`. The payment method stays `active`.
- **8.2** `renew-now`.
  - **Expect:** a fast 400 `invalid_card`, so attempt `declined`, subscription `past_due`, `past_due_since` set. A
    `payment_failed` email to all owners. A's owner sees the past-due bar, which beats any other bar.
- **8.3** Settings › Billing › Pay now (saved card).
  - **Expect:** declined again (`invalid_card`), still past_due. After 3 such tries in one Cairo day, Pay now is
    refused (daily cap).
- **8.4** Pay now › Use another card. Kashier hosted page, enter the second test card.
  - **If it fails with "The payment page couldn't be opened"** (2026-12-05: Kashier answered createSession with HTTP
    403 three times; a retry 40 min later worked, and the same request sent by hand from a laptop was accepted): wait
    and retry. Kashier's reason is now logged — `grep "Kashier createSession refused"` in the app logs — and the
    `recovery_payment_failed` ledger row carries `http_status` / `kashier_code`. The error shows inside the past-due
    panel.
  - **Expect:** attempt kind `recovery` succeeds through `BillingActivationService`. Subscription `active`, **same
    anchor**, period paid. The new card `active`, the old one replaced or deleted. A receipt.
  - The old token's deletion runs after commit. **Expect it to fail** (X1 already deleted it at Kashier):
    `kashier_delete_error` is set, there's an ops alert email, and the sweep retries up to 5 times and then alerts
    "delete it by hand". That is correct behaviour here. Mark the old card's deletion as done in §5.
- **Verify:** V-SUB, V-ATT, V-PM, V-NOTICE, V-RECEIPT, V-LEDGER (`renewal_declined`, `pay_now_claimed`, `recovery_checkout_started`, `recovery_payment_succeeded`, `subscription_recovered`, `card_saved`).
- **Undo:** none needed. A is active again on the new card.

### T9 — 3 AM move to Free + keep step 7 days later (A) [needs X1, X3]
- **9.1 (Phase 1, downgrade dry run):** X1 on the new card → `renew-now` → declined → past_due. X3 `past_due_since` →
  apply. Wait for :15.
  - **Expect:** log `billing downgrade DRY RUN: would downgrade tenant=<A> …`. Nothing changes.
- **9.2 (Phase 4, downgrade live):** wait for :15.
  - **Expect:** subscription `free`, open periods `unpaid`, a `downgraded` email, a `billing_keep_runs` row
    `past_due_free` `pending` due in 7 days. Users untouched now.
- **9.3** The keep run is due 7 days after the move (X3 has no `keep_due` — see §2). Either come back after it's due
  and wait for :25, or skip 9.3 (the keep step is covered by T6) and let §5 deal with the pending run.
  - **Expect (when it applies):** keep run `applied` with Free limits (1 user, 1 location, 150 pieces): extra users deactivated (reason
    plan), extra locations archived, pieces held per the default rule (FIFO keep) or A's saved choice. A
    `pieces_held` email. While on Free and over limits, the owner sees the restricted bar.
- **Verify:** V-SUB, V-KEEP, the T6 queries, V-LEDGER (`downgraded_to_free`, `plan_keep_applied`).
- **Undo:** §5 (checkout to Max restores).

### T10 — Plan limits: dry run, then enforced
Enforcement covers only the three tenants. Use A on Free (after T9) and B on Free (after T12).
- **10.1 dry run (Phase 1) — skipped in practice (2026-12-05 run):** covered by the S6b `entitlement WOULD BLOCK`
  lines already in the logs and by the keep dry runs (T6.1). Do it only if those lines are missing.
  As A's owner: add a user, add a location, finalize a receiving session.
  - **Expect:** all succeed. Log lines `entitlement WOULD BLOCK tenant=<A> action=… dimension=users|locations …`.
- **10.2 enforced (Phase 3):**
  - B on Free (150 pieces): receive 140 pieces → OK. Then a receipt of 20 → **409 `PIECE_LIMIT_REACHED`**,
    remaining 10, and the receipt stays open. Then receive 10 → OK (150 / 150).
  - A: add user → 409 `USER_LIMIT_REACHED`. Add location → 409 `LOCATION_LIMIT_REACHED`.
  - Analytics pages → 404 `FEATURE_NOT_IN_PLAN` (hidden). Bazar "new event" → 404. A live bazar would still finish.
  - Notices: B at 100 % → a `limit_100` email at 09:45 (or X4 `plan-usage-notices`), once per epoch. 80 % first if
    you stop at 120–149.
- **10.3 never blocked (enforced):** on A (over its users / locations limits) and B (at 150 / 150):
  - Pick + pack an order and close a pickup session. Needs A's test store orders.
  - Scan returns intake and restock.
  - A transfer, on A, between two live locations (do it before T9 archives them, or on a restored A).
  - A stock take count, Lookup → damaged → Back to good, lost → Found it.
  - **Expect:** none returns `*_LIMIT_REACHED`. A return may push B over 150. That's allowed: the owner sees
    restricted, nothing is refused.
- **Verify:** for each refusal, the 409 body {dimension, limit, counted, adding, remaining}. The per-tenant count:
```sql
SELECT count(*) FROM pieces WHERE tenant_id = '<B>' AND status IN ('available','reserved','packed','awaiting_pickup',
  'return_pending_inspection','damaged','on_hold','out_on_transfer','lost','destroyed');
```
- **Undo:** after T13, set Phase 3 back to dry run (§5). Delete B's pieces? No: B is closed in §5, and its pieces are
  harmless test data.

### T11 — Trial bar + reminders (B) [needs X3, X4]
- **Do:** X3 `{"tenantId":"<B>","what":"trial_ends_at","days":3}` → apply. Then X4 `trial-reminders`. Repeat with
  `days` 1. Then try `days` 7 again.
- **Expect:** `trial_reminder` T3 sent, then T1. The bar reads "3 days left" and then "1 day left". Owner and manager
  can dismiss it (`POST /me/billing-trial`), and it comes back at the next threshold.
  - **"days 7 again" sends a fresh T7 — that is correct** (2026-12-05 run): moving `trial_ends_at` moves the date, and
    the notice key is `T<n>:<date>`, so it is a new reminder, not a repeat. The rule to check is: **no earlier
    threshold is sent together with a later one** — each X4 run sends at most ONE reminder, the smallest threshold
    ≥ days left (never a T7 alongside a T3), and the same key is never sent twice.
- **Verify:** V-NOTICE (keys `T3:<date>`, `T1:<date>`), `paid_plans_announcement_state.trial_bar_dismissed_at`.
- **Undo:** T12 ends the trial.

### T12 — Trial end → Free + keep step (B) [needs X3; Phase 4 — §0.1 window]
- **Do:** X3 `trial_ends_at` days 0 → apply. Wait for :05.
- **Expect:** B `free`, `trial_end_reason = 'expired'`, ledger `trial_ended` (`billing_on: true`), a `trial_ended`
  email. Keep run `trial_end` pending, due end + 7 days. Entitlements switch to Free at once (before the job) because
  the trial check uses the DB clock. The app log shows **no** `trial end WOULD MOVE` / `billing trial ended` line for
  any non-test tenant.
- **Then (7 days later, at :25 — or skip, see T9.3):** the `trial_end` keep run applies.
  - **Expect:** B has 1 user and 1 location and is under 150 pieces, so status stays NOTHING (no hold).
  - Variant: keep run after T10's 150 pieces + 1 return → the newest piece is held.
- **Verify:** V-SUB, V-KEEP, V-LEDGER, V-NOTICE.
```sql
SELECT count(*) FROM billing_events WHERE type IN ('trial_ended','moved_to_free_at_paid_start')
   AND created_at > now() - interval '2 hours';
```
  The count must equal the test tenants only.
- **Undo:** T13 checkout.

### T13 — Checkout from Free + trial → paid (B, C)
- **13.1 B (Free):** Settings › Billing › Plus monthly → Kashier hosted page → test card.
  - **Expect:** `/billing/return` strips the query. Then `confirming` → `active`. A first attempt succeeds, the card
    is saved (encrypted `v2:`), the subscription is active, mode test, anchor = now. A receipt of kind `first`.
    Payment history shows it.
- **13.2 C (trialing):** the same checkout.
  - **Expect:** the trial remainder is dropped, `trial_end_reason = 'paid'`, the subscription is active.
- **Verify:** V-SUB, V-ATT (kind first), V-PM, V-RECEIPT,
  `SELECT verify_result, count(*) FROM billing_webhook_events WHERE tenant_id IN ('<B>','<C>') GROUP BY 1;` (expect
  confirmed), and the leak grep.
- **Undo:** §5 close.

### T14 — Chargeback ops (B, active)
- **Do:** `POST attempts/<B's first attempt id>/chargeback {}` (dry run) → `{"apply":true}`. Then `…/chargeback/resolve`
  dry run → apply.
- **Expect:** the attempt stays `succeeded` with `charged_back_at` set. The subscription goes `past_due` (reason other,
  **no Pay now** offered). A `payment_failed` email. Resolve sets `chargeback_resolved_at` and changes nothing else
  (B stays past_due). With downgrade live, the next :15 after the 03:00-rule time moves B to Free. That's expected.
- **Verify:** V-ATT, V-SUB, V-LEDGER (`chargeback_recorded`, `chargeback_resolved`).
- **Undo:** §5 close.

### T15 — Bar priority (any time after T8 / T11)
| Tenant state | Owner sees |
|---|---|
| A past_due (T8.2) | past-due bar only |
| A on Free and over limits, enforced (T9 / T10) | plan-limit (restricted) bar |
| B trialing (T11) | trial bar; no announcement in /me for any role |
| A active, under limits | announcement bar (still on until 10 Dec), or nothing |

- **Verify:** `/me` JSON keys in DevTools. `billingNotice`, `planLimitNotice`, `billingTrial` and
  `paidPlansAnnouncement` should appear only as expected.

### T16 — Change card (A, active) [after the Change card deploy] — **PASSED 2026-12-07**
**Result (2026-12-07, prod, TEST mode, tenant A 9051048a-48bc-4dc9-ba56-86bb3e89bd5d, main e6988c23 / V285):** Plus
checkout → switch on → Change card → `card_verify` 1.00 EGP `succeeded` (settled by the webhook); receipt
TRC-TEST-2026-000013 kind `card_check` sent; new payment method `active` (`v2:` ciphertext), old one `deleted` and its
Kashier token deleted (no error); plan / period / anchor unchanged. 16.3: `renew-now` charged EGP 999 on the new card,
anchor unchanged. A closed back to Free afterwards; `TRACED_BILLING_CARD_UPDATE_ENABLED` back to false.

Needs `TRACED_BILLING_CARD_UPDATE_ENABLED=true` and a **second** test card (not the card A pays with now). First proof
of the 1.00 EGP card-check session against Kashier (no spike re-run — the request is the first-payment session with
amount "1.00").
- **16.1** Settings › Billing › Payment method shows A's card (brand, •••• last 4, expiry). Change card → the dialog
  says "We charge EGP 1 to check your card. It isn't refunded." → Continue to Kashier → enter the second test card.
  - **If "The payment page couldn't be opened"**: same as T8.4 (Kashier 403s, wait and retry). The error shows inside
    the Payment method card; the `card_update_failed` ledger row carries `http_status` / `kashier_code`. 3 starts per
    Cairo day, then `CARD_UPDATE_LIMIT`.
- **16.2** Back on `/billing/return`. **Expect:** "Card updated. Your renewals now use {brand} •••• {last4}." Settings ›
  Billing shows the new card.
  - **Expect (DB):** attempt kind `card_verify`, `amount_minor` 100, `succeeded`, `payment_method_id` = the new card. New
    card `active` with the second card's last 4; the old row `deleted`, `kashier_delete_requested_at` set and — within a
    minute (BillingTokenDeleteJob) — `kashier_token_deleted_at` set (its token is gone at Kashier). Subscription:
    `plan_code`, `interval`, `plan_version`, `anchor_at`, `current_period_start / _end` **unchanged**; no
    `billing_periods` row. A receipt of kind `card_check` for EGP 1 ("Traced · Card check", `[TEST]`) emailed to the
    oldest owner; Payment history lists "card check".
- **16.3** `renew-now` for A. **Expect:** the renewal charges the **new** card (the Kashier dashboard's masked card =
  the second card), `succeeded`, **same anchor** (the next period starts at the old period end).
- **Verify:** V-SUB, V-ATT, V-PM, V-RECEIPT, V-LEDGER (`card_update_started`, `card_updated` with
  `replaced_payment_method_id` / brand / last4 — never a token).
- **Undo:** none needed. A stays active on the second card (T8's X1 can delete it at Kashier as before).

---

## 5. Reset to the go-live baseline

Goal: no test subscription, card or in-flight attempt; nothing held by a plan; switches back to the "Today" column of
§3, plus the test tools off. The billing ledger, receipts, receipt counters, notices and trial claims are append-only
or permanent. They stay, and they're all test-mode or test-tenant rows.

1. **Nothing in flight:** run P2. It must return 0 rows. Resolve any stuck renewal with
   `attempts/<id>/resolve` (dry run → apply).
2. **Undo plan holds first.** `close` does NOT run the keep step (an accepted v1 gap). For A, check out to Max (T13
   flow), or upgrade if A is active. **Expect** the keep restore: every `plan_held` piece released, every user / location
   with reason `plan` back, `plan_release` +1 claims for pushed holds. Verify:
   ```sql
   SELECT count(*) FROM pieces WHERE tenant_id = '<A>' AND status = 'plan_held';            -- 0
   SELECT count(*) FROM users WHERE tenant_id = '<A>' AND deactivated_reason = 'plan' AND NOT active;  -- 0
   SELECT count(*) FROM locations WHERE tenant_id = '<A>' AND archive_reason = 'plan' AND archived_at IS NOT NULL; -- 0
   SELECT status, count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = '<A>' GROUP BY 1;  -- none pending / ambiguous
   ```
   Compare users and locations with P5 (users deactivated by hand stay as they were). Do the same for B if a hold
   happened.
3. **Close billing for A, B and C:** `POST /api/v1/ops/billing/tenants/<id>/close {}` → read the dry run →
   `{"apply":true}`.
   - **Expect:** Free now, open periods void, cards `deleted` and a `BillingTokenDeleteJob` for each.
   - The card deleted by X1 / the T8.4 old card will fail at Kashier (it's already gone). After 5 tries you get a
     "delete it by hand" alert. Leave it: the token no longer exists at Kashier.
   - Verify:
   ```sql
   SELECT tenant_id, state, mode, plan_code FROM billing_subscriptions WHERE tenant_id IN ('<A>','<B>','<C>');  -- free
   SELECT tenant_id, status, kashier_token_deleted_at, kashier_delete_error FROM billing_payment_methods
    WHERE tenant_id IN ('<A>','<B>','<C>');   -- no 'active'
   SELECT status, count(*) FROM billing_periods WHERE tenant_id IN ('<A>','<B>','<C>') GROUP BY 1;  -- no 'open'
   SELECT trigger, status FROM billing_keep_runs WHERE tenant_id IN ('<A>','<B>','<C>') AND status = 'pending';  -- 0 rows
   ```
   If a pending keep run is left (A's `past_due_free` from T9, B's `trial_end` from T12 — X3 can't make them due), it
   applies at Free when due, 7 days after the move: on A that can hold pieces and push a Shopify −N to the test store.
   Either let it (test tenants only) or check out / upgrade before it's due (the upgrade cancels it). PROGRESS S10 (e) is covered by this step.
4. **Switches:** put `.env` back to the "Today" column of §3. Remove `TRACED_BILLING_TEST_TOOLS_ENABLED`, then
   recreate. Decide separately:
   - `TRACED_BILLING_TENANTS`: keep only A, or drop B / C. Their rows are Free and harmless.
   - `TRACED_BILLING_TRIAL_END_DRY_RUN`: **must be false before 13 Dec** (PROGRESS S8 follow-up (a)). Leaving it
     false after the test is fine if the date has passed 10 Dec or you accept §0.1.
   - Everything else in PROGRESS "S10 switch-on list" waits for go-live (S10), not for this reset.
5. **Test users:** deactivate B's and C's owners (Settings › Team, from an owner of each). Optional.
6. **Final check:** P2 and P3 return 0 rows. The leak grep over the whole test window returns 0. JobRunr shows 0
   failed billing jobs.
7. Write the outcome in docs/PROGRESS.md (a "Billing E2E test-mode run" entry: dates, results per T, follow-ups).

---

## 6. Not covered (and why)

- **Live-mode** anything. Go-live (S10) has its own checks.
- **The renewal DAILY job charging** (10:00, DUE_SQL). It stays dry run. Its selection is proven by the dry-run log
  line ("would charge" for A when due) and by BillingRenewalHttpAppUserTest. All test charges go through renew-now.
- **One trial per Shopify shop** (forfeit). It needs a shop that has a claim but isn't linked to any tenant, which
  prod normally doesn't have. It's covered by BillingTrialHttpAppUserTest.
- **Card update while active.** Not built (S7a deferred).
