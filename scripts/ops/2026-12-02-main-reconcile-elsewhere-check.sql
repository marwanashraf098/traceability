-- Main reconcile — fulfilled_elsewhere_unshipped (E, V261): READ-ONLY checks for Allshades after deploy with
-- TRACED_MAIN_RECONCILE_ELSEWHERE_LOCATIONS=7j7jq3-tb.myshopify.com:71597129782@2026-11-23T00:00+02:00
-- Run in psql as postgres (owner). Nothing here writes. Expected: ≈ −55 to −64 units in total at Main (check 1 on
-- prod before deploy, 2026-12-02 afternoon: 72 E units on 32 variants, expected −64; the brake limit is ~229).
SET statement_timeout = '60s';

-- 1. Independent E per variant (same rule as EVALUATE_ELSEWHERE_SQL), next to pieces at Main and the last Shopify
--    on_hand the reconciler recorded. expected_delta = −LEAST(E, custody) (the target is floored at 0).
WITH v AS (SELECT id AS variant_id, external_id, sku FROM variants WHERE tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238'),
fe_xl AS MATERIALIZED (
  SELECT DISTINCT g AS line_gid FROM shopify_exchange_lines xl CROSS JOIN LATERAL unnest(xl.order_line_gids) g
  WHERE xl.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238'),
fe_main AS MATERIALIZED (
  SELECT o.id AS order_id, 'gid://shopify/ProductVariant/' || (li->>'variant_id') AS external_id,
         SUM((li->>'quantity')::int) AS f_x
  FROM merchant_orders o
  CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof(o.raw->'fulfillments') = 'array' THEN o.raw->'fulfillments' ELSE '[]'::jsonb END) f
  CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof(f->'line_items') = 'array' THEN f->'line_items' ELSE '[]'::jsonb END) li
  WHERE o.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238' AND o.external_id NOT LIKE 'internal:%'
    AND NOT COALESCE(o.is_cancelled, false) AND o.status <> 'cancelled'
    AND o.status IN ('new', 'confirmed', 'ready_to_pick', 'picking', 'packed', 'awaiting_pickup')
    AND o.created_at > timestamptz '2026-11-23T00:00+02:00' - interval '60 days'
    AND f->>'location_id' = '71597129782' AND jsonb_typeof(f->'line_items') = 'array' AND lower(f->>'status') = 'success'
    AND f->>'created_at' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}'
    AND (f->>'created_at')::timestamptz >= timestamptz '2026-11-23T00:00+02:00'
    AND li->>'quantity' ~ '^[0-9]+$' AND li->>'variant_id' IS NOT NULL
    AND NOT EXISTS (SELECT 1 FROM fe_xl WHERE fe_xl.line_gid = 'gid://shopify/LineItem/' || (li->>'id'))
  GROUP BY 1, 2),
fe AS MATERIALIZED (
  SELECT v.variant_id, x.order_id,
    GREATEST(0, x.f_x - shopify_restocked_units(o.raw, o.tenant_id, o.id, x.external_id, NULL)
      - (SELECT COUNT(DISTINCT e.piece_id) FROM piece_events e JOIN pieces pp ON pp.id = e.piece_id AND pp.tenant_id = e.tenant_id
          WHERE e.tenant_id = o.tenant_id AND e.order_id = x.order_id AND e.to_status::text IN ('with_courier', 'delivered')
            AND pp.variant_id = v.variant_id)) AS remaining,
    EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id AND oi.tenant_id = a.tenant_id
              JOIN pieces p ON p.id = a.piece_id AND p.tenant_id = a.tenant_id
             WHERE a.tenant_id = o.tenant_id AND oi.order_id = x.order_id AND p.variant_id = v.variant_id
               AND a.status IN ('active', 'packed') AND p.status::text IN ('available', 'reserved', 'packed', 'awaiting_pickup')) AS held,
    o.status IN ('new', 'confirmed', 'ready_to_pick', 'picking') AS not_packed,
    EXISTS (SELECT 1 FROM shipments s WHERE s.order_id = o.id AND s.tenant_id = o.tenant_id AND s.shipment_leg = 'forward'
              AND s.id = (SELECT x2.id FROM shipments x2 WHERE x2.order_id = o.id AND x2.tenant_id = o.tenant_id
                          AND x2.shipment_leg = 'forward' ORDER BY x2.created_at DESC, x2.id DESC LIMIT 1)
              AND (s.internal_state NOT IN ('created', 'cancelled', 'terminated')
                   OR EXISTS (SELECT 1 FROM shipment_status_history h WHERE h.shipment_id = s.id
                              AND h.internal_state NOT IN ('created', 'cancelled', 'terminated')))) AS moved
  FROM fe_main x JOIN v ON v.external_id = x.external_id
  JOIN merchant_orders o ON o.id = x.order_id AND o.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238'),
