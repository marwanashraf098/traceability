-- Synthetic prod-shaped dataset for the DB perf follow-ups (ClickUp 123ru7v3m73). NO prod data: every value is
-- generated. Row counts / mixes / payload sizes from prod pg_class + pg_stats (2026-12-01).
\set ON_ERROR_STOP on
SET session_replication_role = replica;   -- skip FK + trigger checks for the bulk load (shape only)
SET synchronous_commit = off;
TRUNCATE tenants CASCADE;

CREATE TEMP TABLE tp (idx int PRIMARY KEY, tag text, n_var int, n_ord int, n_pcs int, n_we int, n_swe int);
INSERT INTO tp VALUES
 (1,'var17k',17060, 2300,  600, 25000, 14000),
 (2,'ord26',   530,12600,  100,  2000, 16000),
 (3,'a7d6',   6000,10900,    0, 91000, 26500),
 (4,'d6e1',   7500, 5400,10100,101000, 29800),
 (5,'1e52',    500, 4000, 5500, 63000, 25500),
 (6,'fbc7', 10850,   10,    0, 25000,     0),
 (7,'45d9',  8770,  680,    0,     0, 11000),
 (8,'9f7a',  1220,  100,12800,  1300,  2400),
 (9,'8bf4',  6540,  500,    5,     0, 10000);
INSERT INTO tp SELECT 9 + g, 'small' || g, 920, 420, 800, 5500, 2800 FROM generate_series(1, 26) g;

CREATE TEMP TABLE tt AS
SELECT tp.*, md5('tenant' || idx)::uuid AS tenant_id, md5('store' || idx)::uuid AS store_id,
       md5('main' || idx)::uuid AS main_id, md5('other' || idx)::uuid AS other_id, (90000 + idx)::text AS main_num
FROM tp;

INSERT INTO tenants (id, name) SELECT tenant_id, 'Synthetic ' || tag FROM tt;
INSERT INTO stores (id, tenant_id, shop_domain) SELECT store_id, tenant_id, 'synthetic-' || tag || '.myshopify.com' FROM tt;
INSERT INTO locations (id, tenant_id, name, is_fulfillment, is_default, shopify_location_id)
SELECT main_id, tenant_id, 'Traced Main', true, true, 'gid://shopify/Location/' || main_num FROM tt;
INSERT INTO locations (id, tenant_id, name, is_fulfillment, shopify_location_id)
SELECT other_id, tenant_id, 'Shop', false, 'gid://shopify/Location/' || (80000 + idx) FROM tt;

-- products: one per 3 variants
CREATE TEMP TABLE tprod AS
SELECT tt.idx, tt.tenant_id, tt.store_id, g AS pn, md5('prod' || tt.idx || ':' || g)::uuid AS id
FROM tt, generate_series(1, GREATEST(1, tt.n_var / 3)) g;
INSERT INTO products (id, tenant_id, store_id, external_id, title, raw)
SELECT id, tenant_id, store_id, 'gid://shopify/Product/' || (idx * 1000000 + pn), 'Product ' || pn,
       jsonb_build_object('body_html', repeat(md5(id::text), 30))
FROM tprod;

-- variants: global numeric id = idx * 1e6 + vn
CREATE TEMP TABLE tvar AS
SELECT tt.idx, tt.tenant_id, vn, (tt.idx::bigint * 1000000 + vn) AS num, md5('var' || tt.idx || ':' || vn)::uuid AS id,
       md5('prod' || tt.idx || ':' || (1 + (vn - 1) % GREATEST(1, tt.n_var / 3)))::uuid AS product_id
FROM tt, generate_series(1, tt.n_var) vn;
INSERT INTO variants (id, tenant_id, product_id, external_id, sku, title, price, raw, shopify_inventory_item_id)
SELECT id, tenant_id, product_id, 'gid://shopify/ProductVariant/' || num, 'SKU-' || num, 'Variant ' || vn, 250,
       jsonb_build_object('option1', 'S', 'pad', repeat(md5(id::text), 22)),
       'gid://shopify/InventoryItem/' || (num + 500000000)
FROM tvar;
CREATE INDEX ON tvar (idx, vn);

