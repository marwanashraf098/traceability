# REPORT — Super admin A5a: Subscriptions (read-only) + billing health alerts

Branch `admin-a5a` (worktree `~/Documents/traceability-a5a`), rebased 2026-12-07 onto origin/main fea301a2 (Change
card V285 + Returns → Shopify R2). Runbook: `docs/runbooks/admin-a5a-rollout.md`.

## Decisions (approved by Marawan 2026-12-07)

1. **`frontend/src/test/admin/adminApp.test.tsx:79`** — `getAllByText('Soon')` 4 → 3 (Subscriptions is built), plus a
   new assertion that the Subscriptions link has no Soon badge. Approved.
2. **`frontend/src/test/printJobs.test.tsx`** ("progress 'Preparing waybills… 98 of 245'") — failed once in the full
   frontend run, green 3 of 3 alone. Second sighting; accepted as a flake (Marawan is logging it). Nothing in A5a
   touches it.
3. **Renewals in dry run → the renewal rule is not checked (change requested at review).** While billing's renewal job
   is in dry run (`BillingRenewalSettings.dryRun()` — the bean the job itself reads; the panel no longer reads the
   property on its own), `billing_renewal_not_attempted` never fires (no row, no e-mail; not "unknown" either, so an
   alert left from before clears), the Subscriptions row has no "renewal overdue" flag, and Health › Billing shows one
   info line "Renewals in dry run — not charging". Dry run off → the rule works as built. Tests:
   `BillingHealthRulesTest.r3` (both ways), `AdminBillingDryRunHttpAppUserTest.d1` (billing's defaults, end to end),
   `AdminSubscriptionsHttpAppUserTest` now runs with dry-run=false (z1 fires), frontend info-line test. Note: the gate
   is the dry-run flag alone, exactly as billing reads it — with `KASHIER_RENEWALS_ENABLED=false` AND dry run off the
   rule still fires (nothing charges then either).
4. **Stuck card checks alert (after the rebase onto Change card).** Change card's 1 EGP card checks (kind
   `card_verify`, V285) with no outcome — queued / pending / failed_ambiguous 30 min after they were opened / sent, or
   needs_review — raise **`billing_card_check_stuck`, titled "Card check stuck"** in the alert row, the founder e-mail
   and Health › Billing. Same logic as "charge stuck", but its own rule key: the e-mail subject and the Health label
   come from the rule key's title, so sharing `billing_charge_stuck` would have read "Billing charge stuck". A card
   check is still never a charge: not in tiles, MRR, paid this month, failed counts, the spike, the last charge or
   "charge stuck" (those read `CHARGE_KINDS` = first / renewal / recovery / proration). Snapshot keys
   `billing.cardChecksStuck`, `billing.oldestCardCheckAt` (allowlisted).
5. **Renewals off is treated like dry run.** The renewal rule is checked only while `BillingRenewalSettings` says the
   job charges (`enabled()` AND NOT `dryRun()` — the bean the job reads, never the raw property). Off → "Renewals off —
   not charging" (off wins when both); on + dry run → "Renewals in dry run — not charging"; neither → the rule as built.
   No alert, no e-mail, no "renewal overdue" flag while not charging; an alert left from before clears (never unknown).
6. **Migration:** none. Prod is at V285 (Change card, deployed 2026-12-07); V285 was already on main when A5a was
   rebased, so A5a's tests ran on it.

## What was built

- **Snapshot** (A3p job, no new loop on page load): two new sections in `admin_tenant_snapshot.metrics`.
  - `billing` (`BillingFacts.readCore`, one SQL per tenant, runAs + RLS on app_user, read-only, 5 s timeout) —
    subscription (+ its own plan version's price), active card brand / last 4 / mode, last charge (kind, status,
    amount, date, Kashier code), paid this month (live / test, Cairo month key), failed 7 d / 1 h, charges that
    reached Kashier in 24 h, stuck counters, webhook read-back counters, renewal attempt / skip reason for the next
    period, downgrade hold reason, plan-hold sync problems, failed notices (+ kinds) / receipts. Read for EVERY tenant
    on EVERY run: due tenants in `compute`, others via `refreshBilling` (`jsonb_set` of that section only), so the
    alerts always have ≤ 10-min-old facts whatever the tier. Its own `at` decides alert freshness.
  - `billingUsage` (`BillingFacts.readUsage`, tier cadence) — effective plan through `Entitlements.effective` (the
    one reader of plan limits), counts through `PlanUsage` (the one count), plan-held pieces, enforcement on/off.
