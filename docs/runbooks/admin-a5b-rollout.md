# Super admin A5b — subscription actions: rollout

ClickUp 123ru7v4r08 (epic 123ru7v3bxy). Migration V294. No new hatch, no new grant, no new dependency.

**Status: DEPLOYED 2026-12-12 ~20:40 Cairo (main b5754bd4, prod V294). §2 checks and the §3 rehearsal PASSED the
same night** (results at the end of §3). Nothing runs until a founder confirms an action with a passkey.

## 0. Before the deploy

- Fetch first: V294 must still be free on main AND prod (2026-12-12: prod V292, V293 = feat/deleted-variants-part-b).
  List the last 3 migrations before merging; renumber + rerun the migration count tests if taken.
- What prod will refuse today (read the switches — these are billing's own, unchanged by A5b):
  - `KASHIER_SAVE_CARD_ENABLED=false` → **Retry the failed charge is refused** (SAVE_CARD_OFF).
  - `KASHIER_RENEWALS_ENABLED` unset (off) → Retry refused (RENEWALS_OFF); a **Next month free is recorded but only
    applied when renewals run** (the dry run says so).
  - Plan changes on, not dry run → cancel / undo cancel / downgrade work.
  - `TRACED_BILLING_TRIAL_ENABLED` / notices switches decide whether an extension is allowed / e-mailed (the dry run
    lists every e-mail and whether it will go).

## 1. Deploy

Normal app deploy (`reference_prod_deploy`). Flyway applies V294 (constraint widenings, two columns, the A4a guard
function re-created with the billing allow-list).

## 2. Checks (psql as postgres, read-only)

```sql
-- 1. The guard: traced_admin can't execute a sign_out / purge run itself (expect ERROR, nothing changes).
BEGIN; SET LOCAL ROLE traced_admin;
UPDATE admin_action_runs SET status = 'executing' WHERE kind IN ('sign_out', 'purge') AND status = 'confirmed';
ROLLBACK;
-- (no confirmed sign_out / purge run → 0 rows, no error: fine.)

-- 2. Hatch #20 still refuses a billing kind.
BEGIN; SET LOCAL ROLE traced_admin;
SELECT admin_purge_preview('00000000-0000-0000-0000-000000000000', 'trial_extend');   -- expect ERROR A4A_WRONG_KIND
ROLLBACK;

-- 3. No new grants.
SELECT grantee, string_agg(privilege_type, ',' ORDER BY privilege_type) FROM information_schema.role_table_grants
 WHERE table_name IN ('admin_action_runs', 'billing_events', 'billing_periods', 'billing_subscriptions') GROUP BY grantee;
-- expect: the same set as before the deploy.

-- 4. New columns default to no extension.
SELECT count(*) FILTER (WHERE trial_extension_days <> 0) FROM billing_subscriptions;   -- expect 0
```

## 3. Rehearsal on prod — a throwaway account (never a real merchant)

1. Sign up a fresh test account (web signup, an address you control, name e.g. `A5B Rehearsal <date>`). Flag it
   "test account" on its merchant page (Flags).
2. **Extend trial + undo** (if the account is trialing):
   - Merchant page → Billing → Subscription actions → *Extend trial* → 3 days → *Show what will change*: the trial end
     moves 3 days, the e-mail line says whether the owner is e-mailed. Continue → passkey → Done.
   - Check: Settings › Billing on the account shows the new date; Billing timeline row `trial_extended`, by `admin`;
     Actions page lists the run with before / after; founders got one e-mail (no merchant name).
   - *Undo last trial extension* → passkey → the trial end is back.
3. **Cancel + undo** (needs an active paid plan — use a test-mode account only, never a live card; skip on prod if
   there is no test-mode paid account, and run it on staging instead):
   - *Cancel at period end* → type the merchant name → passkey → Done: Settings › Billing shows "ends on <date>".
     The owner's e-mail says "Your subscription will end on <date>".
   - *Undo cancel* → passkey → the subscription renews as usual; owner e-mail "Your subscription continues".
4. Refusals worth seeing once: *Retry the failed charge* on any account → refused with "Saved cards are off" while
   `KASHIER_SAVE_CARD_ENABLED=false`; *Next month free* on a yearly plan → refused.
5. Results (2026-12-12, Marawan):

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

Known follow-ups: undo-extension e-mail (123ru7v4th4); exempt-from-panel (billing session); free month then month →
year upgrade; "Complimentary" line in the owner's payment history; voiding an unused free month from the owner
screens; y4 time-of-day flake (billing session, 123ru7v4rnf).

## 4. Undo / rollback

- Each action has its undo in the panel where one exists (extend ↔ undo extension, cancel ↔ undo cancel, a scheduled
  downgrade ↔ the owner's / ops' existing "undo scheduled change"). A free month that should not have been given:
  before it starts, ops deletes nothing — record a follow-up (a "void unused complimentary period" action is not built).
- Code rollback: the previous image still reads every V294 row (new values only widen CHECKs; the two new columns
  default to 0 / NULL). A rolled-back image ignores `trial_extension_days` → an extended trial would end on the
  standard date at the next trial-end run — undo extensions before rolling back.