fe_v AS (
  SELECT variant_id, SUM(remaining) FILTER (WHERE held OR (not_packed AND NOT moved)) AS e_units,
         COUNT(DISTINCT order_id) FILTER (WHERE remaining > 0 AND (held OR (not_packed AND NOT moved))) AS e_orders
  FROM fe GROUP BY variant_id)
SELECT v.sku, fe_v.e_orders, fe_v.e_units,
  (SELECT COUNT(*) FROM pieces p WHERE p.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238' AND p.variant_id = fe_v.variant_id
     AND p.current_location_id = '6cf2f2a2-2540-4db6-b9a6-9b0beecb3154'
     AND p.status::text IN ('available', 'reserved', 'packed', 'awaiting_pickup')) AS pieces_at_main,
  (SELECT d.shopify_on_hand FROM main_reconcile_diffs d WHERE d.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238'
     AND d.variant_id = fe_v.variant_id ORDER BY d.created_at DESC LIMIT 1) AS last_recorded_shopify_on_hand,
  -LEAST(fe_v.e_units, (SELECT COUNT(*) FROM pieces p WHERE p.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238'
     AND p.variant_id = fe_v.variant_id AND p.current_location_id = '6cf2f2a2-2540-4db6-b9a6-9b0beecb3154'
     AND p.status::text IN ('available', 'reserved', 'packed', 'awaiting_pickup'))) AS expected_delta
FROM fe_v JOIN v USING (variant_id)
WHERE fe_v.e_units > 0
ORDER BY fe_v.e_units DESC;

-- 2. What the reconciler recorded since the deploy (diffs carry E; in-sync variants have no diff row).
SELECT v.sku, d.created_at AT TIME ZONE 'Africa/Cairo' AS at, d.status, d.skip_reason, d.fulfilled_elsewhere_unshipped AS e,
       d.custody_at_main, d.target, d.shopify_on_hand, d.delta
FROM main_reconcile_diffs d JOIN variants v ON v.id = d.variant_id
WHERE d.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238' AND d.fulfilled_elsewhere_unshipped > 0
  AND d.created_at > now() - interval '6 hours'
ORDER BY d.created_at DESC, v.sku;

-- 3. Writes since the deploy that carried E, and their total (≈ −55 expected once, then nothing more for these lines).
SELECT w.status, COUNT(*) AS writes, SUM(w.delta) AS units, SUM(w.fulfilled_elsewhere_unshipped) AS e_units
FROM main_reconcile_writes w
WHERE w.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238' AND w.created_at > now() - interval '6 hours'
GROUP BY ROLLUP (w.status);

-- 4. Run summaries: Part 1 lines skipped as covered, E lines not subtracted (u5 / partly shipped), the brake.
SELECT r.started_at AT TIME ZONE 'Africa/Cairo' AS at, r.kind, r.mode, r.status, r.skip_reason, r.confirmed_units_down,
       r.confirmed_units_up, r.writes_applied,
       r.part1_summary->>'covered_by_target' AS covered_by_target,
       r.part1_summary->>'elsewhere_shipped_untraced' AS elsewhere_shipped_untraced,
       r.part1_summary->>'elsewhere_partly_shipped' AS elsewhere_partly_shipped,
       r.part1_summary->>'new_claim_units' AS part1_new_units
FROM main_reconcile_runs r
WHERE r.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238' AND r.started_at > now() - interval '6 hours'
ORDER BY r.started_at DESC LIMIT 20;

-- 5. No Part 1 claim at the opted-in location for a fulfillment at/after since should appear after the deploy.
SELECT COUNT(*) AS new_covered_claims_should_be_0
FROM main_reconcile_part1_claims c
WHERE c.tenant_id = 'a0105714-5d25-41e7-ab45-0b7c68997238' AND c.fulfilled_location_id = '71597129782'
  AND c.fulfillment_created_at >= timestamptz '2026-11-23T00:00+02:00' AND c.created_at > now() - interval '6 hours';
