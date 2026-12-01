-- 2026-12-01 — closed / rejected exchange requests whose replacement (EXC) order was never cancelled
-- (prod RR-3QN9QW: closed 'exchange_failed' 2026-11-17, EXC-1105682874 still 'awaiting_pickup' in Pick & Pack).
--
-- NOT RUN. Marawan approves the repair separately.
--
-- psql as postgres (one-off postgres:16-alpine container, see the prod deploy notes).
--
-- STEP 1 — REPORT (read-only; run as is). One row per live replacement order of an ended exchange request.
--   where_is_it: in_warehouse_unpicked | in_warehouse_reserved | in_warehouse_packed | left_with_courier
\set ON_ERROR_STOP on
BEGIN READ ONLY;
SET LOCAL statement_timeout = '60s';
SELECT t.name                                     AS tenant,
       rr.reference,
       rr.status::text                            AS request_status,
       rr.close_reason,
       COALESCE(rr.closed_at, rr.decided_at)      AS ended_at,
       o.number                                   AS replacement_order,
       o.status::text                             AS order_status,
       o.is_cancelled,
       rr.bosta_tracking_number                   AS bosta_awb,
       CASE
         WHEN EXISTS (SELECT 1 FROM shipment_status_history h JOIN shipments s ON s.id = h.shipment_id
                      WHERE s.order_id = o.id AND s.shipment_leg = 'forward' AND h.internal_state <> 'created')
           OR EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id JOIN pieces p ON p.id = a.piece_id
                      WHERE oi.order_id = o.id AND a.status IN ('active', 'packed')
                        AND p.status::text NOT IN ('reserved', 'packed', 'awaiting_pickup'))
           THEN 'left_with_courier'
         WHEN EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id JOIN pieces p ON p.id = a.piece_id
                      WHERE oi.order_id = o.id AND a.status IN ('active', 'packed') AND p.status::text IN ('packed', 'awaiting_pickup'))
           THEN 'in_warehouse_packed'
         WHEN EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id
                      WHERE oi.order_id = o.id AND a.status = 'active')
           THEN 'in_warehouse_reserved'
         ELSE 'in_warehouse_unpicked'
       END                                        AS where_is_it
FROM return_requests rr
JOIN tenants t ON t.id = rr.tenant_id
JOIN orders o ON o.tenant_id = rr.tenant_id AND o.external_id LIKE 'internal:exchange:%'
     AND o.status::text NOT IN ('cancelled', 'delivered', 'returned')
     AND (o.id IN (SELECT e.outbound_order_id FROM exchanges e WHERE e.tenant_id = rr.tenant_id AND e.return_request_id = rr.id)
          OR o.id = rr.replacement_order_id)
WHERE rr.type = 'exchange' AND rr.status::text IN ('closed', 'rejected', 'cancelled')
ORDER BY t.name, ended_at, rr.reference;
COMMIT;

-- STEP 2 — PROPOSED REPAIR (do not run before approval). No SQL piece writes: InventoryLedger stays the only
-- piece-status writer, so the repair goes through the app once this branch is deployed:
--   * every row above (except left_with_courier) raises the new HIGH alert closed_exchange_replacement_live by itself
--     (condition-only — it reads existing data), linking to the request drawer;
--   * in_warehouse_unpicked / in_warehouse_reserved → owner / manager clicks "Cancel replacement order" in the drawer
--     (POST /api/v1/return-requests/{id}/cancel-replacement — releases reserved pieces through the ledger, cancels
--     the order; no Shopify, no Bosta write);
--   * in_warehouse_packed (RR-3QN9QW's EXC-1105682874 if still packed) → unpack it from the Packed list first, then
--     the same button;
--   * left_with_courier → nothing in Traced; cancel / recover it in Bosta (the drawer shows the AWB).
-- Every row with a bosta_awb whose Bosta delivery is still live also needs the waybill cancelled IN BOSTA by the
-- merchant (Traced never cancels it).
