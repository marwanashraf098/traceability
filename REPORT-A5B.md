# REPORT — Super admin A5b: subscription actions on a merchant's behalf

ClickUp 123ru7v4r08 (epic 123ru7v3bxy). Migration **V294**.

**Status: Merged (main b5754bd4), deployed 2026-12-12 ~20:40 Cairo (prod V294), prod rehearsal passed.**

- **Prod checks (Marawan):** V294 applied OK (after V295, out-of-order); the guard allows the billing kinds; hatch #20
  still refuses everything but purge / sign_out; 19 definer functions; traced_admin grants on `admin_action_runs`
  unchanged (SELECT / INSERT / UPDATE); traced_admin has NO grant on `billing_subscriptions`.
- **Rehearsal on testMagicLink (3e745dba…) — PASSED:**
  - Extend trial +7 → trial end 16 Dec → 23 Dec; `billing_events` `trial_extended` actor = admin with the run id; the
    notice was sent.
  - Undo last extension → back to 16 Dec; `trial_extension_undone` actor = admin; extension days 0.
  - Retry the failed charge → refused (save card off); 0 charge attempts.
- **Found:** the Undo sends a notice of kind `trial_extended` (payload last_day 15 Dec) — the same e-mail as an
  extension. Logged as ClickUp 123ru7v4th4; not fixed in the close-out.

No new hatch, no SECURITY DEFINER, no new grant, no new dependency. No refund action anywhere (no caller of
`KashierClient.refund` was added; `PlanChangeGuardTest.g1` still holds).

## 1. What was built

Eight A4a action kinds, run through billing's own services (app_user, `runAs(tenant)`, normal RLS). Admin code calls
only `billing.onbehalf.BillingOnBehalf` (`preview` + `apply`); it never names a billing table.

| Kind | Typed name | What billing does | Merchant e-mail |
|---|---|---|---|
| `trial_extend` (1–30 days, ≤ 30 total) | no | `BillingTrialExtensions.extend` → `BillingSubscriptionWriter.setTrialExtension` | `trial_extended` (trial notices switch) |
| `trial_extend_undo` | no | removes the latest extension (only while the earlier end is still ahead) | `trial_extended` with the new dates |
| `complimentary_month` (monthly only) | **yes** | `BillingComplimentary.grant`: EGP 0 period, status `complimentary`; the renewal moves onto it, no charge, no receipt | `complimentary_period`: "Your next month is on us — your plan stays <plan>, next charge <date>" |
| `plan_downgrade` | no | existing `BillingPlanChangeService.schedule` (admin overload) — downgrade at the period end only | `downgrade_scheduled`, neutral admin wording |
| `cancel_at_period_end` | **yes** | `BillingPlanChangeService.cancel(tenant, actor)`, `cancel_source = 'admin'` | `cancel_scheduled`: "Your subscription will end on <date>" |
| `cancel_undo` | no | `BillingPlanChangeService.undoCancel(tenant, actor)` | `cancel_undone` |
| `receipt_copy` | no | `BillingReceiptSender.sendCopy`: oldest active owner, subject "نسخة / Copy · …"; the receipt's send-once status untouched | the copy itself |
| `retry_charge` | no | existing Pay now (`BillingRenewalService.payNow(tenant, actor)`), one attempt | the receipt, only if it succeeds |

Every kind: billing's dry run (subscription now → after, who is e-mailed and whether, notes, or a refusal with its
reason) → draft (the dry run frozen, hash computed by SQL) → passkey step-up < 5 min → typed name where marked →
execute: the dry run is re-run and must hash the same (else `A4A_DRY_RUN_CHANGED`, nothing applied) → confirmed →
executing (committed) → billing applies it in ONE transaction that writes a `billing_events` row with
`actor_type = 'admin'`, `actor_id` = the admin user, `details.admin_run_id` → done with `result {before, after, outcome}`
(audit `action_done` carries before / after; no card data, no PII) → every founder e-mailed (ids, codes, dates and the
allow-listed subscription fields only — `ActionNotices.BILLING_FIELDS`; anything that doesn't look like a code / date /
number is dropped).

