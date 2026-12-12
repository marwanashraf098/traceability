# Full Requirements Checklist — v1.3
One line per requirement · [M] Must / [S] Should / [C] Could · use as the build backlog: check items off as they ship.

## FR-1 Tenant & Account
- [x] 1.1 [M] Tenant signup: business name, owner, email, phone, password (verification [S])
- [x] 1.2 [M] Guided onboarding checklist: connect Shopify → connect Bosta → import → test label → first receiving [wizard + 5 component tests Round 3]
- [x] 1.3 [M] Auto-create default "Main Warehouse" location per tenant
- [x] 1.4 [M] Tenant settings: name, pickup address, label size, language AR/EN, timezone [frontend Settings screen Round 2]
- [ ] 1.5 [S] Plan display + manual invoicing status (no online payments)
- [ ] 1.6 [M] Internal super-admin: list/suspend tenants, logged impersonation
  - [x] 1.6a A1a RLS + grant hardening (V259) · [x] 1.6b A1b admin foundation — traced_admin role + admin tables, separate chain on admin.tracedtech.com, password + passkey sign-in, sessions, audit log, CLI enrollment (V267; not deployed) · [x] 1.6c A2a global search (built 2026-12-04 on feat/admin-a2a-search, not merged) — hatch #18 (V269) + indexes V270–V278, masked results, reveal with step-up, audited
  - [x] 1.6d A3 (built 2026-12-05, merged + deployed 2026-12-06) — A3a merchants list + signups / demo leads + founder flags (V282) · A3b platform health + founder alerts (hatch #19 V283, ADMIN_ALERTS_ENABLED default off) · A3c Shopify stock sync, read-only (drift from stored Main reconcile sweeps)
  - [x] 1.6e A3p (built + merged + deployed 2026-12-06, main bd6fd28e) — background tenant snapshot (V284 `admin_tenant_snapshot`, job every 5 min, tiers), Merchants / Health / Stock sync read it (< 100 ms), Refresh now, `snapshot_stale` alert, hatch #19 cached 30 s
  - [x] 1.6f A4a (built 2026-12-08 → 12-10, branch `admin-a4a`, NOT merged) — action framework (`admin_action_runs`, dry run → passkey step-up + typed name → execute, 10-min expiry, founder e-mails without PII, Actions history + run detail) + guided tenant purge (hatch #20 V292: release checks, backup to `ops_backup`, one-transaction delete, zero-row verify, trial-claim tombstone, 30-day backup cleanup)
  - [x] 1.6g A5b (built + merged b5754bd4 + deployed 2026-12-12, prod V294, rehearsal passed) — subscription actions on a merchant's behalf through the A4a framework: extend trial / undo last extension, next month free (monthly, EGP 0 complimentary period), downgrade at period end, cancel at period end / undo cancel (cancel_source admin), receipt copy, retry via Pay now; billing's own services only (`BillingOnBehalf`), admin actor on every ledger row; no refunds, no upgrades, exempt-from-panel deferred

## FR-2 Auth, Users & Permissions
- [x] 2.1 [M] Email+password login, JWT access (15m) + refresh, logout-everywhere
- [x] 2.2 [M] User CRUD by Owner/Manager; deactivate only, never delete [frontend Users screen Round 2]
- [x] 2.3 [M] Worker PIN switch at shared stations; attribution until switch / 15-min idle
- [x] 2.4 [M] No anonymous custody actions; PIN lockout after 5 fails + Manager notify
- [x] 2.5 [M] Server-side permission matrix (Owner / Manager / Worker) on every endpoint
- [ ] 2.5a [S] Per-tenant toggle: workers may receive inventory
- [x] 2.6 [M] Privileged-action audit log (users, integrations, adjustments, impersonation)

## FR-3 Shopify Integration (order source — always)
- [x] 3.1 [M] Connect via custom-app credentials + validation ([S] public OAuth app track — OAuth Day 1: install+callback+state+HMAC done; OAuth Day 2: resolve-or-create decision tree + Path-2 provisioning + timestamp freshness + state cleanup done; OAuth Day 4: magic-link bridge shipped — V16 magic_link_tokens + consume_magic_link DEFINER + EmailGateway + MagicLinkController + provision wiring; OAuth Phase 1 complete; Day 21: F1 fixed (V18 JobRunr Flyway migration) + F2 fixed (expiring tokens + ShopifyTokenProvider); Day 22: F1+F2 live-cleared on docker-compose — BackgroundJobServer+recurring job running, token_is_fresh=t; pending browser reinstall on real Shopify store)
- [x] 3.2 [M] Initial import: products/variants + 90-day orders, resumable, idempotent, progress UI [background job + status endpoint done Day 5]
- [x] 3.3 [M] Webhooks orders create/updated/cancelled + products create/update: HMAC, raw persist, async, idempotent [Day 18: raw-body HMAC, shopify_webhook_events, async processor, GDPR handlers, app/uninstalled, RegisterShopifyWebhooksJob]
- [x] 3.4 [M] 15-min reconciliation poll (missed webhook ≠ lost order) [Day 33: ShopifyReconcileJob, gap-filler only, owner-pool cross-tenant listing, EXISTS check before ingest]
- [x] 3.5 [M] Cancel pre-pack → auto-release pieces; cancel post-pack → exception + guided unpack [both paths + Shopify orders/cancelled webhook wired Day 14]
- [x] 3.6 [M] Line-item edits mid-pick → release affected allocations + exception with diff
- [ ] 3.7 [M] Confirmation tag rules (for gated mode)
- [ ] 3.8 [S] Fulfillment write-back with Bosta tracking (toggle, default ON)
- [ ] 3.9 [M] Variant deleted in Shopify → archived locally, pieces/history intact

## FR-4 Bosta Integration (shipment source)
- [ ] 4.1 [M] Connect by API key, validate, encrypt at rest, capture pickup locations
- [ ] 4.2 [M] Mode A: create delivery at packing (type 10, COD, mapped address, businessReference) → tracking + AWB
- [ ] 4.3 [M] City/zone/district mapping seeded from Bosta zoning sheets; fix-it dropdown; remembered rules
- [x] 4.4 [M] Mode B: poll-detect plugin-created deliveries, match by reference (phone+COD fallback fixed Day 23: COD flat scalar, ambiguity guard, partial unique index, reason codes, phone canonicalization), unlinked-shipments screen
- [ ] 4.5 [M] Per-tenant mode: A / B / Hybrid
- [ ] 4.6 [M] Delivery cancellation via API where state allows; else exception with instructions
- [x] 4.7 [M] Status sync: webhook (secret header, verify-by-fetch, no HMAC exists) + 15–30 min polling; (state, type)-keyed mapping; numberOfAttempts stored; trackingNumber as string; unknown codes → exception+alert [Day 6 — webhook→ledger wiring complete; polling not yet built]
- [x] 4.8 [M] Pickup creation (see FR-10) [Day 24: TRACED_MANAGED calls Bosta createPickup; BOSTA_MANAGED skips it; both generate manifest]
- [ ] 4.9 [M] All Bosta failures: retry w/ backoff → plain-language AR/EN exception, never raw errors

## FR-5 Catalog
- [x] 5.1 [M] Product/variant browse+search with per-status piece counts [Committed/Available columns added 2026-07-28: derived-on-read, no stored counter — see PROGRESS.md]
- [ ] 5.2 [M] Variant detail: piece list by status with last-event time
- [ ] 5.3 [S] Local (non-Shopify) products, excluded from sync
- [ ] 5.4 [C] Low-stock indicator per variant
- [x] 5.5 [M] `locations.is_fulfillment` flag scopes which location's stock counts toward the Shopify shadow inventory number (2026-07-28, V59) — backfilled for existing tenants, set on standalone-signup seed. Shopify-first gap (zero-location tenants) **closed 2026-07-29** by `ShopifyLocationProvisioningService` — see 5.6.
- [x] 5.6 [M] FR-17 v2 — Traced-owned Shopify location + increment-only live inventory sync (2026-07-29/30, V60–V61, local/Testcontainers build; not yet run against production). Parts A–D: (A) `ShopifyLocationProvisioningService.ensureTracedWarehouse()` creates/links the Shopify location "Traced Main Warehouse" (`fulfillsOnlineOrders=true`) for both onboarding paths, wired into `ShopifyImportJob`, non-fatal on failure; `LocationController.create()` gated to `is_fulfillment=true` only; junk-location report + guarded per-location cleanup (`GET/POST /api/v1/locations/shopify-junk-report`, `.../{id}/shopify-cleanup`) — nothing auto-deleted. (B) `ShopifyCatalogActivationService` bulk `inventoryActivate`s the catalog at the Traced GID. (C) `ShopifyInventoryReconcileService` — read-only reconcile report (`GET /reconcile`, still available standalone), plus a guarded positive-delta-only initial seed; any variant already non-zero in Shopify is skipped and flagged, never corrected. (D) `ShopifyInventoryService` flipped from shadow rows to live `inventoryAdjustQuantities`/`inventoryMoveQuantities` calls (never `inventorySetOnHandQuantities` — structurally absent from `ShopifyGateway`); three triggers only (receiving +N, return-restock +1, sellable-piece-damaged available→damaged move via `PieceAdjustService`). **KNOWN GAP (not handled, recorded per spec — do not silently fix):** destroying/losing a currently-sellable piece overstates Shopify's sellable stock; closing it needs an approved narrow decrement or move-to-unavailable, a separate decision. **Concurrency hardening (2026-07-30, V61):** Parts A/C/D's original SELECT-then-act guards had a race window under genuine concurrency (proven with dedicated concurrent tests, each verified to fail pre-fix/pass post-fix) — replaced with claim-before-call (INSERT ... ON CONFLICT ... DO UPDATE WHERE status='failed', Parts A/D) and a per-tenant `pg_advisory_xact_lock` held for the whole operation (Part C). V61 adds `UNIQUE(tenant_id) WHERE is_fulfillment=true`. The bare `@idempotent` directive (no key, decorative) was removed. **Connect flow is now fully automatic (2026-07-30)** — `ShopifyImportJob.run()` chains provisioning → catalog import → activation (B) → on_hand seed (C) as one flow on every connect/reconnect, no manual approval gate; `POST .../activate` and `POST .../reconcile/apply` remain available as manual re-trigger tools if an automatic attempt fails.

## FR-6 Receiving & Labeling
- [x] 6.1 [M] Receiving session: location, supplier, reference, note
- [x] 6.2 [M] Lines: variant × qty; lookup by SKU/title ([S] scan manufacturer UPC); editable until finalize
- [x] 6.3 [M] Finalize → ULID piece per unit, status Available, received event; 1,000 pieces ≤ 10s; each piece gets a sequential short code (P000001...) at 0.333mm/module [FR-19 complete]
- [x] 6.4 [M] Label PDF: Code 128 + short code (P000001) + SKU + 24-char variant name; 40×25/50×25; Arabic fonts; 203dpi thermal via OS print [FR-19: short code replaces 26-char ULID, 1.75× GS1 minimum module width]
- [x] 6.5 [M] Reprint any label/session anytime (logged); per-variant "Print Barcodes (N)" button in finalized sessions [FR-20 complete]
- [ ] 6.6 [M] Speed budget: 200-piece session ≤ 60s of system interaction
- [ ] 6.7 [S] Void surplus / append pieces while session untouched (reason: receiving_correction)
- [x] 6.8 [M] Barcodes live at finalize — no activation step

## FR-7 Orders & Confirmation
- [x] 7.1 [M] Pipeline list + filters (incl. Self-Pickup Pending); search by number/name/phone/tracking [2026-08-16: added `GET /orders/summary` — 5-tile all-time calm row (Total/Processing/With courier/Delivered/Returned) above the filter bar, bucketed server-side via the same `OrderStatusDeriver.derive()` `funnel()` already uses (no client-side scraping, no second derivation path); see PROGRESS.md "Orders — status-split diagnosis + all-time summary tile row"]
- [x] 7.2 [M] Order detail: customer, lines, COD, status timeline, allocated pieces, shipment, audit [2026-08-05: FR-7/FR-11 A1–A2 — single derived `<OrderStatus>` headline (`OrderStatusDeriver`) replaces the old independent pipeline STATUS pill + shipment SHIPMENT pill; shipment card is facts-only now. 2026-08-05 (same day): A3 cancelled-conflict flag (`conflictKey`, health chips suppressed on cancelled orders) + A4 collapsed forward-leg timeline (consecutive-identical-state folding, exception/terminal rows never folded) — see docs/order-status-redesign-build-spec.md. 2026-08-05 (later same day): A3.1 reversed and built — return-leg ShipmentCard now shows a leg-scoped badge (`OrderStatusDeriver.deriveLegStatus()`, no order-level precedence), since CRP return-leg shipments are real production code, not a hypothetical. Still open: Part B (no exception for the conflict chip to link to yet); a dedicated return-leg timeline (A4 kept it on raw/ungrouped history). 2026-08-16: Orders list + detail restyled to `design/Traced Orders Flow v2.dc.html` (Design System v1.0, frontend-only) — added a read-only 5-step status stepper (Created→Packed→With courier→In transit→Delivered) on the detail page, suppressed for cancelled/not-traced/off-ladder statuses and the one delivery_failed+exception edge case with no reliable rank signal; see PROGRESS.md "Orders screen restyle" for the full mapping, the 5 cuts (row-expansion, 6-tile metric row, Amount payment sub-line, "Synced Xm ago", "Out for delivery" step — none had an honest frontend-only data source), and the tripwire test methodology. 2026-08-16: a follow-up status-split request (should `label_created` outrank `packed`, or vice versa?) was diagnosed but NOT built — `label_created` and `packed` turned out to be two independently-arriving signals, not a fixed sequence (Mode-B webhook auto-match can set `label_created` before Traced ever packs the order); needs an explicit design decision before `OrderStatusDeriver`/the stepper mapping is touched again — see PROGRESS.md "Orders — status-split diagnosis" for the full finding. 2026-08-16, later same day: **Slice 1 built** — a shipment record existing is not proof packing happened; added purely-additive `OrderStatusDeriver.DerivedOrderStatus.packedConfirmed` (no `PROGRESS_RANK` reorder, no migration), fixing the phantom "Packed ✓" checkmark on the detail stepper and the merchant-facing "With courier"/Courier miscount in `funnel()`/`summary()`; see PROGRESS.md "Orders — Slice 1: phantom-packed fix" for the design, the monotonicity proof, and the deploy-boundary note]
- [ ] 7.3 [M] Confirmation modes: Auto-flow (default — straight to Ready to Pick after gates) / Gated (button or tag); prepaid auto-confirm toggle
- [x] 7.4 [M] Hold/unhold with reason; held orders leave queues
- [x] 7.5 [M] COD prominent, editable until packing (logged); ≤ 30,000 EGP validation; frozen after AWB
- [ ] 7.6 [S] Bulk actions: confirm, hold, batch
- [ ] 7.7 [M] No partials: ship complete or flag `short` with missing variant/qty
- [~] 7.8 [M] Entry gates: (a) ✅ blocked-customer phone check (normalized 010/+20/0020) → hold w/ release-or-cancel; (b) address mappability at entry → Address Review w/ remembered fix [deferred: FR-4.3/Mode-A]; (c) Bosta consignee rejection → same exception + offer blocklist add (source bosta_rejected) [deferred: TODO in BostaAwbService]
- [x] 7.9 [M] Blocklist management: add/remove w/ reason+source, logged, ≤50ms lookup ([S] CSV import)

## FR-8 Picking
- [x] 8.1 [M] Pick queue oldest-first; open = lock to worker; Manager can release
- [x] 8.1a [M] Queue gated by Bosta send-state: orders sent to Bosta without being picked in Traced (merchant fulfilled directly via Bosta app) drop from the queue and show a "Not Traced" badge on the Orders list; one-time backfill for pre-existing stuck orders [V57: FulfillService.getQueue() LATERAL join on latest forward shipment; NotTracedTagger shared predicate called from BostaWebhookJob.process() and ShipmentLinkService.manualLink(); tightened 2026-07-28 — orders with NO forward shipment at all are now also excluded unless is_self_pickup=true (previously any no-shipment order stayed in queue regardless of self-pickup)]
- [x] 8.2 [M] Pick screen per line; scan validated ≤300ms; full-screen green/red + audio
- [x] 8.3 [M] Rejection codes: PIECE_NOT_FOUND / WRONG_VARIANT / ALREADY_RESERVED / WRONG_STATUS / DUPLICATE_SCAN (cross-tenant = NOT_FOUND)
- [x] 8.4 [M] Scan atomically: Available→Reserved + allocation + event; concurrent double-scan → exactly one winner
- [x] 8.5 [M] Un-scan releases mis-pick
- [x] 8.6 [M] Picking completes only when all lines fully scanned
- [x] 8.7 [M] Gather list: consolidated variants×totals for selected wave, live decrement, printable [S]
- [ ] 8.7a [M] Wave locking (no double-gathering); Manager release
- [x] 8.7b [M] Shortage shown on gather list before walking shelves
- [ ] 8.7c [C] FIFO piece suggestion (no bins until Phase 2)
- [x] 8.8 [M] Warehouse places S1 — zones / racks / shelves / boxes per location, departure trigger, Settings › Places (visual setup, bulk / quick add), Q-code stickers; capability `places_enabled` (V189–V191; merged to main 2026-10-28, not deployed)
- [x] 8.9 [M] Warehouse places S2 — Put away: recordPlaceChange, place stickers in scans (Q / ض), put-away sessions, waiting list + suggestions, Lookup place + Move, sidebar / WorkerHome (V195, built as V193; merged to main 2026-10-30, not deployed)
- [x] 8.10 [M] Warehouse places S3 — Pick & Pack places, display only: per-order / per-variant / per-orders place endpoints (one query), natural walking order, gather list split per place + zones (screen + A6 print), place chips on the pack screen (queue + waybill), printed-but-not-packed place column (no migration; merged to main 2026-10-30 as 645d99e, not deployed)
- [x] 8.11 [M] Warehouse places S4 — put-away lists after receiving (receipt + Tag stock), returns (restocked) and transfers (returned good): list per flow grouped by zone in walking order with S2 suggestions (screen + A4 / A6 print), scoped put-away sessions (progress, extra, resume, idle close), transfer send-out collect list (V197; merged to main 3ee252a, deployed 2026-10-31)
- [x] 8.12 [M] Warehouse places S5 — one-place count (own tables, Finish applies moves / No place yet, never a write-off), place stickers in the full stock take, Inventory place filter, Where is it, Move a box by scanning (V198; merged to main 1cbc5207, not deployed)
- [x] 8.13 [M] Places rollout — merchant switch "Use places in this store" (Settings › Places, every store, owner / manager, audited; off ends open put-away sessions / place counts, keeps every place) + dormant until a location has a shelf or box (no migration; merged 159d8803)
- [x] 8.14 [M] Place sticker sizes — 50×25 mm / A6 (one per page or 4 per A4 with cut marks) / A4 place stickers for every kind (zones and racks too), red DAMAGED band, EN + AR; "Print stickers" dialog with a size per kind, remembered per tenant, bulk prints start with zones / racks unticked (remembered tick per kind); "Put away" shown as "Place on shelves" (V199; merged from `feat/place-sticker-sizes`)
- [ ] 8.8 [M] No typed barcodes; Manager-only manual entry, flagged in event

## FR-9 Packing, AWB & Cancellation
- [x] 9.1 [M] Single-step (pick+pack one flow, toggle default ON) or split stations
- [ ] 9.2 [M] Pack re-scan: scanned set ≡ allocated set, blocking mismatch error
- [x] 9.3 [M] Confirm → Mode B prompt AWB scan (Mode A delivery creation deferred post-launch); COD cap pre-validated
- [x] 9.4 [M] Pieces Reserved→Packed + events; allocations packed
- [x] 9.5 [M] AWB auto-print; fetch failure → Packed + missing-AWB exception + retry (never silent loss) [Day 24: mass-awb endpoint, printable-state filter, missing-AWB exception wired to ExceptionService]
- [x] 9.6 [M] AWB verification scan binds piece↔order↔tracking; mismatch rejected loudly — mandatory, no toggle: "Skip — link later" removed entirely; Complete is hidden until the order is linked AND its waybill has been printed, and the post-Complete verify-scan can no longer be bypassed [Fulfill.tsx: pre-Complete inline scan-to-link for unlinked orders, existing Print Waybill button gates Complete when already pre-matched, AwbLinkDialog skip button removed]
- [x] 9.7 [M] After verification → Awaiting Pickup
- [x] 9.8 [M] Guided unpack (cancel post-pack): cancel_requested_at set → worker unpack per piece (unpacked event, PACKED→AVAILABLE) → all clear → order Cancelled; no partial completion
- [x] 9.8a [M] Unpack a packed order to repack it (customer edited the order before pickup): packed list in both modes, owner/manager unpack with reason + guards, back to pickable, same waybill repacks [unpack-order S1–S4, 2026-10-31, branch feat/unpack-order, not merged]
- [x] 9.8b [M] Cancelled / deleted-waybill packed orders: never handed over at pickup, listed on "Packed, not picked up" with a badge, whole-order Unpack ends cancelled, Needs attention + Fulfill search by order number / waybill [ClickUp 123ru7v3m7g S0–S5 + cancel-pending follow-ups, 2026-11-30, merged to main 1e2b1d51, deployed 2026-11-30]
- [x] 9.9 [M] Pre-handover cancel: pre-pack → auto-release pieces (unreserved events, allocations released, order Cancelled); post-pack → guided unpack exception
- [x] 9.10 [M] Self-pickup handover: handover event (packed→delivered), customer_pickup attributed to worker, metadata={"self_pickup":true} → order Delivered
- [x] 9.11 [M] Cancellation removes shipment from created pickup; manifest/COD total corrects [Day 26: removeFromPickupManifest() idempotent, hooked into cancelOrder/unpackPiece/handleOrderCancelled; COD derived live (V22 drops stored column)]
- [x] 9.12 [M] Courier already collected (with_courier/awaiting_pickup/returning) → 409 cancellation blocked
- [ ] 9.13 [S] Self-pickup no-show (7d) → exception: re-ship fresh AWB or cancel

## FR-10 Pickup
- [x] 10.1 [M] Batch pickup creation: select Awaiting Pickup orders, date, location → Bosta pickup [Day 24: BOSTA_MANAGED + TRACED_MANAGED, date validation, already-exists handling]
- [x] 10.2 [M] Printable manifest: order/AWB/COD per parcel + batch COD total [Day 24: manifest generated for both modes; Day 26: COD total derived live, no stored column]
- [~] 10.3 [M] State 21 (picked up from business) → With Courier + handed_to_courier event; manual fallback (attributed) [V47 FR-16 Phase 1: scan-session close is the attributed manual fallback → with_courier + handed_to_courier event; Bosta state-21 webhook path is Phase 2] [fix: PickupSessionService.scan() now normalizes the scanned AWB via TrackingNumberNormalizer before matching shipments.tracking_number — same hub-prefix mismatch bug as 3390752, second of two known-unnormalized paths, now closed]
- [ ] 10.4 [S] Skipped parcels (no collection by EOD+1) → exception

## FR-11 Shipment Lifecycle
- [x] 11.1 [M] (state code, order type)-keyed mapping per verified table (§8.3) → order/piece/event updates [Day 6 complete]
- [x] 11.2 [M] Terminal handling: 45→Delivered; 100→Lost+exception; 46→Return Pending + order Returned [webhook path done Day 6; exception alerts not yet built] [2026-08-05: FR-11 A1–A2 — `OrderStatusDeriver` progress_rank ladder + terminal-gated health chips are now the single source of truth for list AND detail display, correcting the "latest-Bosta-state-wins" regression bug (e.g. a re-emitted early state after 3 failed attempts no longer overwrites "Delivery failed")]
- [x] 11.3 [M] Attempts counter from numberOfAttempts; ≥2 fails → exception (configurable) [Day 33: high_attempts MEDIUM detector, number_of_attempts already stored from webhook]
- [ ] 11.4 [M] No end-customer notifications (merchant-facing only)
- [x] 11.5 [M] Stuck detector: no provider update 5d (configurable) → exception

## FR-12 Returns
- [x] 12.1 [M] Intake scan: piece → Return Pending Inspection at scan location + return_received event [fix: waybill-session open (ReturnSessionService.createSession) now normalizes the scanned AWB via TrackingNumberNormalizer before matching shipments.tracking_number — prod bug, hub-prefixed physical label never matched the bare-digit stored value, silent 404]
- [x] 12.2 [M] Unexpected return (shipment not in returning state) → intake proceeds + flag [2026-10-19 `returns-expected-back`: a forward leg with returning/returned history counts as expected back (ShipmentLinkService.isExpectedBack); workers grade restock/damaged, mismatch stays manager]
- [x] 12.3 [M] Resolution: Restock (→Available) or Damaged (terminal, reason; [S] photo) [fix V58: restock() left the piece's old allocation row 'packed' — ReturnService.restock() now releases it (status='released', matching FulfillService/PieceAdjustService's existing value), so a restocked piece can be re-allocated to a new order instead of hitting ALREADY_RESERVED forever; V58 backfill releases the 6 already-stuck prod pieces; getSessionPieces widened to match]
- [x] 12.4 [M] Never-received report: RTO'd pieces not intaken in 3d, by exact ID — prominent
- [x] 12.5 [M] Restocked piece keeps identity + one continuous timeline; label reprint if peeled [fix: ReturnSessionService.getSessionPieces() status filter widened to include return_pending_inspection/available/damaged — prod bug, sessions always showed "no pieces allocated" since the filter never matched the status pieces are actually in by the time a session is opened; zero test coverage on this method before this fix]
- [ ] 12.6 [C] Customer-initiated returns/exchange workflow — out of MVP (Bosta EXCHANGE/CRP type mapping per §7 Q6 if pilots use it)

## FR-13 Adjustments
- [x] 13.1 [M] Manager/Owner: piece → Lost/Damaged/Destroyed with fixed reason list + adjusted event [Day 34: PieceAdjustService.adjustPiece(), reason enum 6 values, note required for other, adjusted event+audit, phraseKey]
- [x] 13.2 [M] Reserved/Packed pieces guarded: must release from order first [Day 34: PieceCommittedException 409 with orderId+orderNumber; releaseForAdjust reuses unscan/unpackPiece paths; two explicit steps]
- [x] 13.3 [M] Reverse ("found it"): Lost→Available with reason; history never rewritten [Day 34: same /adjust endpoint toStatus=available; terminal 409; append-only events confirmed in adj6 test]
- [x] 13.4 [S] Bulk adjustment by scan session — subsumed by FR-21 stock-take (see below)
- [x] 13.5 [M] Void: receiving-overcount/duplicate-entry correction, terminal (available:voided only), NOT a loss — excluded from all three loss-reporting sites by construction (new enum value, literal status='lost' filters never match it), not a filter added after the fact [2026-08-23: PieceAdjustService.voidPiece(); Shopify decrement conditional on the piece's originating receiving increment having actually applied, skipped+audited otherwise; see PROGRESS.md FR-13.x entry]
- [x] 13.6 [M] On Hold: reversible QC/quarantine — enter (-1 Shopify decrement) / exit (+1 via the existing increment path) / escalate to Lost·Damaged·Destroyed with NO second Shopify call (piece already left the sellable pool at hold-enter) [2026-08-23: PieceAdjustService.hold()/unhold(); InventoryLedger.ALLOWED gained available:on_hold + on_hold:{available,damaged,lost,destroyed}]
- [x] 13.7 [M] Lookup adjustments sync to Shopify — lost/destroyed −1 (sixth named decrement `pushPieceWriteOff`), Found it / hold exit / Back to good +1 or reverse move only when the departure reached Shopify; claim-before-call, transfer-push classification, sweep, skips recorded [2026-10-10: piece sync, V161, branch `feat/lookup-adjust-shopify`; see PROGRESS.md]
- [x] 13.7 [M] Failed void/hold Shopify decrement surfaced, not silent: new 'void_hold_sync_failed' CRITICAL exception detector (excludes the correct 'skipped' outcome) + existing resolve() flow + manual one-shot repush [2026-08-23: ExceptionService.detectVoidHoldSyncFailed(), ShopifyInventoryService.repushFailedVoidOrHold(), POST /exceptions/void-hold-sync/repush; full auto-repush parity with stock-take's failed_ambiguous tail deliberately deferred]

## FR-14 Piece Lookup (showcase)
- [x] 14.1 [M] Global scan/type lookup → piece page ≤ 1s [2026-08-23: added order-number resolution — '#1042'/bare digits/full Shopify order name — LookupController falls back to LookupService.lookupOrder() only after an unambiguous piece/tracking match fails, zero regression on existing AWB lookups; opens the SAME OrderDrawer the Orders list uses (GET /orders/{id}), not a parallel order-detail fetch]
- [x] 14.2 [M] Piece page: variant, status, location, order/shipment links, receiving origin, full timeline [2026-08-23: added Condition field, backed by new pieces.condition column (V81), set wherever a piece becomes damaged via either disposition path]
- [x] 14.3 [M] Timeline human-phrased, newest-first, viewer's language
- [x] 14.4 [M] AWB barcode in lookup → shipment/order page with its pieces
- [x] 14.5 [M] Bidirectional navigation order↔piece↔shipment
- [ ] 14.6 [S] Timeline PDF export (dispute evidence)
- [x] 14.7 [M] Reprint label from Lookup — the piece's existing short code, owner/manager, allow-list available/on_hold/damaged/return_pending_inspection/reserved, audited as piece_events 'label_reprinted' [2026-10-13, branch `lookup-reprint-label`; see PROGRESS.md]

## FR-15 Dashboards & Exceptions
- [x] 15.1 [M] Inventory counts by status with drill-down [summary endpoint + Overview tiles + Inventory drill-down page Day 32]
- [ ] 15.2 [M] Fulfillment board with age colors (>24h amber, >48h red)
- [x] 15.3 [M] Exceptions center, one prioritized list w/ resolving actions: lost · never-received · unexpected return · failed attempts · stuck (5-day default, per-tenant) · Bosta state 103 limbo · NDR 26–30 evidence · short (signal missing — FR-7.7 deferred) · blocked customer · address review · pending unpack · self-pickup no-show · missing AWB · unlinked Mode-B · shopify_cancel_vs_inflight (Day 25) · Shopify edit conflict · cancelled_live_shipment + cancelled_but_delivered (2026-08-05, Part B of the order-status redesign — self-resolving, scoped to latest forward shipment; see docs/order-status-redesign-build-spec.md); archived w/ resolver
- [ ] 15.4 [S] Owner daily digest (email; WhatsApp [C])
- [ ] 15.5 [C] CSV exports

## FR-16 Localization & Scan UX
- [~] 16.1 [M] Full AR/EN, RTL-correct everywhere incl. labels + manifests (dir flip fixed; Fulfill worker strings done; Receiving placeholders/status badge deferred)
- [~] 16.2 [M] Worker screens one-handed on 5–6.5" Android; auto-focused scan field [V47: pickup scan screen has always-focused input, Enter capture, arm's-length feedback banner; one-handed Android sizing not validated]
- [ ] 16.3 [M] Distinct success/failure audio
- [ ] 16.4 [M] EGP everywhere ([C] Arabic-Indic numerals per user)

## FR-21 Stock Taking
- [x] 21.1 [M] Blind whole-tenant/variant-subset count session; snapshot full piece population (every status) at open [Step 2: `StockTakeService.openSession()`]
- [x] 21.2 [M] Blind idempotent scan, same-tenant only, cross-tenant/unknown barcode never leaks existence [Step 3: `StockTakeService.scan()`]
- [x] 21.3 [M] Disposition report: buckets (on-shelf counted/uncounted, committed, with-courier/delivered, returns bench, damaged, previously written off, unexpected finds) + per-variant rollup + coverage% [Step 4: `StockTakeReconciliationService.reconciliation()`]
- [x] 21.4 [M] Resolutions: found-it (no piece_event), lost on free stock (gated on complete_count, drift-guarded), lost on committed stock (routes through FR-13.2 release guard, no one-tap write-off), condition correction available→damaged [Step 4: `resolve()`; `damaged→available` explicitly out of scope, see PROGRESS.md]
- [x] 21.5 [M] Finalize: live Shopify write-off decrement via dedicated method (never `adjustInventoryQuantities`, never `inventorySetOnHandQuantities`), non-idempotent retry rule (definitive failure auto-retries, ambiguous ack does not) [Step 5: `StockTakeReconciliationService.finalizeSession()` + `StockTakeShopifyPushJob`, CLAUDE.md §7 amended]
- [x] 21.6 [M] Frontend `StockTake.tsx` + AR/EN i18n [Step 6: list/create, blind scan, review/reconciliation, sync-status screens + `useScanner`/`ScanShell` extraction + `GET /sessions`, `GET /sessions/{id}`, `DELETE /sessions/{id}/scan/{pieceId}`, sync mark-resolved/repush]
- [x] 21.7 [M] Returns-pattern restyle — landing analytics band (`GET /stock-takes/summary`), 5-bucket blind-scan feedback, gated finalize checkbox, Abandon-count wiring, close-summary card [see PROGRESS.md "Stock-take restyle"]

Built 2026-08-02 per `docs/fr-21-stock-taking-build-spec.md`, Steps 0.5–5, per-step commits; local/Testcontainers only, not run against production or a real Shopify store. Restyled 2026-08-17 to the Returns session pattern — appearance-only for the write-off engine itself (`resolveLost()`/`finalizeSession()`/`pushStockTakeWriteOff()` untouched); still local/Testcontainers only, no live Shopify store run yet.

## FR-22 Transfers
- [x] 22.1 [M] Schema: `transfers` / `transfer_lines` / `transfer_pieces`, RLS in-migration, `transfer_pieces_one_active` partial-unique concurrency referee [V64]
- [x] 22.2 [M] Status machine: `out_on_transfer` (active) + `sold` (terminal) enum values + `InventoryLedger.ALLOWED` transitions (gate G1, approved by Marawan) [V65]
- [x] 22.3 [M] `createTransfer` + `scanOut` + send-out race test [claim-before-transition, not transition-as-race-guard — see PROGRESS.md; deviates from "mirror FulfillService.scan() exactly" for a documented Spring transactional reason]
- [x] 22.4 [M] Reconcile: `beginReconcile` + `reconcileScanBack` + `classifyShortfall` (FIFO by `transfer_pieces.created_at`, V66) + `closeTransfer` (moved up from 22.5 — see below) + balance enforcement
- [x] 22.5 [M] `reprintOutstandingLabels` — `TransferController` (`POST /api/v1/transfers/{id}/reprint-outstanding`, `OWNER`/`MANAGER`) created for this one endpoint only
- [x] 22.6 [M] `createTransfer`/`scanOut`/`listOpen`/`getTransfer`/reconcile* endpoints + role gates (send-out `isAuthenticated()`, reconcile/close `OWNER`/`MANAGER`) + i18n (`TransferException` + `ApiExceptionHandler`) + `LookupService` phraseKeys + `RlsCoverageTest` entries
- [x] 22.7 [M] Inventory-summary "Out on transfer / At vendor" bucket (Group A) + `sold` windowed bucket (Group B) + pick/gather/on-hand/summary exclusion tests
- [x] 22.7a [M] Inventory location selector: a non-main location shows every piece there (available + out_on_transfer + transferred_out) as "At location", available "—"; drawer too; main warehouse unchanged (2026-10-08)
- [x] 22.9a [M] Transfers sync with Shopify (V157): per-location "While stock is here" (remove/leave), main-warehouse −N at send via pushTransferOut (5th named decrement, claim-before-call, ambiguous never re-sent), +1 on return when the departure left Shopify's count; repair script (dry-run: 0 claims)
- [x] 22.8 [M] Mode B guard (Bosta webhook + manual link on `out_on_transfer` piece → no-op, no crash) + test
- [x] 22.9 [M] Frontend: create/send-out scan screen, consignment list, reconcile screen (Manager/Owner), relabel-print action; RTL, ar+en

Built against `docs/transfers-build-spec.md` (renumbered from a provisional FR-21 — FR-21 is Stock Taking, already built). `closeTransfer` landed in 22.4 rather than 22.5 per explicit build-order request — 22.5 became `reprintOutstandingLabels` only. 22.6 completes `TransferController`'s HTTP surface: the "command" family (create/begin-reconcile/classify/close) throws `TransferException` mapped to `{code, message_en, message_ar}` by the single handler added in FR-22.3 (not a second one); the "scan" family (scan-out/scan-back) instead returns `ScanOutResult`/`ScanBackResult` directly as 200 JSON, mirroring `FulfillController`'s `/scan` (Invariant 7 — same shape, frontend translates by `code`). `listOpen`/`getTransfer` registered in `RlsCoverageTest` COVERED with seeded tests. A follow-up commit closed a real cross-tenant leak in `createTransfer()` (FK checks bypass RLS) and made the scan family bilingual too (was English-only, unlike `TransferException`). 22.7 found (not fixed — flagged in PROGRESS.md) that `CatalogController`'s `ALL_STATUSES`/`pieceCounts` breakdown predates FR-22 and silently drops `out_on_transfer`/`sold` pieces from its "total" tally — the `on_hand`/`available` formula itself is unaffected (separate, explicit predicate), only the raw per-status breakdown undercounts; fixed in its own follow-up commit. 22.8: no new guard code — mirrors the self-pickup precedent exactly (confirmed by grep: neither BostaWebhookJob nor ShipmentLinkService has any explicit self-pickup or transfer check). BostaWebhookJob relies on `InventoryLedger.ALLOWED` (no `out_on_transfer:*` entry for any Bosta target → `IllegalTransitionException`, caught, logged, webhook still marked 'processed'); `ShipmentLinkService.transitionPackedPieces()` pre-filters `p.status = 'packed'` in SQL, an even earlier guard. Correction to the spec wording: neither path currently writes to a distinguishable "exceptions list" for this case — it's `log.warn` only, exactly matching self-pickup's own existing treatment; not a silent drop or a stacktrace, but not a literal exceptions-center row either.

## FR-23 Overview Dashboard
- [x] 23.1 [M] Live per-status piece totals (`GET /inventory/status-totals`, pure per-status GROUP BY, distinct from the 30-day-windowed Group B) + low-stock/inventory-value (`GET /inventory/valuation`, kept off the hot per-status endpoint on purpose)
- [x] 23.2 [M] `/returns/pending` → `{items, total}` (was a bare paginated list with no total — awaiting-inspection tile reads `.total`, never page length)
- [x] 23.3 [M] Fulfillment funnel — today (`GET /orders/funnel`), server-side via `OrderStatusDeriver.derive()` on the same raw rows `list()` already fetches; no client-side re-derivation [2026-08-16: Courier-bucket miscount fixed — a `label_created`/`awaiting_courier` order with `packedConfirmed==false` (shipment exists, packing never happened) now routes to New/Picking by its own raw status instead of Courier; see PROGRESS.md "Orders — Slice 1: phantom-packed fix"]
- [x] 23.4 [M] Throughput — 30d received vs handed-to-courier (`GET /inventory/throughput`), from `piece_events` (`event_type='received'` / `to_status='with_courier'`), not `/orders/daily-counts`
- [x] 23.5 [M] Recent activity feed (`GET /activity/recent`) — finalized receiving (`receipts.kind='inbound'`) + finalized stock-take sessions only; pickups excluded (no actor column, see PROGRESS.md)
- [x] 23.6 [M] `/exceptions/count` severity split — backward-compatible `{count, critical, warning}` (4-tier severity collapsed to 2 buckets), shell nav badge unaffected
- [x] 23.7 [M] Onboarding: condensed 4-of-5-step dismissible card on Overview (`tenants.onboarding_dismissed_at`, `POST /onboarding/dismiss`) — hides on dismiss OR allDone, independent conditions; full 5-step checklist page unchanged
- [x] 23.8 [M] Fresh-tenant card — replaces the whole zone stack when total pieces = 0 and onboarding not all done
- [x] 23.9 [M] Frontend: full Overview rebuild — `MeContext`/`useMe()` (Layout sole provider), `MiniStat`, `SectionHeader` optional-note, per-zone independent loading/calm-empty/minimal-error, donut/funnel/severity/throughput/activity widgets, inventory-value "not set up" empty state (M=0 variants costed); old Group A/B tiles + orders line-chart removed from this screen (`OrdersChart` kept as a reusable component, unused elsewhere); AR+EN, RTL logical props
- [x] 23.10 [M] Migrations V70–V72: `variants.unit_cost`, `tenants.low_stock_threshold` (default 5), `tenants.onboarding_dismissed_at` — additive columns on already-RLS'd tables, no new policy needed

Built 2026-08-13 on branch `overview-rebuild`, single cutover, not yet merged to main/pilots. Mockup: `design/Traced Overview Dashboard.dc.html`. `RlsCoverageTest` COVERED with seeded tests for all 5 new GET endpoints (`inventory/status-totals`, `inventory/valuation`, `orders/funnel`, `inventory/throughput`, `activity/recent`); the pre-existing `returnsPending_returnsSeededPiece` test updated for the new `{items,total}` shape. Full backend suite green (995 tests). Frontend: `inventory.test.tsx` (5 tests, all against the now-removed Group A/B tiles) deleted as dead-code cleanup; `overview.test.tsx` rewritten, 12 tests, Layout-wrapped via `stubFetchWithShellDefaults` (now with an `overrides` param for `/me` and `/exceptions/count`). Verified live end-to-end (real Postgres + Spring Boot + browser) in EN/LTR and AR/RTL with both a long Latin name and a long Arabic name.

## FR-24 Returns — Session-Based Rebuild
- [x] 24.1 [M] Schema: `return_sessions` / `return_session_items` / `return_session_shipments`, RLS in-migration, `return_sessions_one_open_per_tenant` partial-unique claim-before-call [V73]
- [x] 24.2 [M] Scan resolution: piece barcode → legal (transition to `return_pending_inspection`, item `pending`) vs. illegal-state (ours, no transition, item `unexpected=true`, mismatch-only) vs. foreign (422, no row, no ledger write); AWB → transient expected-pieces list via `return_session_shipments`, never persisted until physically piece-scanned
- [x] 24.3 [M] Disposition: restock/damaged reuse `ReturnService.restock()`/`markDamaged()` unchanged (illegal-state rejection is free — those pieces never reach `return_pending_inspection`); mismatch never touches the ledger; damaged confirmed to fire **zero** Shopify calls (FR-17 v2 invariant — return-inspection damage was never sellable in Shopify)
- [x] 24.3a [M] Restock never writes a NULL location (defaults to the main warehouse, 409 NO_MAIN_WAREHOUSE otherwise); restock +1 keyed per restock; Shopify-refund double-count guard + `restocked_twice` alert (V151, 2026-10-08)
- [x] 24.3b [M] Scan returns: untracked order lines on a parcel with no request, one row per unit ("Arrived · sellable / damaged", Undo), partial returns handled, one Return To Receive per sellable unit; returned-to-sender forward legs get Bosta status/note + Mark parcel received (V154, 2026-10-08)
- [x] 24.4 [M] Close: blocked while any item `disposition='pending'`, 409 body names the exact blocking pieces; unblocked once every item is restocked/damaged/mismatch
- [x] 24.5 [M] Abandon (change B, approved 2026-08-14): soft-delete only (`status='abandoned'`), **no revert** — undispositioned pieces stay at `return_pending_inspection` and resurface as unassigned; no reverse `InventoryLedger.ALLOWED` pairs, no cancel event
- [x] 24.6 [M] Webhook coexistence: a scan of an already-`return_pending_inspection` piece adopts it (sibling-append `return_received` with the new session id, no second transition); unassigned-pending landing section defined by session relationship, not status alone (load-bearing query, every branch tested)
- [x] 24.7 [M] Reprint: new `POST /sessions/{id}/pieces/{pieceId}/reprint-label` — any piece status, reads stored barcode, never mints; old single-piece gated endpoint (`GET /pieces/{pieceId}/label`, return_pending_inspection/damaged only) left untouched as a separate surface, per the transfers-spec precedent of never widening it
- [x] 24.8 [M] Analytics: `GET /returns/analytics` — totals/restocked/damaged/mismatch/expected-not-scanned (wraps `neverReceived()` unchanged) + unassigned-pending count/list, derive-on-read
- [x] 24.9 [M] Receiving kind-filter retrofit (change A): `ReceivingService.requireOpen()`/`getSession()` now filter `kind='inbound'` (previously only `deleteSession()` did) — closes the shared-`receipts`-table gap from the other side; regression test proves a `kind='returns'` row is invisible to both
- [x] 24.10 [M] `ReturnController`/`ReturnService` trimmed: `GET /returns/pending` kept unchanged (Overview's Awaiting Inspection tile depends on it — semantically distinct from analytics' unassigned-pending count, not repointed); `listPending()`, `intakeScan()`, `GET /returns/intake`, `GET /returns/never-received`, per-piece `POST /returns/pieces/{id}/restock|damage` retired with the three-tab UI (no surviving callers, confirmed by grep)
- [x] 24.11 [M] New exception type `return_mismatch` added to `ExceptionService` (18th detector) — hardcoded bilingual EN/AR strings, matching the existing 17 types' precedent (the `exceptions.*` i18n gap is a tracked follow-up, not touched here)
- [x] 24.12 [M] Frontend: full `Returns.tsx` rebuild — route unwrapped at `/returns` (Fulfill's structure, not Receiving's — `<Layout>` applied internally around the landing view only), landing (analytics band, unassigned-pending callout, sessions table + pagination, already-open resume state) + full-screen immersive open-session scan loop (needs-decision/unexpected/illegal-mismatch-only/dispositioned/awaiting-scan/rejected-scan/close-blocked/close-summary), abandon confirm modal, AR+EN, RTL logical props

Built 2026-08-15 on branch `returns-rebuild`, single cutover, not yet merged. Mockup: `design/Traced Returns Flow v2.dc.html` (behavioral contract overrides the mockup wherever they differ — see `docs/fr-24-returns-session-rebuild-build-spec.md`). `MigrationSmokeTest` bumped 71→72 migrations / 29→32 `TENANT_SCOPED_TABLES`; `NotTracedBackfillTest` bumped 16→17. `RlsCoverageTest` COVERED updated (`/returns/sessions/{sessionId}`, `/returns/analytics` added; `/returns/never-received`, `/returns/sessions/{sessionId}/pieces` removed with the endpoints they tested; `returnsSessions`/new `returnsSessionDetail`/`returnsAnalytics` tests rewritten against the new tables). New dedicated RLS proof `ReturnSessionsRlsTest` (TransferRlsTest-style negative+positive-control pairs, all 3 tables). `Day12Test`/`ReturnSessionTest` adapted (old waybill-first cases rewritten or retired; `detectReturnInTransitStuck` detector cases kept unmodified). Full backend suite green (1014 tests, 0 failures/errors, 3 pre-existing skips). Frontend: `returns.test.tsx` fully rewritten (24 tests, was 11 against the retired three-tab UI); full suite at the established 3-pre-existing-failure baseline (`blocklist.test.tsx` fb7 + `overview.test.tsx` ov2/ov5 — matches every prior PROGRESS.md entry; a same-day `git stash` check had anomalously read 1, corrected the next day by re-running 3× against both the committed state and this branch's own head, identical 3-failure result both times, so the 1-reading was a flake, not a real baseline shift). Verified live end-to-end (real local Postgres via `docker-compose.yml`, not the Supabase-pointing `.env` — kept fully local/reversible per "no deploy"; Spring Boot + Vite dev + browser) in EN/LTR and AR/RTL with a long Latin name and a long Arabic name: landing populated/already-open/unassigned-callout, full scan→disposition→close cycle (legal/unexpected/both illegal-state sub-cases/AWB hub-prefix normalization/reprint-any-status), abandon→resurfaces-as-unassigned confirmed against the DB directly, close summary receipt. One live finding diagnosed as seed-data (bare-digit tracking-number storage vs. a test literal carrying a fake "QA-" prefix) confirming `TrackingNumberNormalizer` behaves correctly, not an app bug.

## Returns — scan-as-truth for return legs (Returns Portal Step 1)
- [x] RS.1 [M] Return-leg (CRP, `shipment_leg='return'`) courier states update the shipment row only — `applyMappedState()` skips piece transitions for return legs
- [x] RS.2 [M] V98: `shipments.return_intake_completed_at`, `tenants.return_unscanned_window_days`, evidence-based backfill
- [x] RS.3 [M] Return-session close stamps intake completion on the session's orders' return legs (abandon never does) — per leg since Step 4c-1 (only legs with scan evidence from that session)
- [x] RS.4 [M] `hasReturnLegAwaitingIntake()` gates DELIVERED-case intake acceptance; `return_kind` labels `exchange_match` > `crp_return` > `customer_after_delivery`
- [x] RS.5 [M] `listCrpReturns` reports `needs_inspection` for returned-but-unscanned legs
- [x] RS.6 [M] New HIGH exception `return_leg_unscanned` (silent on scan evidence), EN/AR, frontend label
- [ ] RS.7 [M] Follow-up: `manualLink()` creates a forward leg for a CRP — PARKED 2026-09-23 (production count 0; V43 index already 409s the common case)
- [x] RS.9 [M] Shared "return leg awaiting scan" definition; detector reuses it
- [x] RS.10 [M] `GET /api/v1/returns/awaiting-scan` (all roles incl. worker, no PII)
- [x] RS.11 [M] Returns landing "courier returns waiting to be scanned" callout (owner/manager/worker)
- [x] RS.12 [M] CRP AWB scan shows Bosta's itemsCount/description in the session view
- [x] RS.13 [M] Open-session header shows date + time when not opened today
- [x] RS.14 [M] Auto-close idle return sessions (idle > 12h, nothing pending, via close())
- [x] RS.15 [M] CRP customer address from `pickupAddress`, not merchant `dropOffAddress`
- [x] RS.16 [M] V99: correct existing orders polluted by a CRP merchant address (data-only, idempotent)
- [ ] RS.17 [S] Follow-up: two `orders.address` JSON shapes (V45/BostaController vs populateConsigneePiiFromRaw) — normalize only if a reader starts distinguishing missing key from null
- [x] RP.1 [M] Returns portal data model (V100): return_requests / return_request_items / portal_lookup_attempts, portal settings, non_returnable, shipments.delivered_at
- [x] RP.2 [M] Hatch #14 `resolve_tenant_by_portal_slug` built
- [x] RP.3 [M] Public `GET /api/v1/portal/{slug}/config` + `POST /api/v1/portal/{slug}/lookup` (generic failures, throttle, HMAC token, no PII)
- [x] RP.4 [M] nginx portal rate-limit zone
- [x] RP.5 [M] Portal request submission + merchant approval (Step 4b)
- [x] RP.6 [M] Portal settings (slug/enabled/auto-approve/window) + variant non-returnable flag (Step 4b)
- [x] RP.7 [M] Portal branding (V103: logo link on cdn.shopify.com, brand colour, policy text) in settings + public config (Step 4e-A)
- [x] RP.8 [M] Merchant UI: Exchanges & Refunds → Requests tab (list, drawer, approve/reject) (Step 4e-A)
- [x] RP.9 [M] Merchant UI: Settings → Returns portal (switches, link, window, auto-approve, non-returnable list, branding) (Step 4e-A)
- [x] RP.10 [M] Customer-facing portal UI on returns.tracedtech.com — portal.html entry, P1–P7 (Step 4e-B)
- [x] RP.12 [M] nginx: portal zone 30r/m burst 15 + JSON 429; returns port-80 block; returns port-443 block (separate commit, after certbot) (Step 4e-B)
- [x] RP.11 [M] Bosta pickup booking on approval — type 25 create, claim-before-call, no retry, read-back, sweeper (Step 4c-3)
- [x] RP.13 [M] More than one courier-return (CRP) leg per order — V104 forward-only active index; canonical per-leg scan-evidence rule (`ShipmentLinkService.returnLegScanEvidenceSql`) used by close() stamping, `resolveReturnLegIfComplete`, awaiting-scan / `return_leg_unscanned` (Step 4c-1)
- [x] RP.14 [S] Follow-up (4d): per-leg `listCrpReturns` pending_inspection_count and parcel-card scanned-item grouping for multi-leg orders (request-linked legs exact, Step 4d-2)
- [x] RP.15 [M] Bosta reference data: global `bosta_districts` (V105, app_user SELECT only) refreshed daily + on empty startup from `getAllDistricts` (no auth, owner connection) (Step 4c-2)
- [x] RP.16 [M] Return warehouse: `GET /tenant/bosta/return-locations` (tenant key, v2 read) + validated `returnLocationId` in portal settings + Settings "Returns go back to" select (Step 4c-2)
- [x] RP.17 [M] Per-tenant `tenants.portal_pickup_booking` replaces the global PICKUP_BOOKING constant (no UI switch yet) (Step 4c-2)
- [x] RP.18 [M] Portal pickup area: lookup `pickup` offer, required district on submit, snapshot on the request, P3 City + Area (EN/AR) (Step 4c-2)
- [x] RP.19 [M] Merchant drawer: pickup area from the snapshot + "Change area" (requested/approved, owner/manager) (Step 4c-2)
- [x] RP.20 [S] Settings switch for `portal_pickup_booking` (needs active Bosta + saved return location) (Step 4c-3)
- [x] RP.21 [M] `pickup_booking_problem` exception (HIGH) + drawer booking states/actions + Requests "Attention" badge (Step 4c-3)
- [ ] RP.22 [S] Follow-up: store the district's Arabic city name on the request snapshot (the AR drawer shows the English city)
- [ ] RP.23 [S] Follow-up: staging check of the v2 create against live Bosta (field names, cod 0 on type 25, rearrangement)
- [x] RP.24 [M] Reservation release: finished request items (done / not_coming) set `active = false` (V108 CHECK keeps them in step) — a restocked piece is returnable again on a later order (Step 4d-1)
- [x] RP.25 [M] Link return legs to requests: tracking-number link, sweeper race repair, hand-booked auto-match (exactly one candidate), `return_link_ambiguous` exception (MEDIUM), `POST /return-requests/{id}/link-leg`; one request per leg (partial UNIQUE) (Step 4d-1)
- [x] RP.26 [M] Intake attribution: approved-request pieces accepted outside the window, same-variant substitutes swap the binding, other variants noted (`unexpected_item_received`), `return_kind = request_return`, request ids in `return_received` metadata + `return_session_items.request_item_id` (Step 4d-1)
- [x] RP.27 [M] Canonical rule gains the request clause (`returnLegScanEvidenceSql`: a `return_received` carrying the leg's request id) — exact per-leg evidence (Step 4d-1)
- [x] RP.28 [M] Request lifecycle: received / refund_pending derived from items; `rest-not-coming`; `close` (no_refund / other); status `closed` (V107); `return_request_events` history for every transition; status pills EN/AR (Step 4d-1)
- [x] RP.29 [M] Recording refunds + `refunded` status + refund screens (Step 4d-2)
- [ ] RP.30 [S] Follow-up: Rule 2 can still count another leg's request-attributed scan as evidence for a leg with no request on the same order (the request clause only ADDS evidence)
- [x] RP.31 [M] Suggested refund amount (Shopify read → stored REST payload → catalog, approximate flag) (Step 4d-2)
- [x] RP.32 [M] `refund_pending_overdue` (HIGH) + `return_items_overdue` (MEDIUM) alerts, tenant windows (Step 4d-2)
- [x] RP.33 [M] Lifecycle screens R1–R6 EN/AR: refund form, refunds + history, partial arrival, close dialog, link-parcel dialog, list pills (Step 4d-2)
- [ ] RP.34 [S] Follow-up: settings UI for `refund_pending_window_days` / `return_arrival_window_days`
- [ ] RP.35 [S] Follow-up: detect a refund made in Shopify on the same order (orders/updated `refunds[]`) and flag the double-restock risk
- [x] RP.36 [M] P1 portal branding: uploaded logo (V159 `portal_assets`, BinaryAssetStore on bytea, ImagePipeline: JPEG/PNG/WebP sniff, pixel cap, EXIF orientation + strip, PNG ≤ 600 px with alpha), public `GET /portal/{slug}/logo` (ETag, CSP 'self'), portal font (5 self-hosted families, chosen one loaded only), Settings Branding section EN/AR, per-IP lookup throttle (branch `feat/portal-branding-p1`, not merged)
- [x] RP.37 [M] P3 portal item photos: per-line 1–3 photos (required switch, ON for new signups), token-bound public upload, claim on submit, merchant strip + lightbox, 1 h expiry, 90-day retention, GDPR redact/export (V162; branch `feat/portal-photos-p3`, not merged)
- [x] RP.38 [M] P2 portal refund method: Settings methods, portal step (EN/AR, validation), encrypted details (AAD), merchant drawer + refund-details endpoint, RefundForm method prefill, 30-day purge job, GDPR redact/export (V160; branch `feat/portal-refund-method-p2`, not merged)
- [ ] RP.39 [S] Follow-up: Arabic privacy policy (docs/legal) — the P2 refund-details section is English only
- [x] RP.40 [M] P4 portal returns for orders placed before the store connected: merchant_orders exclusion + guards + leak test (P4a, V163), stored portal orders through every returns path (P4b, V164), on-demand Shopify + Bosta lookup behind `PORTAL_PRECONNECT_LOOKUP_ENABLED` (P4c, V165), portal states too old / unavailable / busy countdown + BUSY independent of the phone (P4d)
- [ ] RP.41 [C] Later: store contact setting (WhatsApp / phone) for the portal's "Contact {store}" messages — today they're plain text; the only affordance is the return-policy link
- [x] EX.1 [M] Step 5a: Shopify decrement (`pushExchangeDispatch`, 4th named decrement) when an internal exchange replacement piece first leaves Traced custody — once per piece, both writers, V110
- [ ] EX.2 [S] Follow-up: merchant one-time correction of past exchange drift in Shopify (per-variant count from the 5a diagnosis SQL)
- [x] EX.3 [M] Step 5b: portal exchange requests (same product, another variant, same price) up to approval — X1–X4, X6, EN/AR, V111, no Bosta/Shopify writes
- [x] EX.4 [S] Settings switch for `portal_exchanges_enabled` (Step 5c)
- [x] EX.5 [M] Step 5c: approved exchange → one Bosta EXCHANGE trip (Mode B amendment #3) + replacement in Pick & Pack; request finishes 'exchanged'
- [x] EX.6 [S] Merchant "Change area" for exchanges offers and accepts only districts that are pickup- AND drop-off-available (Step 5c)
- [x] EX.7 [M] Defect replacement: portal "Replace with the same item" for damaged / wrong_item (V248 exchange_kind), never a price difference, fee only with "Charge fees on defect replacements", labels / Bosta / Shopify wording / analytics apart (S0–S4)
- [x] EX.8 [S] Q5: an exchange with an unknown paid price charges no difference; quote + drawer say so
- [x] EX.9 [L] Returns → Shopify R4: Traced exchanges held in Shopify from submit (exchange line + appliedDiscount, move to Main, hold), fulfilled with tracking at dispatch (11th named stock write, Step 5a skipped), undone on every end; auto-release setting; merge / add item; Lookup; drawer steps + warnings EN/AR (V291, branch r4-shopify-exchange — not merged)
- [ ] EX.9 [S] Defect replacement S5: returned piece grading (damaged → Damaged primary, Restock confirm) + courier-swap warning
- [x] UT.1 [M] Step 6a: portal returns/exchanges for untracked order lines — unit-bound request items (V114), per-item Arrived (drawer + session) with undo, request_item_to_receive, canonical rule clause (backend)
- [x] UT.2 [M] Step 6b: screens — portal untracked lines, Arrived buttons on parcel cards and the drawer; drawer-arrival leg intake (V115)
- [x] RP.22 [M] Portal: customer chooses the delivery address or a different pickup address (V117) — districts endpoint, custom address in both booking types, drawer display, GDPR redaction
- [x] RC.2 [M] Returns & exchanges Step 2: the new page on the case endpoints (tiles, tabs, type, search, grouping, Show more, drawers, deep link), renames ("Returns & exchanges", "Scan returns"), old page removed
- [x] RC.1 [M] Returns & exchanges Step 1 (backend): ReturnCaseRules shared by the alerts and the case list; GET /returns-exchanges + /counts (A/B/C cases, de-dup, stages, tiles, search, keyset paging)
- [x] RS.18 [M] Return session parcel cards (per scanned AWB), feedback strip, footer summary
- [x] RS.19 [M] Untracked courier return: mark received / undo (no stock change), V101 intake outcome + actor
- [x] RS.20 [M] `return_to_receive` exception (MEDIUM) + E&R "Received · not tracked"
- [x] RS.21 [M] Count strings use the `_one`/`_other` plural convention (EN), AR per exchangesRefunds pattern
- [ ] RS.8 [M] Follow-up: identify (do not auto-fix) the pre-V98 piece stranded at `return_pending_inspection` by a CRP state-46 `courier_update`

Built 2026-09-23 on branch `feature/returns-scan-as-truth`, not merged, not deployed. Local/Testcontainers only. `MigrationSmokeTest` 96→97, `NotTracedBackfillTest` 41→42. Backend 1373 run, only the 3 known failures; frontend 316/316.

## NFR (verifiable bars)
- [ ] N1 Scan validation p95 ≤ 300ms · piece page ≤ 1s · 1k receive ≤ 10s · 500-label PDF ≤ 15s · lists ≤ 1.5s @100k pieces · import 5k products+10k orders ≤ 30min
- [ ] N2 **[x] Event+state in one ACID tx (zero custody loss)** · **[x] ledger INSERT-only at DB grants** · **[x] webhooks raw-persisted, replayable, idempotent (Bosta Day 5)** · graceful integration outages · 99.5% availability · daily backups + PITR + tested restore
- [ ] N3 **[x] RLS tenant isolation w/ automated cross-tenant test** · credentials encrypted, never logged · signature/secret-verified webhooks · **[x] argon2/bcrypt + lockouts** · worker PII minimization · Egypt PDPL posture · logged impersonation
- [ ] N4 Chrome/Safari Android 10+/iOS 15+ · PWA installable · HID keyboard-wedge scanners + camera fallback · 203dpi thermal via OS dialog · 40×25/50×25 stock
- [ ] N5 Sentry + structured logs w/ correlation IDs · dead-letter retry UI · per-tenant feature flags · resettable demo tenant
- [ ] N6 **[x] Tests: state machine** · **[x] scan race** · **[x] webhook idempotency (Bosta Day 5)** · **[x] RLS** · **[x] Bosta mapping (Day 5)** · staging wired to Shopify dev store + Bosta staging
- [ ] OPS Bosta IP whitelisting ticket (static IP) · staging access (stg-app.bosta.co)
- [x] N3a Proxy trust: nginx overwrites client identity headers on every app location, default servers drop unknown hosts (444 / TLS reject), Spring `forward-headers-strategy: native` with explicit internal proxies, Cloudflare real_ip removed
- [x] N3b ShopifyEntryDiagFilter redacts id_token/hmac/session/code/state/signature and Authorization/Cookie (filter itself: remove after App Store approval)
- [x] N3c GDPR build A (V143): admin-token paste connect removed · customers/redact + shop/redact clear every PII store (orders, return requests, shipments/exchanges/unlinked Bosta raw, stored Shopify webhooks, data requests; blocklist reason on customers/redact) and stay cleared (triggers + UPSERT_ORDER guard) · real customers/data_request (owner-only JSON export in Settings → Privacy for 30 days, owner email without customer data)

## Go-live acceptance (30 days, both pilots)
- [ ] 100% new inventory labeled · ≥95% orders full scan path · every piece queryable end-to-end · all RTOs intaken + gaps caught · 300-piece count ≥99% match · zero isolation/custody incidents · ≥150 pieces/hr receiving, ≤4 min pick+pack · both pilots paying
- [ ] **Merchant step — empty/de-list the store's old default Shopify location.** Traced never touches it (FR-17 v2 locked decision), so its stock stays live and the storefront shows the sum of both locations until the merchant does this manually in Shopify admin. Not a code task.
