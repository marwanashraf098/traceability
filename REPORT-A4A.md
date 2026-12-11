# REPORT — Super admin A4a: actions + guided tenant purge

ClickUp 123ru7v4fja (epic 123ru7v3bxy). **Merged, deployed 2026-12-11 (prod V292), prod rehearsal passed.** Main fast-forwarded to d013e31d;
deployed by Marawan 2026-12-11 ~22:30 Cairo (prod V292). The `admin-a4a` branch and worktree are removed.

## Migration number: V292 (not V287)

V287 was free when I started. Main has since taken V287 (shipment_status_history index), V288 (billing customers per
mode), V289 (free gate), V290 (paid plan gate; ALTERs only) and V291 (R4 `shopify_exchange_hold`, merged 2026-12-11,
not deployed). Prod's newest migration is V290 (checked 2026-12-11). **V292** is the next free number on main and prod;
the branch is rebased on main d43dda09. c2 still holds its own V291 (`variants_shopify_deleted`) and must renumber after this.

R4's V291 adds one tenant table, `shopify_exchange_holds` (FKs to return_requests / return_request_items / variants,
nothing references it) — it is in `admin_purge_tables()` at L0. Fetch again right before merging; the number must still be free on main AND prod.

Main's V289 added four tenant tables (`billing_free_gates`, `billing_keep_piece_choices`,
`billing_keep_choice_variants`, `billing_keep_choice_scans`). They are in `admin_purge_tables()` (L0). Without that,
the coverage check refuses every purge, which is exactly what that check is for.

## What was built

**Action framework (Step 1)**
- `admin_action_runs`: RLS + FORCE, traced_admin SELECT / INSERT / UPDATE only. A guard trigger enforces that
  traced_admin can only insert drafts, can confirm only from a draft, and can never set executing / done or write the
  result. Identity columns can't change for anyone. There is one live run per tenant.
- Only code-registered actions exist (`ActionKind`: `sign_out`, `purge`). There is no SQL text, table name or free
  parameter anywhere in the path.
- Flow: choose → dry run (a draft, refused while a check fails) → confirm (passkey step-up within 5 min plus the
  merchant name typed exactly) → executed at once.
- At execute, hatch #20 re-runs the dry run and refuses with A4A_DRY_RUN_CHANGED if the hash changed. A confirmed run
  older than 10 min is refused and marked `expired`; a sweep every 2 min expires the ones nobody executed.
- The step-up is checked twice: in Java (`AdminPrincipal.steppedUp`), and again inside the hatch against the session
  row. The hatch requires a live full session, `step_up_at` within 5 min, the step-up passkey being the one recorded on
  the run (`admin_sessions.step_up_credential_id`, new), that passkey not removed, and the admin not disabled.
- Every state change writes an audit row (`action_find / _draft / _confirm / _confirm_refused / _done / _failed /
  _expired / _cancelled`). Searches store only a hash of personal terms, as A2a does.
- Every executed or failed run is e-mailed to every active founder: ids, counts and error codes only. The mail goes per
  founder through `MailSendLimiter` and records `notice_sent_to`, with retries.
- Actions page: history with filters (action, status, merchant id) and a run detail showing the dry run, the result,
  who created and confirmed it, and the backup state.

**Purge wizard (Step 2)**
1. **Find** by merchant id, owner email, shop domain or name. Each result shows a masked owner email, its shops and
   duplicate hints.
2. **Release checks**, each one shown:
   - tenant allowed (not the demo or a review tenant)
   - coverage
   - signed out ≥ 30 min (D4; the wizard has a "Sign everyone out" action and a countdown)
   - Shopify app uninstalled (D8)
   - no courier work in flight
   - billing settled
   - never paid (D3)
   - nothing open
   - queues drained
   - Shopify writes settled
   - no cross-tenant links
   - within the size limit (D7)
3. **Dry run**: row counts per table, total rows and the backup size estimate.
4. **Passkey + typed name**. The "Release trial claim" option is off by default (D5).
5–7. **Backup → delete → verify**, all in ONE hatch call and ONE transaction (below).
8. **Done screen**: a result summary and the Arabic message for the merchant. It is copy only and never sent.

**Fully transactional.** `admin_purge_execute` does everything in one transaction:
- backs up every row of the tenant tables, minus secret columns, into `ops_backup.tenant_purge_rows`;
- deletes in a frozen FK order, checking deleted = backed up per table;
- deletes the tenant;
- proves zero rows are left.

Any error rolls back everything, including the backup and the tombstone, and the run can simply be executed again
(h8). Audit rows and `admin_action_runs` are kept. Snapshot / flags / alert state go with the tenant's rows, and the
admin directory drops the tenant. The trial claim survives as a tombstone (sha256 of the shop, no FK) unless it is
released.

## Your decisions, as built