Buttons: merchant page → Billing → "Subscription actions" (receipt copy offered there, with the receipt list);
Subscriptions page → an "Actions…" menu per row (every kind but receipt copy). History + run detail (dry run,
before / after) on the Actions page, with the eight kinds in its filter.

## 2. Your decisions, as built

- **0 — guard (V294):** traced_admin may move a run confirmed → executing → done / failed and write `result` /
  `executed_at` ONLY for the explicit allow-list of the eight billing kinds; sign_out / purge stay hatch-only. Hatch
  #20's body is unchanged — it already refuses any kind but sign_out / purge with `A4A_WRONG_KIND` before writing.
  Tested both directions (g3) and revert-checked.
- **0b — admin actor:** `billing.BillingActor` (admin user id + run id) on every ledger row an admin action writes;
  CHECK `billing_events_admin_actor` (an admin row must carry an actor id and `admin_run_id`). An admin Pay now attempt
  has `created_by` NULL — never a merchant user id. The run id is the idempotency key (`BillingActor.alreadyApplied`).
- **A — trial extension:** ONE function — `BillingLaunch.trialEndsAt(signup, extensionDays)`; the stored
  `trial_extension_days` feeds it; `trialEndsAt(jdbc, tenant)` reads them. ≤ 30 days total; "Undo last extension".
  CLAUDE.md's trial-end rule updated.
- **C / C2 — complimentary:** monthly only (yearly → `YEARLY_NOT_SUPPORTED` "Complimentary periods are for monthly
  plans only — a yearly plan's renewal day can't move by one month."), EGP 0 `complimentary` period treated as paid by
  the renewal job, no receipt, billing_events row, the merchant e-mail with your sentence.
- **D — exempt:** not built; the 8 billing callers untouched; the env list stays. Follow-up below.
- **4 — downgrade:** only through the existing schedule; no upgrades.
- **5 — cancel source 'admin'**, neutral wording; undo cancel the same way.
- **6 — receipt copy:** separate from the receipt's send-once status, subject marked "Copy".
- **7 — retry:** existing Pay now; refused with its reason while Kashier is off, save card off (prod today),
  renewals off / dry run, or Pay now off.

## 3. My calls on B, E–I (none adds money behaviour beyond your list)

- **B** Undo last trial extension — only while trialing and the earlier end is still ahead (`UNDO_WOULD_END_TRIAL`).
- **E** No upgrades (a plan above the current one → `UPGRADES_NOT_ALLOWED`; Free → "use Cancel").
- **F** Receipt copy as decided in 6.
- **G** An admin retry counts toward the owner's 3-a-day Pay now cap (counted through its `pay_now_claimed` admin
  ledger row), only for a past-due declined period.
- **H** New notices `trial_extended`, `complimentary_period`, `cancel_undone`; downgrade / cancel by an admin carry
  `source: admin` → neutral copy. None for exempt (not built).
- **I** Typed name for cancel and the free month only; passkey for every kind.
- Extra (from Step 0): a free month is refused while a cancel or a scheduled change is pending, while any payment is in
  flight, and when one is already there (current or next period) — one at a time.

## 4. New billing methods (all in `billing/`, all tested)

- `billing.BillingActor` (record) — `ledger(...)`, `alreadyApplied(...)`.
- `BillingLaunch.trialEndsAt(Instant, int)`, `trialEndsAt(JdbcTemplate, UUID, int)`, `MAX_TRIAL_EXTENSION_DAYS`.
- `BillingSubscriptionWriter.setTrialExtension(...)`, `clearCancel(...)` (the writer stays the ONE writer).
- `billing.trial.BillingTrialExtensions` — `planExtend / planUndo / extend / undo`.
- `billing.renewal.BillingComplimentary` — `plan / grant`; `BillingRenewalService` renewal branch `COMPLIMENTARY`.
- `BillingRenewalService.payNow(UUID, BillingActor)`, `payNowCheck(UUID)` (read-only dry run of Pay now).
- `BillingPlanChangeService.schedule(UUID, BillingActor, …)`, `cancel(UUID, BillingActor)`, `undoCancel(UUID, BillingActor)`.
- `BillingReceiptSender.copyCheck / sendCopy`, `BillingReceiptEmail.renderCopy`.
- `BillingNotices` kinds + `BillingNoticeEmail` copy for the three new notices and the admin wording.
- `billing.onbehalf.BillingOnBehalf` (the facade the panel calls) + `OnBehalfRefused`.

