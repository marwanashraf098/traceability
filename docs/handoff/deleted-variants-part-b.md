# Handoff — deleted Shopify variants: Part B (and what's left before it)

> **Part B is DONE (2026-12-12).** Merged to main `d6398f5f` (PR #21), deployed 2026-12-12 (V293 applied 02:09),
> backfill applied 2026-12-12 14:05. C2 (#19) merged earlier. What remains is in section 6.

Written 2026-12-10 for a fresh session. Read this, `CLAUDE.md` (piece_events writers, Main reconcile, FR-17 v2,
claim-before-call) and the top of `docs/PROGRESS.md`. Prod DB: Supabase project `slolxjgtdeetptnwpmib`, read-only
queries only, always `SET LOCAL statement_timeout` and keep them light (raw jsonb scans over the whole catalog time out).

---

## 1. The problem

A merchant deletes a variant in Shopify and creates a replacement with the same title / options (new variant id, new
inventory item). Traced never learns about the delete:

- Only `products/create` and `products/update` are subscribed — no `products/delete`.
- `ShopifySyncService.ingestProductWebhook` / `upsertProduct` only insert or update variants (UPSERT_VARIANT
  `ON CONFLICT (product_id, external_id)`); nothing removes or marks a variant. `variants` has no soft-delete column.
- So the dead variant stays in every picker forever. Staff receive stock onto it; every Shopify write for it fails at
  activation:
  `Activation at the Traced location failed (adjust not sent): inventoryActivate failed: The product couldn't be stocked
  at Traced Main Warehouse because the product was deleted.` — stored as `status 'failed'`, `failure_class 'never_sent'`,
  5 attempts, `next_attempt_at NULL` (no retry left). Shopify never counts those units; every later departure of those
  pieces is skipped `arrival_not_counted`.

No picker filters dead variants (nothing marks them): receiving search (`/receiving/variants/search`), `/catalog`
(receiving grid, labels), the stock list, Lookup, stock-take scope, transfers, bazar catalog, label codes — and the
portal's `ExchangeOptions` / `ExchangeCatalogue` (a customer could be offered a dead variant).

## 2. The evidence rule (never mark on a guess)

A variant is deleted in Shopify only when BOTH:
1. a candidate signal points at it (see detection sources below — e.g. a claim error containing
   `product was deleted`, or the variant missing from a REST product payload), AND
2. a GraphQL `nodes(ids: [<variant gid>])` read returns `null` for it.

If a later read returns the node again, clear the mark. REST product payloads can be truncated; never mark from a
payload alone.

**`products.raw` has two formats** (memory `reference_products_raw_shapes.md`):
- REST webhook shape: `raw->'variants'->n->'id'` is a NUMBER → "variant id absent from raw" is a valid candidate test.
- GraphQL import shape: variants carry `gid` strings → the absent-from-raw test gives false positives. Classify with
  `jsonb_typeof(raw->'variants'->0->'id')` first.
`variants.option1/2/3` are GENERATED columns from `raw->>'option1'…` (V149) — never INSERT them; fixtures set `raw`.

## 3. Cross-tenant findings (Step 0, 2026-12-08, read-only)

| Tenant | What | Status |
|---|---|---|
| **Allshades** (a0105714-5d25-41e7-ab45-0b7c68997238) | 6 dead → live pairs, 174 pieces | **Fixed by Part A** (applied 2026-12-09 08:01). Two more dead variants with NO pieces (Part B marks them): Olive Green x Grid S/M `85e52c14-fae0-49a1-a220-8a18c5ee18bd` (Shopify 49359356330038) and Wide-Leg S / Black `0c45cfa5-9af8-4bac-9101-430d3ae93b5d` (Shopify 49193222012982) — their twins already hold 40 / 18. |
| **Floe Wear** | "🎁 The Robe (100% off)", 2 variants, ~298 available pieces; 13 return +1s failed "was deleted" while the variants are still in the stored product → most likely the WHOLE product was deleted; no same-title twin | **Merchant decision pending.** Not remappable. |
| **hs-sparkle-clothing** | 5 deleted variants. 3 have a same-title twin: Corsette Burgundy/XL `02108c8e-d696-40f9-95cb-801cbf8f9359` → Shopify variant 68330832953636; Corsette Navy/XL `0c8d0085-3899-4a47-a599-b16fc4c19b3c` → 68330832986404; Rove dark brown `40784974-5b69-408a-aa62-235126e91287` → 68307360645412. 2 have none: Corsette Brown/2XL (7 available), MID-Neck Top Cafe (11 available). Also ~40 more variants missing from stored REST data, 107 pieces in custody, NOT confirmed deleted. | **Open item 2** (dry run of the 3 pairs). The live Traced ids: look them up by `variants.external_id = 'gid://shopify/ProductVariant/<id>'`. |
| **Tirenti** | Bosco 37 / 38: 3 + 3 available, no twin | **Merchant decision pending.** |
| **Allura lingerie** | 15 deleted variants, every piece voided / lost (history only) | Part B marks them; nothing to move. |
| **BROEK** | 4 variants (7 available) missing from REST data, no failed push yet | Unconfirmed — the Part B backfill decides (nodes read). |
| False positives | soccer corner, testReciving, Cotton Pro, SXTEEN, The Snouts, Dolt.eg | GraphQL-format `products.raw`; the absent-from-raw check can't read it. Ignore. |

## 4. What Part A built (merged PR #18, main 4659044c — reuse it, don't rebuild it)

- `InventoryLedger.remapVariant(pieceId, from, to, reason, actor)` — **the THIRD piece_events writer (approved
  2026-12-08), variant remaps ONLY.** Guarded UPDATE of `pieces.variant_id` (piece still on `from`, same status, row
  lock; both variants of one product in the tenant) + one `variant_remapped` event (from = to = status; metadata
  from_variant / to_variant / reason). Status, location, labels unchanged. In CLAUDE.md's writer list.
- `inventory.VariantRemapService.run(pairs, apply, actor)` (caller sets TenantContext; no transaction open) +
  `POST /api/v1/ops/variant-remap {tenantId, pairs:[{deadVariantId, liveVariantId}], apply}` (X-Ops-Secret, dry run
  unless apply=true, runs under the tenant on app_user + RLS). Per pair:
  - moves only `available` / `out_on_transfer` pieces (`MOVABLE`); sold / delivered / voided / lost / destroyed /
    with_courier / transferred_out stay on the dead variant (`STAYING`); any other in-custody status — reserved,
    packed, awaiting_pickup, return_pending_inspection, damaged, on_hold, plan_held, return_in_transit — or an unknown
    status REFUSES the pair (fails closed);
  - **claims per (receipt, live variant, Main) — approved:** the dead receipt claims → `superseded_by_repair`
    (+ superseded_at, next_attempt_at NULL); one new `receiving_session` claim per (receipt, live, Main), written
    `failed` / `never_sent` with error `ShopifyInventoryService.REMAP_NOT_SENT_YET` in the remap transaction (Main
    reconcile's `claim_in_flight` skips the twin meanwhile — no double write), sent once after commit by
    `ShopifyInventoryService.sendRemapArrival` (existing `attemptIncrement`: activate first, positive only); a crash →
    the increment retry job sends it. That key is what `PieceShopifyRules.arrival` and `ArrivalRevisit` read, so later
    departures of the moved pieces behave like any receipt's;
  - **away pieces included in the +N — approved** (their transfer push left them out; they get no +1 on return).
    Their `transfer_pieces.line_id` moves to the live variant's `transfer_lines` row (scan-back bumps the line by the
    piece's variant); the dead line is deleted once empty;
  - refusals: dead not proven deleted (`DELETED_EVIDENCE_SQL`), live also deleted, not same product / title / options,
    open stock take on either variant, a moving piece with an open Shopify claim (incl. skipped `arrival_*`), an away
    piece on a bazar transfer or whose transfer push removed it, a dead receipt claim that isn't `failed never_sent`, a
    twin claim already there, and the **twin guard**: a fresh Shopify read of the twin at Main (on_hand − damaged) must
    equal `MainReconcileService.targetsFor` (read-only extraction of a run's EVALUATE + `rawTarget`), with nothing in
    flight for it;
  - one `audit_log` `variant_remap` row per pair.
- Test `VariantRemapHttpAppUserTest` m0–m6 (whole app on app_user, real HTTP); revert-checked. Its fixture's transfer
  sync row needs `location_id = Main` (`detectTransferStockNotRemoved` joins on it).

## 5. Part B design (approved: "design as proposed", 2026-12-08)

### Migration — V287 (confirm free on main AND prod right before merge)
- `variants.shopify_deleted_at timestamptz`, `variants.shopify_deleted_source text` CHECK IN
  (`webhook`, `products_delete`, `import`, `push_error`, `backfill`), partial index on deleted rows. RLS unchanged.
- Add `'variant_deleted'` to `shopify_inventory_adjustments.failure_class` CHECK (today never_sent / rejected /
  ambiguous).
- Bump MigrationSmokeTest and NotTracedBackfillTest (pre-approved count gates). Follow memory
  `feedback_migration_numbering.md` (fetch before every merge; list the last 3 migrations).

### Detection — ONE writer, `catalog.VariantDeletion`
Every candidate is confirmed by GraphQL `nodes(ids:)` (null = deleted) before marking; a node that comes back clears the
mark. Candidates:
- (a) `products/update`: variants of the product missing from the (REST) payload;
- (b) **new `products/delete` subscription — APPROVED**: bump `RegisterShopifyWebhooksJob.TOPICS_VERSION` and update the
  topic-list tests (approved); every variant of the product is a candidate;
- (c) the catalog import (`upsertProduct`): variants Traced holds that the import no longer returns;
- (d) the increment failure classifier: an error containing `product was deleted`;
- (e) a one-off backfill (Floe Wear, Allura, BROEK, the hs-sparkle ~40): **dry run first, report per tenant; marking
  is metadata only — no piece moves, no Shopify writes.**

### Hide / block / badge
- ONE SQL rule "deleted and no pieces in custody" → hidden from receiving search, `/catalog`, the stock list, Lookup and
  transfer pickers, stock-take scope, bazar catalog, label codes, portal ExchangeOptions / ExchangeCatalogue.
- `shopifyDeleted: true` key present ONLY when set (existing golden tests stay byte-identical).
- Deleted variants still holding pieces: red "Deleted in Shopify" badge.
- Block with 409 `VARIANT_DELETED_IN_SHOPIFY` (EN + AR): receiving lines and finalize, label printing (variant + runs),
  adding to a transfer. **Scanning existing pieces must keep working.**

### In-app fix
- `GET /variants/{id}/remap-candidates` — live variants of the same product with the same title / options.
- `POST /variants/{id}/remap {toVariantId}` — owner / manager, confirm dialog, calls **`VariantRemapService`** (same
  rules, same twin guard, same claims).

### Alert + failure class
- New MEDIUM condition-only `shopify_variant_deleted`, one per marked variant with pieces in custody: "<product ·
  variant> was deleted in Shopify — N pieces can't sync. Move them to the live variant."
- Failed claims on a marked variant → `failure_class 'variant_deleted'`: no retry, and they must NOT also raise the
  generic sync-failed alert (`inventory_increment_sync_failed` / `void_hold_sync_failed`) — no double alert.

### Tests (each revert-checked)
- Variant replaced by a same-title variant with a new id → marked (after the nodes read), hidden from receiving, remap
  pushes exactly once.
- A REST payload missing a variant whose node still exists → NOT marked; a node that returns → mark cleared.
- products/delete → all variants of the product marked; topic list + TOPICS_VERSION.
- Twin guard mismatch → nothing sent; sold piece not moved, its −1 not re-queued; away pieces counted (Part A tests).
- 409 VARIANT_DELETED_IN_SHOPIFY on receive / label / transfer; scanning an existing piece of a marked variant works.
- `variant_deleted` claims raise only `shopify_variant_deleted`.
- Labels PDF unchanged; golden outputs unchanged when nothing is marked.
- Backfill dry run writes nothing; apply writes only the two columns.
- The whole app on app_user (RLS) for the endpoints.

## 6. Open items, in order (updated 2026-12-12, after deploy + backfill)

Done: C2 (#19), Part B (#21, deployed, V293), backfill applied (hs-sparkle 41, BROEK 47, Allura 34, 3D-Hub 4; Floe Wear
2 and Tirenti 2 were already marked by live detection; a re-run dry run finds nothing left).

1. **mashwar (wu8khc-e0.myshopify.com) webhook re-registration** — the products/delete registration failed at the
   startup topic backfill, so the store stayed on `webhook_topics_version` 2 (56 / 57 stores are on v3). Check the
   `Webhook topics for wu8khc-e0.myshopify.com … failed […]` log line for the cause; the backfill retries it at the next
   startup.
2. **hs-sparkle remap** after the merchant CANCELS stock take da67ad17 (don't finalize it, don't touch it). Then dry run
   through the in-app "Move pieces" (or the Part A endpoint, `apply:false`), report, apply only after Marawan approves.
   ~30 pieces on deleted variants.
3. **BROEK (7 pieces), Allura (3), 3D-Hub (6):** the in-app "Move pieces to live variant" where a twin exists; a
   merchant decision where none does.
4. **Floe Wear (299 pieces — whole product deleted) and Tirenti (6 — Bosco 37 / 38):** no twin — merchant decision
   (recreate the product in Shopify, or write the pieces off).

## 7. Rules that bite here
- Increment-only Shopify writes; no new decrement path. Traced writes only to the Traced Main location.
- `@Transactional` + `TenantContext.require()` on every service method touching RLS tables; no DB transaction open
  during a Shopify call; every DB touch inside a non-transactional flow wrapped in `TenantContext.runAs`.
- Applied migrations are immutable; forward only. `ORDER BY created_at DESC, id DESC`, never `id DESC`.
- Before editing ANY existing test: report and wait (memory `feedback_stop_before_editing_tests.md`); adding registry
  entries (PortalOrderLeakTest, ShadowOrderLeakTest, RlsCoverageTest, migration count gates) is pre-approved.
- Remap / transfer fixes on write-mode reconcile stores: never advise manual Shopify edits — reconcile reverts them.
- Known reds in the full backend run: ExchangeBackfillTest; `ShopifyNativeReturnsMirrorTest.z1_golden` (red on clean
  main, ClickUp 123ru7v47tq).
- `~/Documents/traceability` may hold another session's uncommitted work — use a separate worktree from `origin/main`.
