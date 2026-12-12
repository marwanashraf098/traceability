# Super admin A5b — Step 0: map (no code)

Branch `admin-a5b` (worktree `~/Documents/traceability-a5b`, from origin/main c22999fe). ClickUp 123ru7v4r08.

**Next free migration: V294.** origin/main ends at V292 (A4a); V293 is taken by `feat/deleted-variants-part-b`
(`V293__variants_shopify_deleted.sql`, pushed, also in worktree `traceability-c2`). Other worktrees / branches: max V291.
`claude/project-thread-kmyvft` still carries a stale `V291__auth_email_case_insensitive.sql` that must be renumbered
before it merges (not this branch's problem, flagged).

---

## 1. The finding that shapes everything: A4a's framework can't execute a billing action as it stands

A4a's actions are executed **inside hatch #20** (`admin_purge_execute`, SQL, owner, BYPASSRLS). The framework is built
around that:

| A4a piece | What it assumes | Why it breaks for A5b |
|---|---|---|
| `admin_action_runs.kind` CHECK | `kind IN ('sign_out','purge')` | new kinds need a migration |
| dry run + hash | written by SQL from `admin_purge_preview(...)`, "never computed by Java" | billing dry runs must be read in Java under `runAs` + RLS (billing state, plan prices, Kashier mode, switches) |
| `admin_action_runs_guard` trigger | traced_admin may never set `executing` / `done` / `result` — "only the purge hatch executes a run" | billing actions must run in Java on **app_user** (your rule: call billing services under runAs, normal RLS) — so traced_admin has to record the outcome |
| step-up | checked in Java AND again in the hatch from `admin_sessions` | no hatch on the billing path → Java only (it can re-read the session row, as `sessions.stepUpCredential` does) |

**Proposed shape (needs your OK — it relaxes an A4a guard, no new hatch / grant / definer):**

- V294: widen the kind CHECK to the approved billing kinds; change `admin_action_runs_guard` so traced_admin may move a
  run of a **billing kind only** `confirmed → executing → done` and write its `result`. `sign_out` / `purge` keep the
  hatch-only rule exactly. Everything else of the guard (identity immutable, ended stays ended, only a draft is
  confirmed) unchanged.
- New package `admin.billing.actions` (Java): dry run = a read under `runAs(tenant)` + `@Transactional(readOnly)` on
  app_user that calls billing's own quote / state methods; hash = SHA-256 of the canonical dry-run JSON, stored on the
  draft, **recomputed immediately before execute** and compared (data changed → `DRY_RUN_CHANGED`, nothing done).
- Execute order (two pools, so two transactions — made safe like billing's claim-before-call):
  1. admin pool: `confirmed → executing` (guarded UPDATE, committed) — the one-executor guard;
  2. app_user: `runAs(tenant)` → the billing service method, one transaction, which writes a `billing_events` row with
     `details.admin_run_id` and refuses if a row with that run id already exists (idempotent on re-run);
  3. admin pool: `executing → done` + result (before/after), or `failed` + code.
  A crash between 2 and 3 leaves `executing`; a sweep settles it by looking for the `billing_events` row with that
  run id (found → done, not found → failed "not applied"). Never re-executed automatically.
- Guards per run, same as A4a: passkey step-up < 5 min (+ the credential stored on the run), typed merchant name for
  cancel / exempt / complimentary, confirmation executed within 10 min, one live run per tenant (the existing unique
  index — a billing action and a purge can't overlap), audit rows `action_draft / confirm / done / failed`.
- Founder email: `ActionNotices` unchanged in shape — ids, codes, counts **plus** plan codes, dates and amounts (no
  merchant name, contact or card data; `ActionNoticesPiiTest` extended). Before/after in the run's `result` and in the
  audit row: state, plan, interval, period end, trial end, cancel/scheduled flags — never a card, token, reference or
  Kashier body.

**Actor in billing.** Billing writes the actor as `actor_type IN ('user','system','ops')` and puts a user id in
`scheduled_by`, `cancel_requested_by`, `charge_attempts.created_by` (plain uuids, no FK). A founder is not a tenant user.
Proposal: billing ledger rows written by A5b use `actor_type = 'ops'`, `actor_id` NULL, `details.via = 'admin'`,
`details.admin_run_id`, `details.admin_user_id`; the user-id columns stay NULL. (Alternative: add `'admin'` to the
`actor_type` CHECK — a billing-table migration that the other billing session would also touch; I'd avoid it.)

**Small billing methods needed** (in `billing/`, tested there): the service methods below all take a `userId` and write
`userLedger(...)`; each needs an actor-aware overload (an `Actor` record: user | admin(runId, adminUserId)). No logic is
copied into admin code. Listed per action.

**Switches respected, as A5a reads them:** running `KASHIER_MODE` (a subscription of the other mode is refused, never
touched); `BillingRenewalSettings` (enabled / dry run); `PlanChangeSettings` (enabled / dry run);
`BillingRecoverySettings` (pay now, notices); `BillingTrialSettings` (trial on, notices); `KashierConfig.saveCardEnabled`.
A switch that makes the action a no-op is a **refusal at the dry run with the reason**, never a silent "done".

**Merchant emails:** every merchant email below goes through `BillingNotices` (the ONE inserter), so it is sent only
while `TRACED_BILLING_NOTICES_ENABLED` (trial ones: `TRACED_BILLING_TRIAL_NOTICES_ENABLED`) is on. New notice kinds need
the `billing_notices.kind` CHECK widened (V294) and EN + AR copy in `BillingNoticeEmail`.

---

## 2. Per action

States used below: **T** trialing · **AM** active monthly · **AY** active yearly · **PD** past_due · **F** free (incl.
no row) · **H** plan-held pieces · **SC** scheduled change pending · **CP** cancel pending · **X** exempt.

### Action 1 — Extend trial by N days (1–30)

- **Existing:** nothing for production. `BillingSubscriptionWriter.testSetTrialEnd` (test tools only — refuses unless
  the tenant is trialing, guarded on the end it read) is exactly the write shape.
- **Changes:** `billing_subscriptions.trial_ends_at` += N **Cairo calendar days** (stays 00:00 Cairo — Egypt has DST,
  so not N × 24 h). Everything that matters follows that column: Entitlements (Max while `now() < trial_ends_at`), the
  hourly trial-end job, the bar / `paidStartDate` / `daysLeft` in `/me` and GET /billing (`BillingTrials.running` derives
  the date from `trial_ends_at`), and the reminders — their key is `T<n>:<date>`, so a new date re-arms the 7 / 3 / 1-day
  reminders. Keep runs: none exist yet for a running trial. Ledger `trial_extended` {from, to, days, admin_run_id}.
- **Merchant email:** none exists. Propose new notice `trial_extended` ("Your trial now ends on …", EN + AR).
- **Edge cases:** T → OK. T but the end already passed and the hourly job hasn't run → refuse (`TRIAL_ENDED`) — it is a
  restart, not an extension. AM / AY / PD / F / X → refuse. H → impossible while trialing. Trial switch off → refuse
  (no trial bar would show; the end job wouldn't run either).
- **Rule conflict (decision A):** CLAUDE.md says "the trial's end has ONE function, `BillingLaunch.trialEndsAt` —
  never compute it another way". Extending breaks that literally. Proposed rule: *`trial_ends_at` starts at
  `BillingLaunch.trialEndsAt` and moves only by an admin extension (or its undo); every reader keeps reading the
  column.* Also cap: total extension ≤ 30 days per trial? (propose: ≤ 30 days in total, not per action).
- **Undo (decision B):** you mentioned "extend trial + undo" for the rehearsal. Propose action 1b *Undo last trial
  extension*: back to the end before the latest extension, only while still trialing and that earlier end is still
  ahead (else refuse — it would end the trial at once).
- **Billing method needed:** `BillingTrials.extend(tenantId, days, Actor)` + writer `extendTrial(tenant, sub,
  expectedEnd, newEnd)` (and `revertTrialExtension`).

### Action 2 — Complimentary period

- **Existing:** nothing. No billing concept of a free paid-plan period.
- **What can safely move:** the calendar is anchored (`BillingPeriods.nextBoundary(anchor_at, …)`); renewals, the
  10:00 due query, the scheduled-change job (:20) and the cancel end all key on `current_period_end`. So the clean
  monthly version is: `current_period_start = old end`, `current_period_end = nextBoundary(anchor, interval, old end)`
  — **anchor unchanged**, the renewal day of the month stays the same, the next charge is simply one month later.
- **Proposed rule (decision C):**
  - A `billing_periods` row for the comped period, `amount_minor = 0`, status **`complimentary`** (V251 allows only
    open / paid / unpaid / void → CHECK widened in V294). It occupies `(tenant, period_start)`, so the renewal can never
    claim that period — the record that proves "no charge" and blocks a charge at the same time.
  - Writer `grantComplimentaryPeriod(tenant, sub, expectedEnd, newEnd)` guarded like `advanceRenewal` (active, same
    period end), under the tenant `:billing-checkout` lock, refused while any attempt for the tenant is pending /
    failed_ambiguous / needs_review (renewal, proration, card check).
  - **No receipt** — receipts are gap-free payment records (`TRC-2026-…`) for a succeeded charge; a comp has no charge.
    Proof = the `complimentary` period row + ledger `complimentary_period_granted` {period, plan, admin_run_id} + the
    admin run + audit. Payment history (`GET /billing/payments`) lists attempts only → propose adding a
    "Complimentary · <period>" line read from the period row (small change in `BillingPaymentHistory`).
  - Merchant email: new notice `complimentary_period` ("Your next month is on us — next renewal on …").
  - **Yearly (decision C2):** one extra month on a yearly plan doesn't fit the anchor (a yearly boundary is a year
    apart). Options: (a) yearly → refuse in v1; (b) give one whole **period** (= a free year) — anchor unchanged;
    (c) one month by moving the anchor +1 month (the renewal day moves for good — the `testReanchor` shape). I'd pick
    (a), with (c) later if you need it.
- **Edge cases:** AM → OK (comp the next period). AY → per C2. T → refuse (use action 1). PD → refuse: comping the
  declined period would be a recovery without payment (if you want "waive the declined period" it's a separate rule).
  F → refuse. SC → allowed; the change still happens at the (new) period end — the dry run shows the new date. CP →
  allowed; Free moves one month later (dry run says so) — or refuse? (propose allow). H (paid gate held pieces) →
  unaffected. X → refuse (nothing to comp). Keep-required mark → unaffected. Max once per period? (propose: one comp
  at a time — refused while the current period is itself complimentary).
- **Billing method needed:** `BillingComplimentary.grant(tenantId, Actor)` + the writer method + period status.

### Action 3 — Exempt / undo exempt

- **Existing:** `TRACED_BILLING_EXEMPT_TENANTS` (env, read once at startup, `BillingRollout.exempt(id)` — a static
  in-memory set). moshpits is on it. Changing it = edit `.env` + restart. Admin can't do that.
- **To make it an action (decision D):** a DB source next to the env list, e.g. `tenants.billing_exempt_at` +
  `billing_exempt_by_admin` (V294). `BillingRollout.includedTenant` / `realMerchant` already read the tenant row
  (`SELECT is_demo FROM tenants`) → the column joins that read; `BillingRollout.on` goes through the same check. The 8
  callers of the static `exempt(id)` (UserService, PaidPlanFit, PlanKeep, BillingScheduledChangeJob,
  BillingEndpointsOffFilter, …) must switch to the jdbc-aware check — a billing-side change across files the other
  billing session also edits (conflict risk; I'd want that session to know). Env list stays (moshpits untouched).
- **Edge cases — the hard part:** today an exempt tenant's subscription row is "never written". If an **active paid**
  store (AM / AY / SC / CP) is exempted, renewals skip it (`billing_off`), its `current_period_end` passes, and on
  **undo** the next 10:00 run charges at once for a period that started weeks ago (backdated). Same for PD (downgrade
  held while exempt → on undo it drops to Free at the next 03:00). Proposed rule: exempt only for T / F / no row;
  for AM / AY / PD → refuse ("cancel at period end first"). Undo: back to normal at once (no restart) — a row-less store
  past its paid start gets its Free row from the next trial-end run and the Free gate may open (dry run says so); a
  trialing store whose end passed moves to Free within the hour.
- **Merchant email:** none (the owner sees the "Complimentary" card in Settings › Billing on their next load;
  propose no email — it's a private arrangement). Undo: propose none either, or a short notice — your call.

### Action 4 — Change plan on the merchant's behalf

- **Existing:** `BillingPlanChangeService.schedule(tenant, userId, plan, interval)` — downgrade / year→month at the
  period end, version frozen now (`scheduleChange`), ledger `plan_change_scheduled`, notice `downgrade_scheduled`. Also
  `quote(...)` for the dry run (kind, from, to, new price, effective date).
- **Changes:** `scheduled_plan_*` + `scheduled_at`; clears a pending cancel (that's the existing writer — the dry run
  must show "this replaces the cancel"). At the period end the renewal charges the FROZEN version (the store's saved
  card or Phase B — with save card off in prod today, every store without a card skips `no_payment_method` and stays
  active, as for any renewal).
- **Merchant email:** `downgrade_scheduled`, copy "Your plan change is scheduled … You can undo this before then" —
  reads as if the owner did it; propose a `source: admin` variant ("Traced scheduled this change for you").
- **Edge cases:** AM / AY → OK when `quote` says SCHEDULED. T / F / PD → refuse (`quote` already refuses PD). CP →
  allowed, replaces the cancel (shown). SC → replaces it (shown). X → refuse. Plan changes off or in dry run → refuse
  with that reason. Free as a target = cancel → use action 5. If the target doesn't fit the store, the S7b keep step /
  paid gate apply at the boundary exactly as for an owner (dry run shows "Doesn't fit: users 3 / 1").
- **Upgrades (decision E):** recommend **none** in A5b. A complimentary upgrade (switch now, no charge) is new money
  semantics: who pays at the next renewal — the higher price, which the owner never agreed to? An upgrade with a charge
  must be the owner's (hosted page). If you want "give Pro for a month", it is action 2 on a higher plan — a separate rule.
- **Billing method needed:** actor overload of `schedule` (+ notice `source`).

### Action 5 — Cancel at period end / undo cancel

- **Existing:** `BillingPlanChangeService.cancel(tenant, userId)` → `scheduleCancel(…, source 'owner', …)`, ledger
  `cancel_scheduled`, notice `cancel_scheduled`; `undo(tenant, userId)` → `clearSchedule`, ledger
  `scheduled_change_undone` (no merchant email).
- **Changes:** `cancel_at_period_end = true`, `cancel_source`; at `current_period_end` the hourly job → Free
  (`endAtPeriodEnd`) and the keep step. No refund, no charge.
- **Missing:** `cancel_source` CHECK is `('owner','shopify_uninstall')` — an admin cancel would have to lie as 'owner'.
  Propose `'admin'` added (V294) + a third intro line in `cancelScheduled` ("Traced cancelled your subscription at
  your request" — wording yours). Undo: propose a short `cancel_undone` notice only when the cancel was admin's (today
  undo sends nothing).
- **Edge cases:** AM / AY → OK. CP → refuse cancel (`ALREADY_CANCELLED`); undo OK. SC → cancel replaces it (shown);
  undo clears the change too (it's one "undo" in billing — dry run must say which one it clears; I'd make undo refuse
  unless the thing scheduled is a cancel, so the action does exactly what its name says). T → refuse (a trial just ends
  — nothing to cancel). PD → refuse (billing refuses; the 03:00 downgrade handles it). F / X → refuse. Undo after the
  period end passed → refuse (already Free). Plan changes off / dry run → refuse.
- **Billing method needed:** actor overloads of `cancel` / `undo` (undo restricted to the cancel kind via a flag).

### Action 6 — Resend a receipt email

- **Existing:** `BillingReceiptSender.send` — **at most once by design**: claims only `queued|failed` with attempts
  left; `sent` and `unknown` are never re-sent (`unknown` = maybe sent). Receipt rows are immutable except the send
  columns.
- **Proposed rule (decision F):** a resend is a **copy**, not a re-run of the state machine: new
  `BillingReceiptSender.sendCopy(tenant, receiptId, Actor)` renders the same immutable snapshot with "Copy" in the
  subject (EN + AR), to the oldest active owner (same recipient rule), through `MailSendLimiter`, one try; the receipt's
  send columns are not touched; ledger `receipt_copy_sent` {receipt_id, admin_run_id}. Allowed for any status
  (sent / unknown / failed-exhausted). Refused for another mode's receipt? (propose: allowed, test receipts carry
  "[TEST]" already).
- **Edge cases:** any state of the subscription (a receipt is history). Tenant with no active owner → refuse.
  Typed name not needed (passkey only).

### Action 7 — Retry a failed charge now

- **Existing:** `BillingRenewalService.payNow(tenant, userId)` — the owner's "Pay now": a past_due store, the declined
  period, saved card, claim-before-call, ONE `payWithToken`, settled by the S5 table; ≤ 3 owner tries per period per
  Cairo day (counted by `created_by IS NOT NULL`).
- **Refused (with the reason, at the dry run) when:** Kashier not available; `KASHIER_SAVE_CARD_ENABLED=false`
  (**prod today — so this action is refused everywhere in prod until Kashier enables save card**); renewals off or in
  dry run; pay-now switch off; not PD; subscription of the other mode; no declined period (e.g. a chargeback — Pay now
  doesn't apply); no active card; an attempt in flight / already paid; daily cap reached.
- **A "failed" (not_sent / rejected) renewal of an ACTIVE store** is retried by the next 10:00 run anyway; propose not
  offering a manual retry for it in v1 (it would bypass the 3-strikes `failed-cap`).
- **Decision G:** does an admin retry count toward the owner's 3/day cap? Propose yes (`created_by` stays NULL, the
  count adds attempts carrying `admin_run_id` in the ledger) — so the owner + founder together can't hammer a card.
  Ambiguous result → never re-sent (billing's rule), the run ends `done` with result "processing — Kashier didn't
  confirm yet".
- **Merchant email:** none at claim; on success the normal receipt; on decline nothing new (they already have
  `payment_failed`).
- **Billing method needed:** actor overload of `payNow` (+ the cap count).

### Not built (by your rule): refunds — no action, no button, `PlanChangeGuardTest.g1` stays.

---

## 3. What the Subscriptions page and merchant Billing section show after each action

Both read the A3p snapshot (`metrics.billing`, refreshed every run ≤ 5 min) — so a change shows within ~5 min on the
Subscriptions list; the merchant Billing section reads live when opened. Additions needed in `BillingFacts` (read-only)
are marked +.

| Action | Subscriptions row | Merchant › Billing |
|---|---|---|
| 1 Extend trial | "Trial · ends <new date>" (+ "extended +N d") | trial end, + extensions list (from ledger), timeline row `trial_extended` |
| 2 Complimentary | period end moves; + "Comp" chip while the current period is complimentary | periods table shows the `complimentary` row (EGP 0); timeline `complimentary_period_granted` |
| 3 Exempt | + "Exempt" chip (env or admin — source shown); MRR / plan counts leave it out (as moshpits today — check) | + exempt since / by (admin or env); billing actions disabled except undo |
| 4 Change plan | "→ <plan> on <date>" (+ scheduled change) | scheduled change, who (owner / admin), notice row |
| 5 Cancel / undo | "Cancels <date>" / cleared | cancel pending + source admin; notice row |
| 6 Resend receipt | — | receipt row: "copy sent <time>" (from ledger) |
| 7 Retry | state past_due → active on success (or still past_due + new declined attempt) | attempts table new row; receipt on success |

Every action also appears in **Actions** (history: kind, merchant, who, when, status, before → after) and on the
merchant page's actions list (A4a already lists runs by tenant).

---

## 4. Decisions I need before any code

| # | Question | My proposal |
|---|---|---|
| 0 | Relax `admin_action_runs_guard` so traced_admin executes billing kinds in Java (no hatch), two-pool claim / settle as in §1 | yes |
| 0b | Ledger actor for admin actions | `actor_type 'ops'` + `details.via='admin'`, run id, admin id; no billing CHECK change |
| A | Trial end rule: `trialEndsAt` + admin extensions; total cap | yes; ≤ 30 days total per trial |
| B | Undo trial extension as its own action | yes (only while trialing and the earlier end is ahead) |
| C | Complimentary = next period free, `complimentary` period row (EGP 0), no receipt, payment-history line, notice | yes |
| C2 | Comp on yearly | refuse in v1 |
| D | Exemption from the admin: `tenants.billing_exempt_at` beside the env list; only T / F / no row; undo immediate | yes — but it touches 8 billing callers; OK to coordinate with the billing session? |
| E | Upgrades on the merchant's behalf | none in A5b |
| F | Receipt resend = a "Copy" email, state untouched | yes |
| G | Admin retry counts toward the owner's 3/day cap; only for past_due declined periods | yes |
| H | Merchant emails: new notices `trial_extended`, `complimentary_period`, admin wording for `downgrade_scheduled` / `cancel_scheduled`, `cancel_undone` (admin only); none for exempt | your wording / yes-no per item |
| I | Typed name: cancel, exempt (+ undo), complimentary. Passkey only: extend / undo trial, change plan, undo cancel, resend, retry | confirm |

V294 (if all approved): kind CHECK + guard change; `billing_periods.status` + `'complimentary'`;
`billing_subscriptions.cancel_source` + `'admin'`; `billing_notices.kind` + new kinds; `tenants.billing_exempt_at /
billing_exempt_by_admin` (only with D). No new hatch, no new grant (app_user already writes these billing tables under
RLS; a new tenants column inherits the table's grants — I'll confirm app_user's column grants on `tenants` before
writing it), no new dependency.