## 5. V294

Widens `admin_action_runs.kind`, re-creates `admin_action_runs_guard()` with the billing allow-list,
`billing_events.actor_type += 'admin'` (+ CHECK + index on `admin_run_id`), `billing_periods.status += 'complimentary'`
(+ CHECK amount 0), `billing_subscriptions.cancel_source += 'admin'`, `trial_extension_days` / `trial_extension_last_days`,
`billing_notices.kind` += 3. No grants (app_user already has the table rights billing uses).

## 5b. Fix before merge — "cancel wins" (your review, 2026-12-12)

A free month granted, then a cancel (by the owner through the normal owner path, an admin or a Shopify uninstall):
- the renewal at the period end skips the cancelled subscription, so the free month never starts and nothing is
  charged (this already held — the cancel skip comes before the complimentary branch);
- **new:** the period-end job (`BillingScheduledChangeJob`) ends the subscription as the cancel says and, in the SAME
  transaction, marks the pending complimentary period `void` with one `complimentary_period_voided` ledger row (actor
  system, reason cancel_at_period_end) — `BillingComplimentary.voidPendingOnCancelEnd`. No charge, no receipt;
- it is voided only at the end, never when the cancel is made, so an "Undo cancel" before the period end keeps the
  free month.

Test `c3_nextMonthFree_thenOwnerCancels_cancelWins_voided_noCharge`: grant → owner `POST /api/v1/billing/cancel` →
renewal at period end (renewals charging) → period-end job → subscription Free, period void, one voided ledger row, no
complimentary_period_started, no charge attempt, no receipt. Revert checks: removing the void call → c3 red; letting the
renewal ignore the cancel (it would start the free month) → c3 red. Follow-up 2 in §7 is closed by this.

## 6. Tests