| | Decision | Where |
|---|---|---|
| D1 | Hatch #20 = preview + execute. `SET LOCAL lock_timeout = '5s'`, statement_timeout 600 s (rehearsal below). `ops_backup.tenant_purge_rows` readable by postgres only. Registered as #20 in CLAUDE.md. | V292, `AdminPurgeHatchTest.h1` |
| D2 | `billing_events` DELETE only with the `traced.purge_run` marker naming an `executing` purge run of THAT tenant. A marker alone is refused, and so is another tenant's run. | V292 trigger, `h9` (both cases) |
| D3 | Any successful charge or receipt, ever → refused. | `never_paid` check, `h5` |
| D4 | Sign everyone out (users off, sessions / pairings revoked, couriers disconnected) + a 30-min wait, shown as a countdown. | `sign_out` kind, `h6`, frontend |
| D5 | Trial claim kept as a tombstone keyed by the shop hash. "Release trial claim" option, default off. | `billing_trial_claim_tombstones`, `BillingTrials.claimShop`, `h7`, `a8` |
| D6 | 30-day retention; `TenantPurgeBackupCleanupJob` (04:40 Cairo) deletes the backup; history shows "Backup deleted on …". | `a9` |
| D7 | Size limit `admin_purge_row_limit()` = 150,000 rows; over it → "use the manual script". No FK indexes added. | rehearsal below |
| D8 | Shopify app must be uninstalled (a deleted store counts); never-connected tenants pass. | `shopify_uninstalled` check |

## D7 rehearsal (prod-sized)

I restored the 23 Oct prod dump (53 tenants) locally, migrated it to V286 and then V292, and purged the largest tenant
through the real hatch: **Femine, 86,850 rows → 21.4 s, 147 MB backup, zero rows left.** The dry-run preview took
0.7 s. The local database runs with fsync off, so on prod I'd assume 3–5× that, about 1–2 min.

- **Row limit 150,000** stays: about 3.5 min worst case on prod.
- **statement_timeout 600 s** stays: about 3× margin.

Prod has grown since October. Re-check the largest tenant's row count before the first real purge (the runbook says
how; that is a read).

## Tests (each revert-checked: the guard removed → the named test red → restored)

| # | Mutation | Went red |
|---|---|---|
| R1 | hatch: no 10-min expiry | h2 |
| R2 | hatch: no tenant check | h2 |
| R3 | hatch: no kind check | h2 |
| R4 | hatch: no confirmed / already-executed check | h2 |
| R5 | hatch: step-up window 5 → 10 min | h3 |
| R6 | hatch: no dry-run hash compare | h4 |
| R7 | hatch: release checks ignored | h5 |
| R8 | D2: marker alone allowed | h9 |
| R9 | D2: any tenant's executing purge allowed | h9 |
| R10 | backup skipped | h7, h8 |
| R11 | secret columns kept in the backup | h7 |
| R12 | a table left out of the purge list | h11 (+ h4, h5, h7, h8) |
| R13 | no trial-claim tombstone | h7 |
| R14 | EXECUTE granted to app_user | h1 |
| R15 | guard trigger lets traced_admin set executing | h10 |
| R16 | Java: no step-up check | a3 (+ later steps) |
| R17 | Java: typed name ignored | a4 |
| R18 | founder mail gets the merchant name | a5, a6, a8 |

The required list, mapped:
- **No step-up / stale step-up blocked:** a3 (Java) and h3 (hatch, session row).
- **Wrong typed name:** a4.
- **Expired confirmed run:** a7 and h2.
- **Changed hash:** a6 and h4.
- **The hatch refuses** unknown, unconfirmed, already-executed, wrong-kind and wrong-tenant runs (h2), and callers
  other than traced_admin (h1).
- **Failed release check blocks:** a2 and h5.
- **Zero rows left, other tenants untouched, backup holds the tenant's rows:** h7 and a8.
- **Mid-way failure safe:** h8.
- **No personal data in e-mails:** a5, a6 and a8.

New test classes:
- `AdminPurgeHatchTest` (h1–h11, postgres + traced_admin + app_user connections)
- `AdminActionsHttpAppUserTest` (a1–a9, the whole app on app_user + RLS, two founders)
- frontend `src/test/admin/actions.test.tsx` (6)

Existing assertions changed (approved 2026-12-10):
- `MigrationSmokeTest` 290 → 291 files (V1–V292, V38 never used).
- `NotTracedBackfillTest` 235 → 236 (+V292; the same count change main makes with every migration).
- `AdminSchemaTest.s4`: admin_sessions updatable columns gain `step_up_credential_id`.
- `RecurringJobZonesTest.z1`: the daily-job list gains `tenant-purge-backup-cleanup` (approved 2026-12-11).
- `adminApp.test.tsx`: "Soon" 3 → 2; Actions opens its page.

## Suites

