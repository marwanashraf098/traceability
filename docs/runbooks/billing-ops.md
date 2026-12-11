# Billing ops — live (Kashier live mode, prod)

Read first: CLAUDE.md "Billing (Kashier)", docs/PROGRESS.md "Billing go-live 10–11 Dec" (current prod switches).
Test-mode procedures stay in `billing-test-mode-e2e.md`.

## 0. Ground rules

- **Env changes:** edit `~/traceability/.env`, then
  `docker compose -f deploy/docker-compose.yml up -d --force-recreate app`. A plain `restart` does NOT re-read the
  env file. Check the startup log for the switch afterwards.
- **Ops calls** (no JWT; `X-Ops-Secret` = `TRACED_OPS_SECRET`; unset → 404, wrong → 403):
  `curl -sS -X POST https://app.tracedtech.com/api/v1/ops/billing/<path> -H "X-Ops-Secret: $OPS" -H 'Content-Type: application/json' -d '<body>'`
- **Dry run first, always.** Every call below is a dry run unless the body has `"apply": true`. Send it without
  `apply`, read the answer, then send the same call with `"apply": true`.
- Never print key material, card tokens, agreement ids or Kashier bodies in chat, tickets or logs. Tenant ids stay out
  of this file.
- Never act as a merchant user in the app (no rows with a merchant's user as actor) — the owner or Marawan does it.

## 1. Ops endpoints

### Close billing for a tenant
`POST /api/v1/ops/billing/tenants/{tenantId}/close` body `{"apply":true}`
Free now, open periods void, cards marked deleted + token delete job. 409 while any payment attempt is in flight —
settle that first (§1.4). Does not run the keep step.

### Keep-required (paid plan gate)
`POST /api/v1/ops/billing/tenants/{tenantId}/keep-required` body `{"keepRequired": true|false, "apply": true|false}`
`true` marks an active Plus / Pro subscription keep-required → the plan gate opens (only while the store is over that
plan's limits; the gate only works while `TRACED_BILLING_FREE_GATE_ENABLED=true`). `false` unmarks → the gate is
cleared 'unmarked'. Ledger `keep_required` / `keep_required_cleared`, actor ops. 409 `NOT_ON_A_GATED_PAID_PLAN` for
Max or a store with no paid plan.

### Renew now — TEST MODE ONLY
`POST /api/v1/ops/billing/renew-now` body `{"tenantId":"<id>"}`
Permanently refused in live: 409 `LIVE_MODE_REFUSED` (running mode live) / `LIVE_SUBSCRIPTION_REFUSED`. Prod runs
live, so this answers 409 there. Live renewals come only from the daily 10:00 Cairo job.

### Stuck renewal attempt
`POST /api/v1/ops/billing/attempts/{attemptId}/resolve` body `{"apply":true}`
Only a renewal attempt in failed_ambiguous / needs_review sent ≥ 30 min ago. Kashier decides (a fresh
exact-reference lookup every call): captured → settled; failed → declined / rejected; not found → `failed` +
`ops_resolved_not_charged` (the next run charges the period with a new reference). Ambiguous lookup → refused.

### Hosted upgrade (no saved card) — stuck or slow
An upgrade with no usable card (save card off in prod) is a 'proration' attempt with a hosted Kashier session. It is
settled ONLY by its session (webhook → `BillingProrationSettleJob`, or the reconcile job every 10 min UTC) — live
11 Dec Kashier sent no webhook and the reconcile settled it ~10 min after payment. No ops endpoint is needed:
- **Paid, still 'pending':** wait for the next reconcile run (≤ 10 min). Owner sees "Confirming…" on /billing/return.
- **needs_review** (paid but reference / amount differ, or captured while the session says unpaid): plan NOT switched;
  check the order in Kashier's dashboard, then decide by hand (operator email went out).
- **Unpaid:** the attempt becomes 'expired' after the session ends (30 min + 2 min); nothing changes. The owner's next
  Upgrade click settles a past-expiry page itself and opens a new one.
- A store that upgraded this way still has NO card — its renewal needs save card on or Phase B.
`/api/v1/ops/billing/attempts/{id}/resolve` is for renewal attempts only — it does not apply to upgrades.

### Chargeback
`POST /api/v1/ops/billing/attempts/{attemptId}/chargeback` body `{"apply":true}`
A succeeded charge the bank reversed (confirm in Kashier's dashboard first): the attempt stays 'succeeded' +
`charged_back_at`; an active subscription → past_due (no Pay now).
`POST /api/v1/ops/billing/attempts/{attemptId}/chargeback/resolve` body `{"apply":true}` — ops is done with it.

## 2. Exempt a tenant (no billing at all)

`.env`: `TRACED_BILLING_EXEMPT_TENANTS=<id1>,<id2>` (comma-separated tenant ids; a bad entry stops startup), then
force-recreate. Startup logs the COUNT only. Effect: unlimited, no bars / gate / trial / renewals / downgrade; every
`/api/v1/billing/**` answers 409 `BILLING_EXEMPT`; its subscription row (if any) is never written. Removing an id
returns the tenant to normal billing at the next recreate (a row-less tenant then gets its paid-start rule at once).

## 3. Move the paid start date

`.env`: `TRACED_BILLING_PAID_START_DATE=YYYY-MM-DD` (ISO date; default 2026-12-10), then force-recreate. A tenant's
paid start = max(this date, its signup date in Cairo + 14). It drives the announcement, the trial end (that date at
00:00 Cairo) and the row-less 03:00 move (03:00 Cairo the day after). Moving it LATER after the 03:00 move has run does
not undo Free rows already written; moving it earlier makes the move run at the next hourly job.

## 4. Emergency switches (each needs a force-recreate)

| To stop | `.env` line | What happens |
|---|---|---|
| The Free / paid plan gate (423s) | `TRACED_BILLING_FREE_GATE_ENABLED=false` | No 423, no /me gate key, the hide-time Shopify job stops. Pieces already held stay held; nothing is released. |
| Plan limit refusals (409 `*_LIMIT_REACHED`) | `TRACED_ENTITLEMENTS_ENFORCED=false` (or `TRACED_ENTITLEMENTS_DRY_RUN=true`) | Receiving, new users and new locations are never refused — a WOULD BLOCK log line only; the Free "restricted" bar goes. |
| Finances / Bazar POS lock (403 `PLAN_FEATURE_LOCKED`) | `TRACED_PLAN_FEATURES_ENFORCED=false` | Analytics and bazar create / start open on every plan; a WOULD BLOCK log line only. |
| Billing for everyone | `TRACED_BILLING_ENABLED=false` | Billing off for every tenant not in `TRACED_BILLING_TENANTS`: unlimited entitlements, no bars, billing endpoints 404. Live subscriptions are not charged or moved while off. |

After a recreate, confirm in the startup log, then spot-check one affected store's `/me` in the app.