**New tests (all green):**
- `AdminBillingActionsHttpAppUserTest` — 16 (whole app as app_user, panel on traced_admin): t1–t3 trial extend /
  limits / undo · c1–c2 free month (typed name, EGP 0 period, the renewal charges nothing; yearly refused) · x1 cancel
  + undo (typed name, neutral wording) · d1–d2 downgrade at period end / upgrade refused · r1 receipt copy (send-once
  status untouched) · p1–p2 retry (refused while renewals off, charges once; counts toward the daily cap) · g1–g5
  guards (passkey step-up, hash recheck, V294 guard + hatch #20 both ways, mode, admin actor CHECK).
- `BillingNoticeAdminActionsRenderTest` 5 and `ActionNoticesBillingLinesTest` 2 (no PII in founder e-mails).
- Frontend `billingActions.test.tsx` 4 (dry run → passkey, refusal shown, typed name only for cancel / free month,
  receipt copy only with receipts).

**Revert-to-confirm (each mutation turned these red; files restored):**

| Mutation | Red |
|---|---|
| V294 guard lets traced_admin execute any kind | g3 |
| typed-name check skipped | c1, x1 |
| dry-run hash recheck removed | g2 |
| renewal ignores the complimentary period | c1 |
| `trialEndsAt` ignores stored extension days | t1, t3 |
| admin retries not counted toward the daily cap | p2 |

**Rebase + counts (your OK, 2026-12-12, second round):** rebased onto origin/main **455a3fae** (V295 merged, V294
reserved for this branch). Commits on `admin-a5b`: d143c126 (A5b), 7e783dd3 (counts), plus this report.
- MigrationSmokeTest **294** files (V1–V295, V38 never used).
- NotTracedBackfillTest **239**.
- MigrationVersionGuardTest: 294 removed from `KNOWN_GAPS` (back to `Set.of(38)`), as main's comment asked.

**Before the run:** another worktree (`traceability-archive-guard`) was running its full suite. My run waited for it
(a check every 30 s) and started at 16:53, with no other suite running. It still took 1 h 44 min — load average 12–19
from other processes.

**Full backend suite (`mvn clean test`, 16:53 → 18:37):** 6,360 run, 2 failures + 1 error.
- Allowed: `ExchangeBackfillTest`, `ShopifyNativeReturnsMirrorTest.z1`.
- **`BillingPlanChangeHttpAppUserTest`: GREEN in the full run itself (17/17)**, as you required.
- `MigrationSmokeTest`, `NotTracedBackfillTest`, `MigrationVersionGuardTest`: green.
- `ShopifyInventoryTest.si9`, `PutAwayListHttpTest`: green in the full run.
- **NOT on your allowed list — `BillingReceiptsHttpAppUserTest` » ExceptionInInitializer.** Cause: "PSQLException:
  The connection attempt failed … SocketTimeoutException: Read timed out" while the class started (its test Postgres
  container didn't answer in time). The same failure BillingPlanChange had in the previous run. **Rerun alone: 15/15
  green.** A5b changed `BillingReceiptSender` (the copy send) — those 15 tests cover the receipt path and pass.
  **Your call:** accept it as the container-startup flake, or I rerun the whole suite.

**Combined billing + admin run (your request, 2026-12-12 19:34 → 19:39, no other suite running):** every test class
under `com.traceability.billing` and `com.traceability.admin`, plus MigrationSmokeTest, MigrationVersionGuardTest and
NotTracedBackfillTest: **103 classes, 749 tests, 0 failures, 0 errors (1 skipped) — BUILD SUCCESS.**
`BillingReceiptsHttpAppUserTest` 15/15 green in that run; AdminBillingActionsHttpAppUserTest 16/16;
BillingPlanChangeHttpAppUserTest 17/17; AdminActionsHttpAppUserTest (A4a) 9/9.

**Full frontend suite (`npx vitest run`, after the backend):** 2,915 run, 1 failure.
- **NOT on your allowed list — `bazarB6c.test.tsx` "no answer: Complete is re-sent with the SAME request id …"**
  (a timing test). **Rerun alone: 13/13 green.** **Accepted by you as a flake (2026-12-12).** A5b's frontend changes are only under `src/admin` and
  `src/test/admin`; nothing outside admin imports them.
- `test:browser` not run (no `ui.tsx` change).

**Final run before merge (after "cancel wins" + the rebase onto origin/main c3c0b34f, 2026-12-12 20:17 → 20:23, no
other suite running):** every billing + admin test class plus MigrationSmokeTest, MigrationVersionGuardTest,
NotTracedBackfillTest — **103 classes, 750 tests, 0 failures, 0 errors (1 skipped), BUILD SUCCESS.**
BillingReceiptsHttpAppUserTest 15/15, AdminBillingActionsHttpAppUserTest 17/17 (c3 included). The frontend was not
rerun: nothing outside `src/admin` / `src/test/admin` changed. Flyway runs with `out-of-order: true`, so V294 applies on
prod after V295 (the two are independent).

**V294 — re-checked after the combined run (2026-12-12 ~19:40):** still free on origin/main and every remote branch.
origin/main moved to **c3c0b34f** (the location archive guard, PR #24 — no migration; the only file both sides touched
is docs/PROGRESS.md). `admin-a5b` is still on 455a3fae: **rebase once more right before merging** (expect only a
PROGRESS.md conflict), then re-check V294.

## 7. Known follow-ups

1. **Undo-extension e-mail** (ClickUp 123ru7v4th4): Undo last extension sends a `trial_extended` notice — the same
   e-mail as an extension. It needs its own wording.
2. **Exempt from the panel** (billing session): a DB exemption column read by `BillingRollout.exempt`, only for
   trial / Free / row-less stores (exempting a paying store would make the undo charge a backdated period).
3. **Free month, then a month → year upgrade** before the free month starts: the complimentary period stays recorded
   but unused (the cancel case is done — "cancel wins", §5b).
4. **Payment history "Complimentary" line** for the owner (not in decision C).
5. **Voiding an unused free month from the owner screens:** the panel refuses a free month while a cancel / change is
   pending, but the reverse order isn't blocked in billing's owner paths (only the cancel end voids it).
6. **yearlyHostedUpgrade y4 time-of-day flake** (billing session, ClickUp 123ru7v4rnf).

Notes: while renewals are off / in dry run, a free month is recorded but only applied when renewals run (the dry run
says so) — a month that passes with renewals off is not "used up". The Subscriptions page's "Paid start" column shows
the signup-based date; the trial column shows the extended end.