- **Subscriptions page** — `GET /admin-api/subscriptions` (`SubscriptionsService`): tiles (merchants per plan
  Free / Plus / Pro / Max / none; per status trialing / active / payment failed / failed → Free / cancelled / free /
  none + cancelling + plan-held; MRR = monthly + yearly ÷ 12 of active LIVE subscriptions, VAT-inclusive as stored,
  test mode apart; paid this month; failed charges 7 d; trials ending 7 d; paid start in the next 7 d + billing-day
  count) and one row per merchant (plan, interval, status, renewal / period end, trial end, paid start date,
  pieces / users / locations used vs limit, last charge outcome + code + date, card yes/no + brand + last 4,
  plan-held, over limit / receiving stopped, renewal overdue, charge stuck, scheduled change). Filters: plan, status
  (+ cancelling, plan-held), "billing day only". Audited `subscriptions_view` {view, merchants}.
- **Merchant record → Billing** — `GET /admin-api/merchants/{tenantId}/billing` (live, one tenant, runAs + RLS,
  read-only): subscription, usage, charge attempts (date, kind, status, amount, mode, Kashier codes scrubbed + cut),
  billing periods, receipts (number, amount, date, e-mail status), notices sent (kind, key e.g. `T7:2026-12-10`,
  status, tries, scrubbed error), cards (brand, last 4, mode, status), keep runs, plan-hold Shopify syncs, Kashier
  webhooks (status, read-back result, code), timeline (`billing_events`: type, actor, reason, details reduced to an
  allowlist of plain keys). It is a collapsible section loaded only when opened — each open = one audited
  `merchant_billing_view` {view, tenant_id, found}; unknown tenant → 404 (audited found=false).
- **Health** — a "Billing (Kashier <mode>)" tile and a Billing section (switches, merchants checked, every billing
  rule with what fires now). Founder alerts carry the seven billing rules (titles in e-mails and on the page).
- **Seven alert rules** (`BillingHealthRules`, pure, constants): `billing_webhook_problem`, `billing_charge_stuck`,
  `billing_renewal_not_attempted`, `billing_downgrade_overdue`, `billing_plan_hold_sync`, `billing_notice_failed`,
  `billing_failed_charges_spike` — definitions in the runbook. Respect ignore_in_health (never checked) and is_test
  (never checked; open billing alerts close quietly). Counters are for the running Kashier mode only.
  `HealthRules.Evaluation` gained rule-scoped unknowns (`unknownKeys`, 3-arg constructor kept) so a stale billing
  core keeps only that merchant's billing alerts unresolved, never its A3 alerts.

No writes anywhere (no POST/PUT/DELETE added — CSRF has nothing to guard), no Kashier call, no hatch, no grant, no
dependency, no billing/ (merchant-side) code changed — billing classes are only CALLED (`BillingLaunch`,
`BillingDowngrade.downgradeAt`, `Entitlements.effective`, `PlanUsage.count`, `BillingRollout.on`,
`EntitlementSettings.refusing`).

## Migration

**None.** New data lives in the existing `admin_tenant_snapshot.metrics` jsonb; the new alert rule keys fit the
existing `admin_alert_state.rule_key` CHECK. Prod stays at V284.

## Files

