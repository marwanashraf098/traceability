-- V249 — order lines whose stored raw lost Shopify's REST line get it back from their own order (analytics line
-- prices, approved 2026-11-28). DATA ONLY: no DDL, no function, no view change.
--
-- Why: before V156 the GraphQL order re-import overwrote each line's raw with its own GraphQL record
-- ({gid, quantity, variantGid} — no 'price'), and V156 then restored the ORDER's raw from the stored orders/* webhook
-- but never the lines'. V149's generated order_items columns (unit_price, line_discount, current_qty, original_qty,
-- alloc_*) read the line raw, so those lines had no price and analytics valued them at today's catalog price. Prod
-- 2026-11-28: 173 lines (The Snouts, 111 orders, Jul 20 – Oct 6), every one matched in its order's REST line_items.
--
-- What: for a Shopify line (external_id gid://shopify/LineItem/…) whose raw has no 'price' key, of a Shopify order
-- (external_id gid://shopify/Order/…) that is not GDPR-redacted, whose REST raw holds exactly that line
-- (line_items[].admin_graphql_api_id = the line's external_id): raw = the stored raw || that REST element (the REST
-- keys win; any other stored key, e.g. paid_unit_price, is kept). The generated columns recompute.
-- Never touched: order_items.quantity / variant_id / external_id, any other table, a line that has a 'price' already.
-- Idempotent: a filled line has 'price', so a second run matches nothing. order_line_paid_unit_price is unchanged for
-- these lines (its tier 3 read the same element with the same math).

UPDATE order_items oi
SET raw = COALESCE(oi.raw, '{}'::jsonb) || src.e
FROM (
    SELECT DISTINCT ON (oi2.id) oi2.id, e
    FROM order_items oi2
    JOIN orders o ON o.id = oi2.order_id AND o.tenant_id = oi2.tenant_id
    CROSS JOIN LATERAL jsonb_array_elements(o.raw -> 'line_items') e
    WHERE jsonb_typeof(o.raw -> 'line_items') = 'array'
      AND o.external_id LIKE 'gid://shopify/Order/%'
      AND o.pii_redacted_at IS NULL
      AND oi2.external_id LIKE 'gid://shopify/LineItem/%'
      AND NOT (COALESCE(oi2.raw, '{}'::jsonb) ? 'price')
      AND jsonb_typeof(e) = 'object'
      AND e ->> 'admin_graphql_api_id' = oi2.external_id
      AND e ? 'price'
    ORDER BY oi2.id
) src
WHERE oi.id = src.id;