-- orders: status mix new 72 / awaiting_pickup 18 / cancelled 9.5 / delivered / confirmed / packed / with_courier
CREATE TEMP TABLE tord AS
SELECT tt.idx, tt.tenant_id, tt.store_id, tt.main_num, tt.n_var, g AS on_,
       md5('ord' || tt.idx || ':' || g)::uuid AS id, (tt.idx::bigint * 10000000 + g) AS num,
       r, CASE WHEN r < 0.7213 THEN 'new' WHEN r < 0.9009 THEN 'awaiting_pickup' WHEN r < 0.9960 THEN 'cancelled'
               WHEN r < 0.9989 THEN 'delivered' WHEN r < 0.99963 THEN 'confirmed' WHEN r < 0.99993 THEN 'packed'
               ELSE 'with_courier' END AS status,
       1 + (random() < 0.45)::int + (random() < 0.2)::int AS n_lines,
       random() AS rf
FROM tt, generate_series(1, tt.n_ord) g, LATERAL (SELECT random() + 0 * g AS r) x;

-- order lines: variant picked skewed toward low vn (popular variants)
CREATE TEMP TABLE tline AS
SELECT o.idx, o.tenant_id, o.id AS order_id, o.num AS onum, l AS ln,
       md5('oi' || o.id || ':' || l)::uuid AS id, (o.num * 10 + l) AS li_num,
       1 + floor(power(random(), 2.5) * o.n_var)::int AS vn, 1 + (random() < 0.15)::int AS qty
FROM tord o, generate_series(1, o.n_lines) l;
ALTER TABLE tline ADD COLUMN vnum bigint, ADD COLUMN variant_id uuid;
UPDATE tline l SET vnum = v.num, variant_id = v.id FROM tvar v WHERE v.idx = l.idx AND v.vn = l.vn;
CREATE INDEX ON tline (order_id);
ANALYZE tline;

-- raw: REST order with line_items, fulfillments (55 % of non-cancelled orders fulfilled; 70 % of those at Main),
-- and ~12 kB of incompressible-ish padding so the stored (TOAST, compressed) size is ~6 kB like prod.
INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, created_at, raw)
SELECT o.id, o.tenant_id, o.store_id, 'gid://shopify/Order/' || o.num, '#' || o.on_, o.status::order_status,
       now() - (random() * 180) * interval '1 day', now() - (random() * 180) * interval '1 day',
       jsonb_build_object(
         'id', o.num,
         'cancelled_at', CASE WHEN o.status = 'cancelled' OR o.r > 0.96 * 0.7213 AND o.r < 0.7213 THEN now()::text END,
         'fulfillment_status', CASE WHEN o.rf < 0.55 AND o.status <> 'cancelled' THEN 'fulfilled' END,
         'line_items', li.items,
         'fulfillments', CASE WHEN o.rf < 0.55 AND o.status <> 'cancelled' THEN jsonb_build_array(jsonb_build_object(
             'id', o.num * 3, 'status', 'success', 'created_at', now()::text,
             'location_id', CASE WHEN o.rf < 0.385 THEN o.main_num::bigint ELSE 80000 + o.idx END,
             'tracking_number', (1000000000 + o.num % 900000000)::text,
             'line_items', li.items)) ELSE '[]'::jsonb END,
         'note_attributes', (SELECT jsonb_agg(md5(o.id::text || k)) FROM generate_series(1, 150) k))
FROM tord o
JOIN LATERAL (SELECT jsonb_agg(jsonb_build_object('id', l.li_num, 'admin_graphql_api_id', 'gid://shopify/LineItem/' || l.li_num,
                     'variant_id', l.vnum, 'quantity', l.qty, 'title', 'Variant ' || l.vn, 'price', '250.00',
                     'fulfillable_quantity', 0, 'current_quantity', l.qty)) AS items
              FROM tline l WHERE l.order_id = o.id) li ON true;

INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, external_id, raw)
SELECT l.id, l.tenant_id, l.order_id, l.variant_id, l.qty, 'gid://shopify/LineItem/' || l.li_num,
       jsonb_build_object('title', 'Variant ' || l.vn, 'quantity', l.qty, 'current_quantity', l.qty, 'price', '250.00',
                          'pad', repeat(md5(l.id::text), 45))
FROM tline l;

