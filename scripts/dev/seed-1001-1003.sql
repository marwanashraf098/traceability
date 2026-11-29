-- scripts/dev/seed-1001-1003.sql
--
-- Run this in psql, one \set block at a time (do NOT just pipe the whole file
-- blind) — after each order's "0. Precondition check" and "1. Refuse-to-clobber
-- check", read the output before running that order's INSERT. If either check
-- comes back non-clean for an order, stop for that order and ask before
-- proceeding (don't improvise a workaround).
--
-- #1002 is deliberately absent (cancelled — do not seed).

\set tenant_id '''4f5e9b22-7901-428e-be45-567abba41202'''

-- ════════════════════════════════════════════════════════════════
-- Order #1001 → tracking 900100000001
-- ════════════════════════════════════════════════════════════════

-- 0. Precondition check
SELECT id, number, status, on_hold, is_self_pickup, placed_at,
       (placed_at > now() - interval '30 days') AS within_lookback
FROM   orders
WHERE  tenant_id = :tenant_id AND number = '#1001';
-- Required (unless is_self_pickup=true, in which case stop — already pickable):
-- status IN ('new','ready_to_pick','self_pickup_pending'), on_hold=false, within_lookback=true.

-- 1. Refuse-to-clobber check
SELECT s.id, s.tracking_number, s.internal_state
FROM   shipments s JOIN orders o ON o.id = s.order_id
WHERE  o.tenant_id = :tenant_id AND o.number = '#1001'
  AND  s.shipment_leg = 'forward' AND s.internal_state NOT IN ('terminated','cancelled');
-- Must return zero rows.

-- 1b. Tracking-number global-uniqueness check
SELECT 1 FROM shipments WHERE tracking_number = '900100000001';
-- Must return zero rows.

-- 2. INSERT — only if both checks above were clean
INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, internal_state)
SELECT gen_random_uuid(), :tenant_id, o.id, 'bosta', '900100000001', 'created'
FROM   orders o WHERE o.tenant_id = :tenant_id AND o.number = '#1001';

-- ════════════════════════════════════════════════════════════════
-- Order #1003 → tracking 900100000002
-- ════════════════════════════════════════════════════════════════

-- 0. Precondition check
SELECT id, number, status, on_hold, is_self_pickup, placed_at,
       (placed_at > now() - interval '30 days') AS within_lookback
FROM   orders
WHERE  tenant_id = :tenant_id AND number = '#1003';

-- 1. Refuse-to-clobber check
SELECT s.id, s.tracking_number, s.internal_state
FROM   shipments s JOIN orders o ON o.id = s.order_id
WHERE  o.tenant_id = :tenant_id AND o.number = '#1003'
  AND  s.shipment_leg = 'forward' AND s.internal_state NOT IN ('terminated','cancelled');

-- 1b. Tracking-number global-uniqueness check
SELECT 1 FROM shipments WHERE tracking_number = '900100000002';

-- 2. INSERT — only if both checks above were clean
INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, internal_state)
SELECT gen_random_uuid(), :tenant_id, o.id, 'bosta', '900100000002', 'created'
FROM   orders o WHERE o.tenant_id = :tenant_id AND o.number = '#1003';

-- ════════════════════════════════════════════════════════════════
-- Verify — replicates FulfillService.PICKABLE_ORDERS_FILTER exactly
-- (FulfillService.java:100-122), scoped to just these two orders.
-- Both #1001 and #1003 should appear; #1002 should not (and shouldn't
-- have been touched by this script at all).
-- ════════════════════════════════════════════════════════════════

SELECT o.id, o.number, o.status, o.on_hold, o.is_self_pickup, o.placed_at,
       latest_shipment.internal_state AS shipment_state
FROM   orders o
LEFT JOIN LATERAL (
    SELECT internal_state
    FROM   shipments
    WHERE  order_id = o.id AND tenant_id = o.tenant_id AND shipment_leg = 'forward'
    ORDER BY created_at DESC, id DESC
    LIMIT 1
) latest_shipment ON true
WHERE o.tenant_id = :tenant_id
  AND o.number IN ('#1001', '#1002', '#1003')
  AND o.status IN ('new','ready_to_pick','self_pickup_pending')
  AND o.on_hold = false
  AND (o.is_self_pickup = true OR latest_shipment.internal_state = 'created')
  AND o.placed_at > now() - interval '30 days';