New (main): `admin/billing/AdminBillingSettings.java`, `BillingFacts.java`, `BillingHealthRules.java`,
`SubscriptionsService.java`, `AdminSubscriptionsController.java`; `frontend/src/admin/subscriptions.tsx`;
`docs/runbooks/admin-a5a-rollout.md`.
Changed (main): `admin/snapshot/TenantSnapshots.java` (billing sections, `refreshBilling`, timing log fields),
`admin/platform/HealthRules.java` (`Evaluation.unknownKeys` + `plus`), `FounderAlerts.java` (billing rules + titles,
rule-scoped unknowns, quiet close for test accounts), `PlatformHealthService.java` (billing inputs, tile, section);
`frontend/src/admin/api.ts`, `shell.tsx` (nav ready, route, audit labels), `records.tsx` (Billing section),
`health.tsx` (Billing section, rule titles).
New tests: `admin/billing/BillingHealthRulesTest`, `SubscriptionsSummaryTest`, `BillingFixtures`;
`admin/AdminSubscriptionsHttpAppUserTest`, `BillingSnapshotPaths`; `frontend/src/test/admin/subscriptions.test.tsx`.
Changed test (spec-authorized, entries ADDED only): `AdminSnapshotHttpAppUserTest.ALLOWED` = A3p's keys ∪
`BillingSnapshotPaths.ALLOWED` — "Snapshot PII/secret allowlist test must cover the new keys".

## Tests

