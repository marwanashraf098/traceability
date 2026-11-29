-- scripts/dev/seed-pickable-shipment.sql
--
-- PROPOSED, NOT YET RUN. Makes one order pass PICKABLE_ORDERS_FILTER
-- (FulfillService.java) with no Bosta account and no outbound Bosta calls, by
-- writing ONLY to `shipments`. Never touches pieces/piece_events/allocations —
-- those are written by real code the first time the order is picked, packed,
-- and AWB-scanned through the normal UI flow.
--
-- Usage: run the precondition SELECT first for every order. Only run the
-- INSERT if it comes back clean. Repeat per order (e.g. once for #1001, once
-- for your new test order) with a different :order_number and
-- :tracking_number each time.

\set tenant_id '''4f5e9b22-7901-428e-be45-567abba41202'''
\set order_number '''#1001'''
\set tracking_number '''900100000001'''   -- bare-numeric, pick a number nowhere near a real Bosta range

-- ── 0. Precondition check — run this FIRST, read the output before doing anything else ──
SELECT id, number, status, on_hold, is_self_pickup, placed_at,
       (placed_at > now() - interval '30 days') AS within_lookback
FROM   orders
WHERE  tenant_id = :tenant_id AND number = :order_number;
-- Required for the non-self-pickup path: status IN ('new','ready_to_pick','self_pickup_pending'),
-- on_hold = false, within_lookback = true.
-- If is_self_pickup = true: STOP HERE — the order is already pickable via the
-- self-pickup branch of PICKABLE_ORDERS_FILTER; no shipment row is needed or wanted.

-- ── 1. Refuse-to-clobber check ──
SELECT s.id, s.tracking_number, s.internal_state
FROM   shipments s
JOIN   orders o ON o.id = s.order_id
WHERE  o.tenant_id = :tenant_id AND o.number = :order_number
  AND  s.shipment_leg = 'forward'
  AND  s.internal_state NOT IN ('terminated', 'cancelled');
-- If this returns a row: STOP. Either scan THAT tracking_number instead of
-- seeding a new one, or resolve/cancel the existing shipment first — a second
-- active forward row for the same order violates ux_active_shipment_per_order_leg
-- (V43) and the INSERT below will fail.

-- ── 2. Also confirm the tracking number itself is free (global UNIQUE, V1 baseline) ──
SELECT 1 FROM shipments WHERE tracking_number = :tracking_number;
-- Must return zero rows.

-- ── 3. The seed itself ──
-- courier_account_id deliberately omitted (nullable) — with zero courier_accounts
-- rows for this tenant, none of the three recurring Bosta jobs (status poll,
-- discovery poll, order reconcile) will ever look at this tenant at all.
-- shipment_leg defaults to 'forward' (V43); internal_state='created' is exactly
-- what PICKABLE_SHIPMENT_GATE requires.
INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, internal_state)
SELECT gen_random_uuid(), :tenant_id, o.id, 'bosta', :tracking_number, 'created'
FROM   orders o
WHERE  o.tenant_id = :tenant_id AND o.number = :order_number;

-- ── 4. Verify ──
SELECT id, tracking_number, internal_state, shipment_leg, courier_account_id
FROM   shipments
WHERE  tenant_id = :tenant_id
  AND  order_id = (SELECT id FROM orders WHERE tenant_id = :tenant_id AND number = :order_number);

-- After this, the order should appear in GET /fulfill/queue. Everything from
-- here on (pick scan, pack, AWB scan of :tracking_number) goes through the real
-- app — this script writes nothing else.
