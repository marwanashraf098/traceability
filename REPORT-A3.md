# Super admin A3 — report (branch `admin-a3`, NOT merged)

ClickUp 123ru7v4683 (epic 123ru7v3bxy). Worktree `~/Documents/traceability-admin-a3`, from origin/main 61c3f395.

**Migration numbers:** V281 is already used by the unmerged local branch `feat/portal-title-refunds-off-block-cheaper`
(`V281__portal_title_refunds_block_cheaper.sql`), so A3 uses **V282 + V283** and skips V281. Whichever of the two
branches merges SECOND must check Flyway order: if A3 reaches prod first, V281 would be applied out of order and
Flyway refuses it by default — renumber the portal branch's V281 to the next free number (or merge the portal branch
first). The migration-count tests here say 280 files (V1–V282 minus V38 and V281); they need a bump when either merges.

## A3a — Merchants list

**Built**
- `GET /admin-api/merchants` returns one row per tenant: name, signed up, couriers (Bosta / other couriers), Shopify state
  (connected / disconnected + `disconnected_at` + `disconnect_reason`, from the existing `stores` columns, no new column),
  activity status, last activity, pieces, % barcoded, % packed in Traced over 30 days (orders shipped in 30 days that had a
  `pack` piece event), open portal requests, founder flags and hint badges. Each tenant is read under
  `TenantContext.runAs` on app_user with RLS, with a 5 s statement_timeout per tenant. A failing tenant shows
  "unavailable" on its own row. Results are cached for 60 s and the tenant list comes from `admin_tenant_list()` (#18).
- `ActivityStatus` is a pure class with named constants (ACTIVE_WINDOW 7 d, QUIET_AFTER 14 d, JUNK_AFTER 14 d). The
  precedence is documented in the class: Test → Shopify disconnected → Active → Went quiet → Receiving → Integrated only →
  Signed up only. A tenant counts as Test if it is flagged is_test, is_demo, or a simulated-courier tenant.
- `GET /merchants/signups` lists tenants newest first with a masked owner email/phone. Reveal goes through the existing
  `/admin-api/reveal` (entity `user`) with a step-up.
- `GET /merchants/demo-leads` lists leads newest first, masked, up to 500. `POST /merchants/demo-leads/{id}/reveal`
  (name / email / phone) needs a step-up and is audited as `reveal` without the value.
- Hints are read-only badges and never trigger an action:
  - Same owner email, owner phone or shop domain across tenants. These are compared through an HMAC with a per-process
    random key, so no plaintext is kept in the cache.
  - Test-like name.
  - Signed up more than 14 d ago with no activity.
- `admin_tenant_flags` (V282): `GET` / `PUT /merchants/{id}/flags`, editable from the list and from the merchant 360
  page. Each change writes one `tenant_flags_changed` audit row with before/after for is_test / ignore_in_health. The
  note is recorded only as "note changed", never its text. Flags are read fresh on every load, so an edit shows at once.
- Every list load writes one `merchants_list` audit row with {view, rows, unavailable} and no PII.
- Record pages are now titled by the record type (Order / Piece / AWB / Merchant) instead of "Search".
- Frontend: `merchants.tsx` (tabs, status tiles that filter, name filter, sortable columns, "hide test & junk", hint
  badges, inline flags editor), `flags.tsx` (shared with the merchant 360), Merchants marked ready in the nav, and audit
  labels for the new actions.

**Migration V282** (`V282__admin_a3_tenant_flags.sql`, additive)
- `admin_tenant_flags`: PK tenant_id → tenants ON DELETE CASCADE; `note ≤ 500` CHECK; `updated_by` → admin_users.
- RLS ENABLE + FORCE, policy `admin_only` TO traced_admin. SELECT / INSERT / UPDATE to traced_admin; REVOKE ALL from
  PUBLIC, app_user, anon and authenticated. No rows are seeded.
- **demo_leads (pre-approved):** `GRANT SELECT (id, name, email, phone, source, consented_at, created_at) ON demo_leads
  TO traced_admin`. The `ip` column is not granted and no write is granted. **Deviation to note:** demo_leads is RLS +
  FORCE with an INSERT-only policy (V259), so the column grant alone returns zero rows. I added one policy,
  `admin_read ON demo_leads FOR SELECT TO traced_admin USING (true)`. It is a policy, not a grant, and it widens nothing
  beyond the approved SELECT.

**Tests added**
- `ActivityStatusTest` (14): every status, the window edges and precedence.
  - Revert checks: disconnected moved below active → p2 red; quiet window swapped → q2 red; receiving ignoring activity →
    r2 red.
- `AdminMerchantsHttpAppUserTest` (8): runs the whole app as app_user with the admin pool as traced_admin. Covers
  statuses + numbers, masking + hints, flags (403 without CSRF; the audit row has no note text), demo leads + reveal
  step-up, one audit row per load, one tenant unavailable while the page stays 200, the 60 s cache, and grants.
  - Revert checks (all red, then restored): owner email unmasked → m2; flags taken from the cache → m3; note text in the
    audit → m3; per-tenant catch removed → m1 + m6; demo-lead step-up removed → m4.
- `AdminA3SchemaTest` (4): RLS forced with traced_admin-only policies; no privileges for any other role; traced_admin
  has exactly S/I/U; the demo_leads column grant excludes ip and is read-only.
- Frontend `merchants.test.tsx` (7): rows, tile filter, name filter, sort, flags PUT with CSRF, signups reveal, demo-lead
  reveal, record titles, and merchant 360 flags.

**Existing tests changed**
- `MigrationSmokeTest` 279 → 280 and `NotTracedBackfillTest` 224 → 225 (pre-approved bumps).
- `adminApp.test.tsx` (approved): the "Soon" count drops as slices land, and the coming-soon click moves to Actions.

**Green:** the above, plus AdminSchemaTest, AdminEndpointCoverageTest (discovers the new endpoints), RlsTableCoverageTest,
NoPublicRoleGrantsTest, AdminRecordsHttpAppUserTest and AdminSearchHatchTest, and all admin frontend tests.

**Notes**
- `review-tenant-reset.sql` deletes every row with a `tenant_id` of that tenant, so it also clears that tenant's flags.
  This is harmless; re-flag after a reset.
- "% barcoded" = order lines in the last 30 days that carry an allocation. "% packed in Traced" = orders shipped in the
  last 30 days that have a `pack` piece event.