Targeted (all green, rebased code): `BillingHealthRulesTest` 13/13 (r3 dry run, r4 renewals off, c2 card check),
`SubscriptionsSummaryTest` 3/3, `HealthRulesTest` 12/12, `AdminSubscriptionsHttpAppUserTest` 7/7 (e1 equivalence on
the 6 seeded merchants — trial, active monthly, active yearly, failed → Free, plan-held, none; k1 refresh for tenants
not due; s1 tiles; b1 merchant billing; p1 PII / secret guard; t1 timings; z1 alerts incl. the card check, renewals
charging), `AdminBillingRenewalsNotChargingHttpAppUserTest` 1/1 (off → dry run → charging → off, end to end on a spy of
billing's own settings bean), `AdminSnapshotHttpAppUserTest` 10/10 (allowlist ∪ billing paths). Frontend admin 44/44
(incl. `subscriptions.test.tsx` 5/5 and the approved `adminApp.test.tsx` change).

**Timings (warm snapshot, test container, median of 5):** `/subscriptions` 15 ms, `/merchants/{id}/billing` 30 ms
(limit 500 ms).

**Revert checks — each mutation applied, the named test run, the file restored (`touch`ed):** all RED.

| Mutation | Test that went red |
|---|---|
| renewal grace 2 h → 0 | BillingHealthRulesTest r2 |
| downgrade grace (75 min) removed | d1 |
| spike `> 3` → `>= 3` | s1 |
| "silent webhooks" clause off | w2 |
| a null core no longer marks its billing keys unknown | u1 |
| yearly MRR not ÷ 12 | SubscriptionsSummaryTest m1 |
| trialing counted in MRR | m1 |
| test-flagged merchants counted in tiles | t1 |
| "paid this month" ignores the month | t1 |
| `refreshBilling` skipped for tenants not due | AdminSubscriptionsHttpAppUserTest k1 |
| ledger-details allowlist removed | p1 (order reference / transaction id leak) |
| stale billing core used for alerts | z1 (the alert resolves on 11-min-old facts) |
| merchant Billing section loads before it is opened (frontend) | subscriptions.test.tsx |
| dry-run gate removed from the renewal rule | BillingHealthRulesTest r3 + AdminBillingDryRunHttpAppUserTest d1 |
| dry-run info line removed | r3 + d1 |
| renewal rule still "unknown" in dry run (old alert never clears) | r3 |
| admin settings ignore billing's dry-run flag | d1 |
| info line not rendered on Health (frontend) | subscriptions.test.tsx |
| card-check rule removed | BillingHealthRulesTest c2 + AdminSubscriptionsHttpAppUserTest z1 |
| card checks counted as charges (`card_verify` added to the charge kinds) | z1 (failed / stuck / last charge) |
| card check labelled "Billing charge stuck" | c2 + z1 (e-mail, Health title) |
| card-check SQL ignores a pending check's age | z1 |
| renewal gate = dry run only (renewals off ignored) | r4 + AdminBillingRenewalsNotChargingHttpAppUserTest d1 |
| renewal gate removed | r3 + r4 + d1 |
| "Renewals off" info line removed | r4 + d1 |
| admin settings ignore billing's `enabled()` | d1 |

The stale-core check first came back GREEN: the test wrote `billing.at` in Postgres's text format, which doesn't
parse as an instant, so the section read as missing (unknown) either way. Fixed the fixture to write ISO-8601 and
added assertions that the row parses and says "cancelling"; the check then went red as intended. (Side effect worth
knowing: an unparseable billing section counts as unknown, the safe side.)

**Full suites (rebased on fea301a2, with the card-check + renewals-off changes, 2026-12-07):**
- Backend (`mvn -o test`, forkCount 3): 6058 run, 2 failures, 5 skipped — ExchangeBackfillTest and
  ShopifyNativeReturnsMirrorTest.z1, both allowed. Nothing else red (no flake this run). Admin + billing guard tests
  inside it, all green: AdminEndpointCoverageTest 6, AdminHealthHttpAppUserTest 10, AdminSnapshotHttpAppUserTest 10,
  AdminSubscriptionsHttpAppUserTest 7, AdminBillingRenewalsNotChargingHttpAppUserTest 1, AdminRecordsReadOnlyHttpTest 3,
  EntitlementsGuardTest 3, PlanHoldGuardTest 4, BillingSchemaTest 19, BillingTestToolsGuardTest 3, PlanChangeGuardTest
  3, OrdersTableAccessGuardTest 3, BillingHealthRulesTest 13, SubscriptionsSummaryTest 3, HealthRulesTest 12.
- Frontend (`npx vitest run`): 2774 / 2774 green (printJobs and bazarC1 green this run).
- `npx tsc --noEmit` clean.
- Earlier run (before the rebase, recorded for the flake log): PortalOnDemandLookupTest.e1 red, green on rerun;
  frontend printJobs (2nd sighting, accepted) and bazarC1 red, green alone.

## Deviations / interpretations

- **"Billing day" view = merchants whose paid start date (max(10 Dec, signup + 14 d), `BillingLaunch.paidStartDate`)
  is 10 Dec.** There is no automatic "first charge" on 10 Dec: trials end → Free, and merchants pay by checking out
  themselves. The view lists who gets limits / must choose a plan that day.
- **Merchant 360 "Billing tab" is a collapsible section**: the merchant record has no tabs today (one scrolling
  record). It loads only when opened, to keep one audited live read per open.
- **Status buckets**: "failed → Free" = a Free row with `downgraded_at` and no cancel source; "cancelled" = a Free
  row with a cancel source; "cancelling" (cancel at period end) is a flag, not a bucket. "Plan-held" = merchants
  with pieces in `plan_held`.
- **MRR** counts `active` only (past_due = 0 until it pays again); yearly ÷ 12 floored per subscription.
- **Failed charges / alert counters are for the running Kashier mode** (unset = live); test-mode MRR / paid are shown
  apart on the tiles.
- **Plan-held sync "pending > 1 h"** covers queued / pending / failed; failed_ambiguous fires at once.
- **Notice failed** also covers receipts (also billing e-mails); window 3 days so a long-dead row stops paging.

## Unmappable billing schema items (listed, not guessed)

- **"Kashier webhook events failing signature"** — a webhook whose signature fails is never stored (S3: logged
  `kashier webhook rejected reason=…`, nothing in the DB). The rule covers read-back failures (mismatch /
  not_found / ambiguous / unverified > 30 min) and silence; signature failures are only in the app log (the Health
  section says so).
- **"Kashier error message"** — attempts store only codes (`response_code`, `last_failure_code`), no message text.
  The page shows the codes, scrubbed and cut to 40 chars.
- **"Trial-reminder / announcement notice failed to send"** — trial reminders are `billing_notices` (covered). The
  paid-plans *announcement* is a bar / popup from /me (`paid_plans_announcement_state`), never an e-mail — nothing to
  fail to send.
- **"Renewal scheduled time"** isn't stored; derived from the jobs' fixed times (10:00 Cairo daily; :20 UTC for a
  scheduled change) and `current_period_end`.
- **"Customer card names"** — not stored anywhere in billing (only brand + last 4), so nothing to hide.