After the final rebase (main at V291), run serially on 2026-12-11, all green:
MigrationSmokeTest 2, NotTracedBackfillTest 1, RecurringJobZonesTest 3, RlsTableCoverageTest 4, NoPublicRoleGrantsTest 6,
AdminSchemaTest 7, AdminEndpointCoverageTest 6, AdminPurgeHatchTest 11, AdminActionsHttpAppUserTest 9 (49 tests).
Frontend: admin tests 50/50, `tsc` clean; the full frontend suite (before the rebase) passed 2806, with only the known
bazarC1 flake red.

An earlier targeted run (02:29–02:44) was red for reasons that weren't regressions: a stale `V287__admin_a4a…` file left
in `target/classes` from before the renumber ("more than one migration with version 287"; fixed by `mvn clean`), Docker
overloaded by c2's suite starting at the same time (~80 containers, "Container startup failed"), and
RecurringJobZonesTest.z1, which needed the new daily job in its list (edit approved).

The full backend suite was not run before the merge (other worktrees' suites kept Docker busy; the merge instruction
asked for the migration tests). It was run after the deploy, below.

### Full suites after the deploy (2026-12-11, origin/main 996b38e9, no other suite running)

**Backend: 6283 tests, 5 red in the full run, none of them A4a's:**

| Red | Verdict |
|---|---|
| `ExchangeBackfillTest` | Allowed (expected red). |
| `ShopifyNativeReturnsMirrorTest.z1_golden` | Allowed (known red on main, `Expecting actual: "[]"`, ClickUp 123ru7v47tq). |
| `inventory.ReturnUnitLinkTest` | **Infra.** Its Spring context never started: Flyway couldn't connect to its Postgres container ("error occurred while setting up the SSL connection"). Green alone, 11/11. |
| `FlexibleLabelingRolloutTest` n1, n2 | **Flake to watch.** `POST /api/v1/auth/signup` answered 404 "not found" in 0.011 s. Nothing in the app writes that lowercase body, so the request probably reached something else on the port under load (not proven). Green alone, 2/2. Tracked in ClickUp 123ru7v4qwx. |

**Frontend: 350 files, 2901 tests, all passing.**

**A4a miss found by the full suite:** `BazarSellersTest`'s list of allowed SECURITY DEFINER functions didn't name hatch
#20's two functions. Another session fixed it on main in 996b38e9 (the commit the suites ran on). The pre-merge
targeted runs didn't include that test.

## Prod checks + rehearsal (2026-12-11)

**Checks after the deploy (Marawan):** V292 applied OK. `admin_purge_preview` / `admin_purge_execute` are SECURITY
DEFINER, owner postgres, search_path fixed, EXECUTE traced_admin only (app_user / anon / authenticated can't). The
helper functions are not definer. 19 definer functions in total. `ops_backup.tenant_purge_rows` is unreachable by
app_user / traced_admin / anon (no schema USAGE). `admin_action_runs` and the trial-claim tables are RLS + FORCE.

**Rehearsal PASSED** on throwaway tenant `5a7158ff-dc8f-4302-915c-069678be7eb2`:
- `sign_out` run 23:09 (1 user deactivated); `purge` run 23:41, after the 30-minute wait: status done, 3.0 s.
- 11 rows deleted across 10 tables, 11 backup rows: the counts match. The `billing_events` row was deleted, so the D2
  trigger path works on prod.
- A sweep of every public table with `tenant_id`: 0 rows left (only `admin_action_runs` kept, by design).
- Audit trail complete: find / draft / confirm / done for both runs.

## Not done / follow-ups

- **Next in the admin panel:** A5b (subscription money actions through the A4a action framework); A4b (the remaining
  actions, then retire `/api/v1/ops/*`); FK indexes for faster purges (ClickUp 123ru7v4fkc).
- **Lesson:** merging before the full suite let the `BazarSellersTest` miss through. The full suite stays mandatory
  before every merge.
- **"Anonymise paid merchant"** (keeps billing records) is a later action. A paid tenant can't be purged.
- **Restore from a backup** has no in-app path; a reviewed script per case within the 30 days.
- **The `admin_purge_tables()` maintenance rule** is in CLAUDE.md: every new tenant table must join it in its own
  migration, or purges stop (on purpose) at the coverage check.

## Files

- **Migration:** `V292__admin_a4a_actions_purge.sql`
- **Java:**
  - `admin/actions/*` (ActionKind, AdminActionRuns, AdminActionsService, AdminActionsController, ActionNotices,
    ActionNoticesJob, TenantPurgeBackupCleanupJob)
  - `AdminSessions` (step-up credential), `AdminLoginService`, `AdminMailer`
  - `MerchantsService.cards`, `TenantDirectory.remove`, `BillingTrials` (tombstone)
- **Frontend:** `admin/actions.tsx`, `api.ts`, `shell.tsx`, `admin.css`
- **Docs:** CLAUDE.md (hatch #20, the `billing_events` exception, the A4a section),
  `docs/runbooks/admin-a4a-rollout.md`, PROGRESS.md, requirements-checklist (1.6f)