-- shipments: one forward leg for ~47 % of orders (22k), state mix from prod
CREATE TEMP TABLE tship AS
SELECT o.idx, o.tenant_id, o.id AS order_id, md5('sh' || o.id)::uuid AS id, o.num, x.rs,
       CASE WHEN x.rs < 0.6414 THEN 'delivered' WHEN x.rs < 0.8052 THEN 'returned' WHEN x.rs < 0.8906 THEN 'with_courier'
            WHEN x.rs < 0.9616 THEN 'created' WHEN x.rs < 0.9897 THEN 'cancelled' ELSE 'exception' END AS st
FROM tord o, LATERAL (SELECT random() + 0 * o.num AS rs) x
WHERE o.status IN ('awaiting_pickup', 'delivered', 'with_courier', 'packed') OR (o.status = 'new' AND o.rf < 0.25);
INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, created_at, raw)
SELECT id, tenant_id, order_id, 'bosta', (1000000000 + num % 900000000)::text || idx, st::shipment_internal_state, 'forward',
       now() - (random() * 120) * interval '1 day', jsonb_build_object('pad', repeat(md5(id::text), 60))
FROM tship;

-- webhook_events: 451k, source / status mix from prod; ~16 per shipment referenced from history
CREATE TEMP TABLE twe AS
SELECT tt.idx, tt.tenant_id, g, r, (tt.idx::bigint * 10000000 + g) AS tn_num
FROM tt, generate_series(1, tt.n_we) g, LATERAL (SELECT random() + 0 * g AS r) x;
INSERT INTO webhook_events (source, tenant_id, topic, external_event_id, payload, status, error, received_at, processed_at, matcher_version)
SELECT (CASE WHEN r < 0.837 THEN 'bosta_poll' WHEN r < 0.9252 THEN 'bosta_poll_discovery' WHEN r < 0.988 THEN 'bosta'
             WHEN r < 0.999 THEN 'shopify_fulfillment' ELSE 'bosta_backfill' END)::webhook_source,
       tenant_id, 'delivery.state',
       encode(sha256(('tn' || tn_num || ':' || (g % 7) || ':' || g)::bytea), 'hex'),
       jsonb_build_object('trackingNumber', (2000000000 + (tn_num % 900000000))::text, 'state', 45,
                          'updatedAt', now()::text, 'pad', repeat(md5(g::text), 6)),
       (CASE WHEN g % 211 = 0 THEN 'processed' WHEN g % 1000 < 27 THEN 'skipped'
             WHEN g % 1000 < 41 THEN 'failed' ELSE 'processed' END)::webhook_status,
       CASE WHEN g % 211 = 0 THEN 'ignored_pre_connect: delivery created before connect' END,
       now() - (random() * 60) * interval '1 day', now(), '253'
FROM twe;

INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, provider_state, occurred_at, webhook_event_id)
SELECT s.tenant_id, s.id, CASE WHEN k = 1 THEN 'created' WHEN k < 16 THEN 'with_courier' ELSE s.st END, 10 + k,
       now() - (16 - k) * interval '6 hours', NULL
FROM tship s, generate_series(1, 16) k;

-- shopify_webhook_events: 204k, topic mix, ~3.8 kB stored payload; one HOT order gid per tenant with many events
INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, processed_at, superseded_at)
SELECT tt.tenant_id, tp2.topic, 'synthetic-' || tt.tag || '.myshopify.com', 'wh-' || tt.idx || '-' || g,
       jsonb_build_object('id', g, 'admin_graphql_api_id',
                          CASE WHEN g % 40 = 0 THEN 'gid://shopify/Order/hot' || tt.idx
                               ELSE CASE WHEN tp2.topic LIKE 'orders/%' THEN 'gid://shopify/Order/' || (tt.idx::bigint * 10000000 + 1 + g % GREATEST(1, tt.n_ord))
                                         ELSE 'gid://shopify/Product/' || g END END,
                          'pad', (SELECT jsonb_agg(md5(g::text || tt.idx || k)) FROM generate_series(1, 210) k)),
       now() - (g::float / tt.n_swe) * interval '9 days', now() - (g::float / tt.n_swe) * interval '9 days' + interval '3 seconds',
       NULL
