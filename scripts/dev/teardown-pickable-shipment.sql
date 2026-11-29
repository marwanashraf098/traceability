-- scripts/dev/teardown-pickable-shipment.sql
--
-- PROPOSED, NOT YET RUN. Reverses seed-pickable-shipment.sql — safe ONLY while
-- the seeded shipment has never been linked through a real pack/AWB-scan yet.

\set tenant_id '''4f5e9b22-7901-428e-be45-567abba41202'''
\set order_number '''#1001'''
\set tracking_number '''900100000001'''

-- Check first: if any piece_events reference this shipment, real pack/pick work
-- has already happened on top of it. piece_events.shipment_id is a FK
-- (V1 baseline) — the DELETE below will fail loudly rather than silently
-- orphaning history, but check explicitly so the failure isn't a surprise:
SELECT count(*) AS linked_piece_events
FROM   piece_events pe
JOIN   shipments s ON s.id = pe.shipment_id
WHERE  s.tenant_id = :tenant_id AND s.tracking_number = :tracking_number;
-- If > 0: this shipment is no longer "just a seed" — it has real pick/pack
-- history hanging off it. Don't delete it; reset the order through the app
-- (or a separate, order-level teardown) instead of this script.

DELETE FROM shipments
WHERE  tenant_id = :tenant_id
  AND  tracking_number = :tracking_number
  AND  order_id = (SELECT id FROM orders WHERE tenant_id = :tenant_id AND number = :order_number);
