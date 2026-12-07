# Super admin A5a — Subscriptions (read-only) + billing health alerts

**Status: DEPLOYED 2026-12-07 ~22:22 Cairo (main 03b9a31e + docs 67a0d340).** Post-deploy checks: snapshot `billing`
for all 123 tenants, 0 errors; no open `billing_%` alert; secret scan clean (the old regex's 6 hits were all the `receiving_session` false positive fixed below); live pages
confirmed. Billing starts on **2026-12-10**. Details, test results and open items: `REPORT-A5A.md`.

A new **Subscriptions** page (replaces the "Soon" item), a **Billing** section on the merchant record, a **Billing**
tile + section on the Health page, and seven billing founder-alert rules. Everything is read-only: no write to any
tenant or billing table, no Kashier call, no new hatch, no new grant, no new dependency, **no migration**.

Per-tenant billing facts come from the A3p background snapshot (`admin-tenant-snapshot`, every 5 min): two new
sections in `admin_tenant_snapshot.metrics` — `billing` (read for EVERY tenant on EVERY run, so the alerts are never
more than ~5 min behind) and `billingUsage` (effective plan + counts, at the tenant's tier cadence). Pages read the
snapshot in one SELECT; only the merchant record's Billing section reads one tenant live (when opened).

## Before the deploy

Nothing to set. The alerts follow the existing `ADMIN_ALERTS_ENABLED`. The panel shows billing's own switches
(`KASHIER_MODE`, renewals, downgrade, notices, trial, keep, plan-hold Shopify) as they are — it reads the same
properties, it changes none.

**Running Kashier mode matters:** the alert counters (charges, webhooks, notices, receipts) are for the running mode
only (`KASHIER_MODE`, unset = live). Test-mode leftovers never page anyone after the switch to live.

## Deploy

App-only `--no-cache` rebuild + nginx restart (reference_prod_deploy). No Flyway change (prod stays at V285).

## Post-deploy checks

1. **The billing core is read every run.** Within ~5 min, in the app log:
   ```
   admin snapshot timing run force=… tenants=… computed=… skipped=… … billingRefreshed=<skipped> billingFailed=0
   ```
   `billingFailed` must be 0. Each `billing.core` read is listed in `groups=` (expect a few ms per tenant).
   A full run's time should grow by about tenants × (a few ms) — compare with the A3p first run (~2 min).

2. **No secrets stored** (as postgres, read-only):
   ```sql
   SELECT count(*) FROM admin_tenant_snapshot
    WHERE metrics::text ~  '"(v2:|trcc?-[a-z2-7]{26})'          -- a value that IS a ciphertext / Kashier reference
       OR metrics::text ~* '"[a-z_]*(token|agreement|merchant_?order_?id|transaction_?id|session_?(id|url)|billed_?to|payment_?reference)[a-z_]*": '
                                                                -- a KEY naming a secret
       OR metrics::text ~* 'kashier\.io';                       -- a Kashier session / payment URL
   -- 0
   ```
   Precise on purpose (fixed 2026-12-07): the first version matched the bare words `session` / `token` anywhere, so
   it hit stock-sync error values like `adjustment:receiving_session` (6 rows on prod, all that label) and receipt
   numbers `TRC-2026-…`, and would hit a count key like `openSessions`. Checked against Postgres 16: every secret
   shape the old pattern caught still matches (plus `trcc-` customer refs and Kashier URLs); those false positives
   don't. The tests don't use this regex — they
   plant marker values and assert they never appear (`AdminSubscriptionsHttpAppUserTest.p1`).
   ```sql
   SELECT count(*) FROM admin_tenant_snapshot WHERE metrics ? 'billing';   -- = number of tenants
   ```

3. **Billing day view lists the right merchants.** Subscriptions → tick "Billing day only (10/12/2026)". Cross-check
   (as postgres): real merchants whose paid start is 10 Dec — max(10 Dec, signup Cairo date + 14):
   ```sql
   SELECT t.id, t.name
     FROM tenants t
    WHERE NOT COALESCE(t.is_demo, false)
      AND NOT EXISTS (SELECT 1 FROM tenant_courier_simulation s WHERE s.tenant_id = t.id)
      AND GREATEST(date '2026-12-10', (t.created_at AT TIME ZONE 'Africa/Cairo')::date + 14) = date '2026-12-10'
    ORDER BY t.name;
   ```
   Same set as the page (test-flagged merchants are listed but marked "test account"; the tile count leaves them out).

4. **Tiles add up.**
   - "Per plan" sums to the merchant count minus test accounts minus "not computed yet".
   - MRR (piastres) — compare with:
     ```sql
     SELECT sum(CASE WHEN s.interval = 'year' THEN p.amount_minor / 12 ELSE p.amount_minor END) AS mrr_minor
       FROM billing_subscriptions s
       JOIN billing_plans p ON p.code = s.plan_code AND p.interval = s.interval AND p.version = s.plan_version
      WHERE s.state = 'active' AND s.mode = 'live'
        AND NOT EXISTS (SELECT 1 FROM admin_tenant_flags f WHERE f.tenant_id = s.tenant_id AND f.is_test);
     ```
     (Floor per subscription in both; the page divides per subscription too.)
   - "Paid this month": succeeded live charges (first / renewal / recovery / proration) settled since the 1st, Cairo.

5. **Health shows the Billing tile and section.** Health → a "Billing (Kashier live)" tile and a "Billing" section
   listing the switches and "N of N merchant(s) checked", and — while prod's renewals don't charge — the line
   "Renewals off — not charging" or "Renewals in dry run — not charging". Before 10 Dec with no charges: green (or amber if any charge
   failed in 7 days). No `billing_*` row in `admin_alert_state` unless something is really wrong:
   ```sql
   SELECT rule_key, tenant_id, first_fired_at, details FROM admin_alert_state
    WHERE rule_key LIKE 'billing_%' AND resolved_at IS NULL;
   ```

6. **Merchant record → Billing.** Open one merchant with a subscription → expand "Billing": attempts, periods,
   receipts, notices, cards (brand + last 4 only), keep runs, plan-hold syncs, Kashier webhooks, timeline. One
   `merchant_billing_view` audit row per open (tenant id only).

## Alert rules (founder e-mails, same engine as A3)

| rule_key | Scope | Fires when |
|---|---|---|
| `billing_webhook_problem` | platform | a Kashier webhook read-back mismatch / not_found / ambiguous in 24 h, or one unverified > 30 min; or no webhook in 24 h while charges reached Kashier |
| `billing_charge_stuck` | merchant | pending > 30 min after sending (renewal / proration) or > 60 min after opening (first / recovery hosted page); failed_ambiguous > 30 min; any needs_review |
| `billing_card_check_stuck` ("Card check stuck") | merchant | a Change-card 1 EGP check (`card_verify`) queued / pending / failed_ambiguous > 30 min after it was opened / sent, or needs_review. Never counted as a charge |
| `billing_renewal_not_attempted` | merchant | only while renewals CHARGE (on + dry run off); active, running mode, not cancelling, no renewal attempt for the next period 2 h after it was due (10:00 Cairo on the period-end date; :20 UTC after the end for a scheduled change) |
| `billing_downgrade_overdue` | merchant | past_due 75 min after `BillingDowngrade.downgradeAt` (the 03:00 run + the :15 catch-up); numbers carry the job's hold reason |
| `billing_plan_hold_sync` | merchant | a plan-hold Shopify claim failed_ambiguous, or queued / pending / failed > 1 h (last 7 days) |
| `billing_notice_failed` | merchant | a billing e-mail (trial reminder 7/3/1, trial ended, payment failed, …) or receipt failed / unknown, or unsent > 30 min (last 3 days) |
| `billing_failed_charges_spike` | platform | > 3 charges declined / failed in the last hour, all merchants |

Merchants flagged **Test account** or **Ignore in health checks** are never checked; their open billing alerts close
without an e-mail. A merchant whose billing facts are older than 10 min is *unknown* for the billing rules only (its
other alerts are unaffected); a platform billing rule is unknown while any merchant is unknown and it isn't firing.

**Renewals not charging:** the panel reads billing's own `BillingRenewalSettings` (never the raw properties). While
`KASHIER_RENEWALS_ENABLED=false` or `TRACED_BILLING_RENEWALS_DRY_RUN=true`, `billing_renewal_not_attempted` is NOT
checked: no alert, no e-mail, no "renewal overdue" flag on Subscriptions. Health › Billing shows **"Renewals off — not
charging"** (off wins) or **"Renewals in dry run — not charging"**. Once renewals are on and dry run off, the rule is
checked as in the table. Paid plans start with checkouts on 10 Dec; the first renewals are a month later.

## Rollback

Revert the app image. No schema to undo. The `billing` / `billingUsage` sections stay in `metrics` and are ignored by
the A3p code. Open `billing_*` alert rows: the A3p `FounderAlerts` doesn't know these rules and resolves them on its
next run (one "RESOLVED" e-mail each, if any founder had been told). To avoid those e-mails, before rolling back:
```sql
UPDATE admin_alert_state SET resolved_at = now(), pending_notice = NULL, pending_since = NULL, notice_sent_to = '{}'
 WHERE rule_key LIKE 'billing_%' AND resolved_at IS NULL;   -- run as traced_admin (its own table)
```