FROM tt, generate_series(1, tt.n_swe) g,
     LATERAL (SELECT CASE WHEN r < 0.4787 THEN 'orders/updated' WHEN r < 0.7091 THEN 'products/update'
                          WHEN r < 0.8879 THEN 'inventory_levels/update' WHEN r < 0.9484 THEN 'orders/create'
                          WHEN r < 0.9786 THEN 'fulfillment_orders/order_routing_complete' WHEN r < 0.9888 THEN 'orders/cancelled'
                          ELSE 'inventory_items/update' END AS topic FROM (SELECT random() + 0 * g AS r) x) tp2;

-- pieces: shipped pieces come from order lines of shipped orders (delivered / with_courier / awaiting_pickup),
-- the rest are available at Main (plus a few out_on_transfer / voided / damaged)
CREATE TEMP TABLE tpc AS
WITH shipped AS (
  SELECT l.idx, l.tenant_id, l.variant_id, l.order_id, l.id AS oi_id, s.id AS shipment_id,
         CASE WHEN s.st IN ('delivered', 'returned') THEN 'delivered' WHEN s.st = 'with_courier' THEN 'with_courier'
              ELSE 'awaiting_pickup' END AS status,
         row_number() OVER (PARTITION BY l.idx ORDER BY random()) AS rn
  FROM tline l JOIN tship s ON s.order_id = l.order_id
)
SELECT sh.idx, sh.tenant_id, sh.variant_id, sh.order_id, sh.oi_id, sh.shipment_id, sh.status
FROM shipped sh JOIN tt ON tt.idx = sh.idx WHERE sh.rn <= tt.n_pcs * 0.25
UNION ALL
SELECT tt.idx, tt.tenant_id, md5('var' || tt.idx || ':' || (1 + floor(power(random(), 1.8) * tt.n_var)::int))::uuid,
       NULL, NULL, NULL,
       CASE WHEN random() < 0.94 THEN 'available' WHEN random() < 0.5 THEN 'out_on_transfer' WHEN random() < 0.6 THEN 'voided' ELSE 'damaged' END
FROM tt, generate_series(1, (tt.n_pcs * 0.75)::int) g;
CREATE INDEX ON tship (order_id);
ALTER TABLE tpc ADD COLUMN pid text;
UPDATE tpc SET pid = 'P' || substr(md5(random()::text), 1, 14);

INSERT INTO pieces (id, tenant_id, variant_id, barcode, status, current_location_id, current_order_id, created_at)
SELECT p.pid, p.tenant_id, p.variant_id, p.pid, p.status::piece_status,
       CASE WHEN p.status IN ('available', 'damaged', 'awaiting_pickup', 'voided') THEN tt.main_id
            WHEN p.status = 'out_on_transfer' THEN tt.main_id ELSE NULL END,
       p.order_id, now() - interval '200 days'
FROM tpc p JOIN tt ON tt.idx = p.idx;

INSERT INTO piece_events (tenant_id, piece_id, event_type, to_status, from_status, order_id, shipment_id, occurred_at)
SELECT p.tenant_id, p.pid, 'received', 'available', NULL, NULL, NULL, now() - interval '200 days' FROM tpc p;
INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, order_id, shipment_id, occurred_at)
SELECT p.tenant_id, p.pid, e.et, e.fs::piece_status, e.ts::piece_status, p.order_id, p.shipment_id, now() - (10 - e.k) * interval '1 day'
FROM tpc p, (VALUES (1,'scan','available','reserved'), (2,'pack','reserved','packed'),
                    (3,'tracking_linked','packed','awaiting_pickup'), (4,'handed_to_courier','awaiting_pickup','with_courier'),
                    (5,'courier_update','with_courier','delivered')) e(k, et, fs, ts)
WHERE p.order_id IS NOT NULL
  AND (e.k <= 3 OR (e.k = 4 AND p.status IN ('with_courier', 'delivered')) OR (e.k = 5 AND p.status = 'delivered'));

INSERT INTO allocations (tenant_id, order_item_id, piece_id, status)
SELECT p.tenant_id, p.oi_id, p.pid, (CASE WHEN random() < 0.83 THEN 'packed' ELSE 'released' END)::allocation_status
FROM tpc p WHERE p.oi_id IS NOT NULL;

INSERT INTO main_reconcile_variant_state (tenant_id, variant_id, last_checked_at, last_event_at)
SELECT tenant_id, id, now() - interval '1 hour', now() - interval '2 hours'
FROM tvar WHERE vn % 3 = 0 AND idx <> 6;

SET session_replication_role = origin;
ANALYZE;
