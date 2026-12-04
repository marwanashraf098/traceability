-- V269 — Super admin A2a: escape hatch #18 (approved 2026-12-02, Step 0 decision 1). Two SECURITY DEFINER
-- functions, EXECUTE held by traced_admin ONLY (never app_user, never PUBLIC). They return ids and short, non-PII
-- labels — never row contents: no customer name, phone, address or email ever crosses the hatch. Everything the panel
-- shows about a match is then read by the app under TenantContext.runAs(tenant) as app_user with normal RLS.
--
--   admin_resolve(p_kind, p_value) → (tenant_id, tenant_name, entity_type, entity_id, match_label), at most 51 rows
--       (the panel shows 50 and says "more" when it gets the 51st). p_kind is ONE interpretation the app already
--       normalised (com.traceability.admin.search.IdentifierDetector — the one place identifiers are detected, with
--       the existing normalisers); the function only matches the given value exactly, so no normaliser is ever
--       re-implemented in SQL. Kinds:
--         bosta_awb     digits — shipments (Bosta), return_requests.bosta_tracking_number, unlinked_bosta_deliveries,
--                       exchanges
--         generic_awb   GenericTrackingKey — shipments (generic) by tracking_key
--         order_number  orders by ltrim(number, '#') (raw / #-stripped / #-prefixed all match)
--         shopify_order gid://shopify/Order/<n> — orders.external_id, and orders.shopify_order_gid (pre-connect rows)
--         piece         ScanInputNormalizer.normalizePiece — pieces.barcode / id / short_code, label_codes.code
--         phone         the V19 canonical '0' + last 10 digits — orders (the expression index, repeated EXACTLY)
--         email         lower(email) — users, return_requests.customer_email (portal-typed)
--         rr            RR-XXXXXX — return_requests.reference
--         uuid          any primary key: tenants, orders, shipments, return_requests, exchanges, users
--         shop_domain   ShopDomainNormalizer — stores.shop_domain
--         tenant_name   tenants by name (contains, case-insensitive; LIKE wildcards escaped by the app) or portal slug
--       entity_type ∈ shipment | order | piece | return_request | unlinked_delivery | exchange | tenant | user.
--       Tenant-led unique indexes with no global twin (pieces.short_code, orders.shopify_order_gid) are reached with
--       one index probe per tenant (LATERAL over tenants) — never a scan of the big table.
--   admin_tenant_list() → (id, name, created_at, status). No counts (A3).
--
-- Owner = the migrating role, which must be BYPASSRLS (or superuser) like every other hatch — checked below.
-- Tests: AdminSearchHatchTest (grants, ids-only output, cross-tenant, EXPLAIN), AdminSearchHttpAppUserTest.

DO $$
BEGIN
    IF NOT (SELECT rolbypassrls OR rolsuper FROM pg_roles WHERE rolname = current_user) THEN
        RAISE EXCEPTION 'V269: hatch #18 must be owned by a BYPASSRLS role; % is not', current_user;
    END IF;
END $$;

CREATE OR REPLACE FUNCTION admin_resolve(p_kind text, p_value text)
RETURNS TABLE (tenant_id uuid, tenant_name text, entity_type text, entity_id text, match_label text)
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
#variable_conflict use_column
DECLARE
    v_uuid uuid;
BEGIN
    IF p_value IS NULL OR p_value = '' OR length(p_value) > 200 THEN
        RETURN;
    END IF;

    IF p_kind = 'bosta_awb' THEN
        RETURN QUERY
        SELECT m.tenant_id, t.name, m.entity_type, m.entity_id, m.match_label
          FROM (
                SELECT s.tenant_id, 'shipment'::text AS entity_type, s.id::text AS entity_id,
                       'AWB ' || s.tracking_number
                         || CASE WHEN s.shipment_leg = 'return' THEN ' · return leg' ELSE '' END AS match_label
                  FROM shipments s
                 WHERE s.provider = 'bosta' AND s.tracking_number = p_value
                UNION ALL
                SELECT r.tenant_id, 'return_request', r.id::text, 'Return ' || r.reference || ' · AWB ' || r.bosta_tracking_number
                  FROM return_requests r
                 WHERE r.bosta_tracking_number = p_value
                UNION ALL
                SELECT u.tenant_id, 'unlinked_delivery', u.id::text,
                       'Unlinked delivery · AWB ' || u.tracking_number
                         || CASE WHEN u.resolved THEN ' · resolved' ELSE '' END
                  FROM unlinked_bosta_deliveries u
                 WHERE u.tracking_number = p_value
                UNION ALL
                SELECT e.tenant_id, 'exchange', e.id::text, 'Exchange · AWB ' || e.tracking_number
                  FROM exchanges e
                 WHERE e.tracking_number = p_value
               ) m
          JOIN tenants t ON t.id = m.tenant_id
         LIMIT 51;

    ELSIF p_kind = 'generic_awb' THEN
        RETURN QUERY
        SELECT s.tenant_id, t.name, 'shipment'::text, s.id::text,
               'AWB ' || s.tracking_number || ' · ' || COALESCE(s.carrier_name, 'other courier')
                 || CASE WHEN s.shipment_leg = 'return' THEN ' · return leg' ELSE '' END
          FROM shipments s
          JOIN tenants t ON t.id = s.tenant_id
         WHERE s.provider = 'generic' AND s.tracking_key = p_value
         LIMIT 51;

    ELSIF p_kind = 'order_number' THEN
        RETURN QUERY
        SELECT o.tenant_id, t.name, 'order'::text, o.id::text, 'Order ' || o.number
          FROM orders o
          JOIN tenants t ON t.id = o.tenant_id
         WHERE ltrim(o.number, '#') = ltrim(p_value, '#')
         LIMIT 51;

    ELSIF p_kind = 'shopify_order' THEN
        RETURN QUERY
        SELECT m.tenant_id, t.name, 'order'::text, m.id::text, 'Order ' || m.number
          FROM (
                SELECT o.tenant_id, o.id, o.number FROM orders o WHERE o.external_id = p_value
                UNION
                SELECT x.tenant_id, x.id, x.number
                  FROM tenants tt
                 CROSS JOIN LATERAL (SELECT o.tenant_id, o.id, o.number FROM orders o
                                      WHERE o.tenant_id = tt.id AND o.shopify_order_gid = p_value) x
               ) m
          JOIN tenants t ON t.id = m.tenant_id
         LIMIT 51;

    ELSIF p_kind = 'piece' THEN
        RETURN QUERY
        SELECT m.tenant_id, t.name, 'piece'::text, m.id, 'Piece ' || COALESCE(m.short_code, m.id)
          FROM (
                SELECT p.tenant_id, p.id, p.short_code FROM pieces p WHERE p.barcode = p_value
                UNION
                SELECT p.tenant_id, p.id, p.short_code FROM pieces p WHERE p.id = p_value
                UNION
                SELECT x.tenant_id, x.id, x.short_code
                  FROM tenants tt
                 CROSS JOIN LATERAL (SELECT p.tenant_id, p.id, p.short_code FROM pieces p
                                      WHERE p.tenant_id = tt.id AND p.short_code = p_value) x
                UNION
                SELECT p.tenant_id, p.id, p.short_code
                  FROM label_codes lc
                  JOIN pieces p ON p.id = lc.piece_id AND p.tenant_id = lc.tenant_id
                 WHERE lc.code = p_value AND lc.piece_id IS NOT NULL
               ) m
          JOIN tenants t ON t.id = m.tenant_id
         LIMIT 51;

    ELSIF p_kind = 'phone' THEN
        -- The V19 expression, character for character, so orders_customer_phone_canonical is used.
        RETURN QUERY
        SELECT o.tenant_id, t.name, 'order'::text, o.id::text, 'Order ' || o.number
          FROM orders o
          JOIN tenants t ON t.id = o.tenant_id
         WHERE o.customer_phone IS NOT NULL
           AND ('0' || RIGHT(REGEXP_REPLACE(o.customer_phone, '[^0-9]', '', 'g'), 10)) = p_value
         LIMIT 51;

    ELSIF p_kind = 'email' THEN
        RETURN QUERY
        SELECT m.tenant_id, t.name, m.entity_type, m.entity_id, m.match_label
          FROM (
                SELECT u.tenant_id, 'user'::text AS entity_type, u.id::text AS entity_id,
                       'Team member · ' || u.role::text AS match_label
                  FROM users u
                 WHERE lower(u.email) = p_value
                UNION ALL
                SELECT r.tenant_id, 'return_request', r.id::text, 'Return ' || r.reference
                  FROM return_requests r
                 WHERE r.customer_email IS NOT NULL AND lower(r.customer_email) = p_value
               ) m
          JOIN tenants t ON t.id = m.tenant_id
         LIMIT 51;

    ELSIF p_kind = 'rr' THEN
        RETURN QUERY
        SELECT r.tenant_id, t.name, 'return_request'::text, r.id::text, 'Return ' || r.reference
          FROM return_requests r
          JOIN tenants t ON t.id = r.tenant_id
         WHERE r.reference = p_value
         LIMIT 51;

    ELSIF p_kind = 'uuid' THEN
        BEGIN
            v_uuid := p_value::uuid;
        EXCEPTION WHEN invalid_text_representation THEN
            RETURN;
        END;
        RETURN QUERY
        SELECT m.tenant_id, t.name, m.entity_type, m.entity_id, m.match_label
          FROM (
                SELECT tt.id AS tenant_id, 'tenant'::text AS entity_type, tt.id::text AS entity_id,
                       'Merchant'::text AS match_label
                  FROM tenants tt WHERE tt.id = v_uuid
                UNION ALL
                SELECT o.tenant_id, 'order', o.id::text, 'Order ' || o.number FROM orders o WHERE o.id = v_uuid
                UNION ALL
                SELECT s.tenant_id, 'shipment', s.id::text, 'AWB ' || s.tracking_number FROM shipments s WHERE s.id = v_uuid
                UNION ALL
                SELECT r.tenant_id, 'return_request', r.id::text, 'Return ' || r.reference
                  FROM return_requests r WHERE r.id = v_uuid
                UNION ALL
                SELECT e.tenant_id, 'exchange', e.id::text, 'Exchange · AWB ' || e.tracking_number
                  FROM exchanges e WHERE e.id = v_uuid
                UNION ALL
                SELECT u.tenant_id, 'user', u.id::text, 'Team member · ' || u.role::text FROM users u WHERE u.id = v_uuid
               ) m
          JOIN tenants t ON t.id = m.tenant_id
         LIMIT 51;

    ELSIF p_kind = 'shop_domain' THEN
        RETURN QUERY
        SELECT st.tenant_id, t.name, 'tenant'::text, st.tenant_id::text, 'Shop ' || st.shop_domain
          FROM stores st
          JOIN tenants t ON t.id = st.tenant_id
         WHERE st.shop_domain = p_value
         LIMIT 51;

    ELSIF p_kind = 'tenant_name' THEN
        -- tenants is small (one row per merchant): a scan is fine. The app escapes % _ \ in p_value.
        RETURN QUERY
        SELECT t.id, t.name, 'tenant'::text, t.id::text,
               CASE WHEN t.portal_slug = lower(p_value) THEN 'Merchant · portal /' || t.portal_slug ELSE 'Merchant' END
          FROM tenants t
         WHERE t.name ILIKE '%' || p_value || '%' ESCAPE '\' OR t.portal_slug = lower(p_value)
         ORDER BY t.name, t.id
         LIMIT 51;
    END IF;
    -- Any other kind: no rows.
END
$$;

CREATE OR REPLACE FUNCTION admin_tenant_list()
RETURNS TABLE (id uuid, name text, created_at timestamptz, status text)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT t.id, t.name, t.created_at, t.status::text FROM tenants t ORDER BY t.created_at, t.id;
$$;

COMMENT ON FUNCTION admin_resolve(text, text) IS
    'Escape hatch #18 (V269, super admin A2a): ids + non-PII labels only, EXECUTE traced_admin only.';
COMMENT ON FUNCTION admin_tenant_list() IS
    'Escape hatch #18 (V269, super admin A2a): tenant id, name, created_at, status only, EXECUTE traced_admin only.';

REVOKE ALL ON FUNCTION admin_resolve(text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_tenant_list() FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated'] LOOP
        IF EXISTS (SELECT FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON FUNCTION admin_resolve(text, text) FROM %I', r);
            EXECUTE format('REVOKE ALL ON FUNCTION admin_tenant_list() FROM %I', r);
        END IF;
    END LOOP;
END $$;
GRANT EXECUTE ON FUNCTION admin_resolve(text, text) TO traced_admin;
GRANT EXECUTE ON FUNCTION admin_tenant_list() TO traced_admin;
