package com.traceability.admin.records;

import com.traceability.admin.search.Masking;
import com.traceability.fulfillment.OrderController;
import com.traceability.fulfillment.OrderDetailService;
import com.traceability.integrations.bosta.BostaKeyHealth;
import com.traceability.inventory.ExceptionService;
import com.traceability.inventory.FulfillService;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A2b — the record detail views (order, piece, AWB, merchant 360), read on the APP pool as the record's
 * tenant: the caller wraps every call in {@code TenantContext.runAs(tenant, …)} and each method is a READ-ONLY
 * transaction, so app.current_tenant is set and RLS applies exactly as for that merchant (app_user in production). A
 * record of another tenant is simply not found (null).
 *
 * <p>Nothing here writes. Customer data leaves MASKED ({@link Masking}); the unmasked value is only ever sent by the
 * A2a reveal endpoint (step-up + audit). Never a shipment / webhook raw payload, never a request's customer note or
 * refund details, never piece-event metadata. Staff (worker) names are shown.
 *
 * <p>The order view reads the order through {@link OrderDetailService} with {@code ADMIN_ALL_KINDS} — the merchant
 * drawer's own derivation (decision 17), every order kind (portal pre-connect and Shopify-exchange shadow rows too).
 */
@Service
public class AdminRecordReads {

    private static final int EVENT_LIMIT = 500;

    private final JdbcTemplate jdbc;
    private final OrderDetailService detail;
    private final ExceptionService exceptions;
    private final FulfillService fulfill;

    public AdminRecordReads(JdbcTemplate jdbc, OrderDetailService detail, ExceptionService exceptions,
                            FulfillService fulfill) {
        this.jdbc = jdbc;
        this.detail = detail;
        this.exceptions = exceptions;
        this.fulfill = fulfill;
    }

    private static final OrderDetailService.Scope ALL_KINDS = OrderDetailService.Scope.ADMIN_ALL_KINDS;

    // ── order ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> order(UUID orderId) {
        UUID tenant = TenantContext.require();
        Map<String, Object> facts = detail.adminOrderFacts(orderId, ALL_KINDS);
        if (facts == null) return null;
        OrderController.OrderDetail d;
        List<OrderController.TimelineItem> tl;
        try {
            d = detail.detail(orderId, ALL_KINDS);
            tl = detail.timeline(orderId, ALL_KINDS);
        } catch (ResponseStatusException e) {
            return null;
        }

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("id", d.id());
        header.put("number", d.number());
        header.put("kind", orderKind(facts));
        header.put("placedAt", str(d.placedAt()));
        header.put("createdAt", str(d.createdAt()));
        header.put("status", d.derivedStatus().primaryKey());
        header.put("statusTone", d.derivedStatus().tone().name().toLowerCase());
        header.put("orderStatus", d.status());
        header.put("onHold", d.onHold());
        put(header, "holdReason", d.holdReason());
        put(header, "paymentMethod", d.paymentMethod());
        put(header, "codAmount", d.codAmount());
        header.put("totals", totals(orderId, tenant));
        put(header, "customer", Masking.name(d.customerName()));
        put(header, "phone", Masking.phone(d.customerPhone()));
        header.put("hasAddress", facts.get("address_text") != null);
        header.put("revealable", revealable(facts));
        if (facts.get("pii_redacted_at") != null) header.put("redacted", true);
        put(header, "notTracedAt", str(d.notTracedAt()));
        header.put("physicallyWithCourier", d.physicallyWithCourier());
        header.put("isExchange", d.isExchange());
        if (Boolean.TRUE.equals(d.isReplacement())) header.put("isReplacement", true);
        put(header, "shippingBadge", d.shippingBadge() == null ? null : d.shippingBadge().state());
        put(header, "shopifyOrderUrl", d.shopifyOrderUrl());

        List<Map<String, Object>> lines = new ArrayList<>();
        for (OrderController.OrderItem it : d.items()) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("id", it.id());
            put(l, "product", it.productTitle());
            put(l, "variant", it.variantTitle());
            put(l, "sku", it.sku());
            l.put("quantity", it.quantity());
            if (it.addedAfterShipping()) l.put("addedAfterShipping", true);
            put(l, "exchangeFor", it.exchangeFor());
            lines.add(l);
        }

        Map<UUID, Map<String, Object>> legFlags = legFlags(orderId, tenant);
        List<Map<String, Object>> legs = new ArrayList<>();
        for (OrderController.ShipmentDetail s : d.shipments()) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("id", s.id());
            l.put("trackingNumber", s.trackingNumber());
            l.put("provider", s.provider());
            put(l, "carrierName", s.carrierName());
            l.put("leg", s.shipmentLeg());
            l.put("internalState", s.internalState());
            put(l, "legStatus", s.legStatus() == null ? null : s.legStatus().primaryKey());
            l.put("failedDeliveryAttempts", s.failedDeliveryAttempts());
            put(l, "exceptionReason", s.exceptionReason());
            put(l, "shopifyShipmentStatus", s.shopifyShipmentStatus());
            Map<String, Object> fl = legFlags.get(UUID.fromString(s.id()));
            if (fl != null) l.putAll(fl);
            List<Map<String, Object>> hist = new ArrayList<>();
            for (OrderController.DeliveryHistoryEntry h : s.deliveryHistory()) {
                Map<String, Object> hm = new LinkedHashMap<>();
                hm.put("state", h.state());
                put(hm, "providerState", h.providerState());
                put(hm, "exceptionCode", h.exceptionCode());
                put(hm, "exceptionReason", h.exceptionReason());
                hm.put("occurredAt", str(h.occurredAt()));
                hist.add(hm);
            }
            l.put("history", hist);
            legs.add(l);
        }

        Set<UUID> shipmentIds = new LinkedHashSet<>(legFlags.keySet());
        List<Map<String, Object>> alerts = alerts(orderId, shipmentIds);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order", header);
        out.put("lines", lines);
        out.put("pieces", orderPieces(orderId, tenant, shipmentIds));
        out.put("shipments", legs);
        out.put("returnRequests", returnRequests(orderId, tenant));
        out.put("exchanges", exchanges(orderId, tenant));
        out.put("exceptions", alerts);
        out.put("whyStuck", WhyStuck.explain(jdbc, fulfill, tenant, alerts, orderId));
        out.put("timeline", orderTimeline(orderId, tenant, facts, tl, shipmentIds));
        return out;
    }

    /** "shopify" | "portal_pre_connect" | "shopify_exchange_shadow" | "exchange_replacement" | "internal". */
    static String orderKind(Map<String, Object> facts) {
        String ext = (String) facts.get("external_id");
        if ("portal_pre_connect".equals(facts.get("origin"))) return "portal_pre_connect";
        if (ext != null && ext.startsWith("internal:shopify-exchange:")) return "shopify_exchange_shadow";
        if (ext != null && ext.startsWith("internal:exchange:")) return "exchange_replacement";
        if (ext != null && ext.startsWith("internal:")) return "internal";
        return "shopify";
    }

    static List<String> revealable(Map<String, Object> facts) {
        List<String> f = new ArrayList<>();
        if (facts.get("customer_name") != null) f.add("customer_name");
        if (facts.get("customer_phone") != null) f.add("customer_phone");
        if (facts.get("address_text") != null) f.add("address");
        return f;
    }

    /** Units and line count — no prices beyond the order's own COD (the drawer has no per-line money either). */
    private Map<String, Object> totals(UUID orderId, UUID tenant) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS lines, COALESCE(SUM(quantity), 0) AS units
                  FROM order_items WHERE order_id = ? AND tenant_id = ?""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("lines", rs.getInt("lines"));
                    m.put("units", rs.getInt("units"));
                    return m;
                }, orderId, tenant);
    }

    private Map<UUID, Map<String, Object>> legFlags(UUID orderId, UUID tenant) {
        Map<UUID, Map<String, Object>> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT id, created_at, superseded_at, superseded_reason, provider_deleted_at
                  FROM shipments WHERE order_id = ? AND tenant_id = ?
                 ORDER BY created_at, id""", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            put(m, "supersededAt", iso(rs.getTimestamp("superseded_at")));
            put(m, "supersededReason", rs.getString("superseded_reason"));
            put(m, "deletedInBostaAt", iso(rs.getTimestamp("provider_deleted_at")));
            out.put(rs.getObject("id", UUID.class), m);
        }, orderId, tenant);
        return out;
    }

    /**
     * Every piece that was ever on this order — from its allocations (any status: a returned / restocked piece's
     * allocation is released, not deleted), pieces whose current order it is, and piece events on the order's
     * shipments (returns carry the forward leg) — with its CURRENT status and location.
     */
    private List<Map<String, Object>> orderPieces(UUID orderId, UUID tenant, Set<UUID> shipmentIds) {
        UUID[] ships = shipmentIds.toArray(new UUID[0]);
        return jdbc.query("""
                WITH ids AS (
                    SELECT a.piece_id FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id
                     WHERE oi.order_id = ? AND oi.tenant_id = ?
                    UNION
                    SELECT p.id FROM pieces p WHERE p.current_order_id = ? AND p.tenant_id = ?
                    UNION
                    SELECT pe.piece_id FROM piece_events pe WHERE pe.shipment_id = ANY(?) AND pe.tenant_id = ?
                )
                SELECT p.id, COALESCE(p.short_code, p.barcode) AS code, p.status::text AS status, p.condition,
                       pr.title AS product, v.title AS variant, v.sku, l.name AS location,
                       (p.current_order_id IS NOT DISTINCT FROM ?) AS on_order_now,
                       (SELECT a.status::text FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id
                         WHERE a.piece_id = p.id AND oi.order_id = ? ORDER BY a.allocated_at DESC LIMIT 1) AS allocation,
                       EXISTS (SELECT 1 FROM piece_events r WHERE r.piece_id = p.id AND r.event_type = 'return_received'
                                  AND (r.order_id = ? OR r.shipment_id = ANY(?))) AS came_back
                  FROM pieces p
                  JOIN ids ON ids.piece_id = p.id
                  LEFT JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id
                  LEFT JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = p.tenant_id
                  LEFT JOIN locations l ON l.id = p.current_location_id AND l.tenant_id = p.tenant_id
                 WHERE p.tenant_id = ?
                 ORDER BY code""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("code", rs.getString("code"));
            put(m, "product", rs.getString("product"));
            put(m, "variant", rs.getString("variant"));
            put(m, "sku", rs.getString("sku"));
            m.put("status", rs.getString("status"));
            put(m, "condition", rs.getString("condition"));
            put(m, "location", rs.getString("location"));
            m.put("onOrderNow", rs.getBoolean("on_order_now"));
            put(m, "allocation", rs.getString("allocation"));
            if (rs.getBoolean("came_back")) m.put("cameBack", true);
            return m;
        }, orderId, tenant, orderId, tenant, ships, tenant, orderId, orderId, orderId, ships, tenant);
    }

    private List<Map<String, Object>> returnRequests(UUID orderId, UUID tenant) {
        return jdbc.query("""
                SELECT id, reference, type, status::text AS status, origin, booking_status, bosta_tracking_number,
                       created_at
                  FROM return_requests WHERE order_id = ? AND tenant_id = ?
                 ORDER BY created_at, id""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getObject("id", UUID.class).toString());
            m.put("reference", rs.getString("reference"));
            m.put("type", rs.getString("type"));
            m.put("status", rs.getString("status"));
            put(m, "origin", rs.getString("origin"));
            put(m, "bookingStatus", rs.getString("booking_status"));
            put(m, "trackingNumber", rs.getString("bosta_tracking_number"));
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            return m;
        }, orderId, tenant);
    }

    private List<Map<String, Object>> exchanges(UUID orderId, UUID tenant) {
        return jdbc.query("""
                SELECT id, tracking_number, status, created_at, (return_request_id IS NOT NULL) AS from_request,
                       matched_order_id, outbound_order_id
                  FROM exchanges WHERE tenant_id = ? AND (matched_order_id = ? OR outbound_order_id = ?)
                 ORDER BY created_at, id""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getObject("id", UUID.class).toString());
            m.put("trackingNumber", rs.getString("tracking_number"));
            m.put("status", rs.getString("status"));
            m.put("role", orderId.equals(rs.getObject("outbound_order_id", UUID.class)) ? "replacement" : "original");
            m.put("fromRequest", rs.getBoolean("from_request"));
            UUID other = orderId.equals(rs.getObject("outbound_order_id", UUID.class))
                    ? rs.getObject("matched_order_id", UUID.class) : rs.getObject("outbound_order_id", UUID.class);
            put(m, "otherOrderId", other == null ? null : other.toString());
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            return m;
        }, tenant, orderId, orderId);
    }

    /** Open alerts (detectAllOpen — every detector) that name this order or one of these shipments; projected. */
    private List<Map<String, Object>> alerts(UUID orderId, Set<UUID> shipmentIds) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : exceptions.detectAllOpen()) {
            Object o = a.get("order_id");
            Object s = a.get("shipment_id");
            boolean mine = (orderId != null && o != null && orderId.toString().equals(o.toString()))
                    || (s != null && shipmentIds.stream().anyMatch(x -> x.toString().equals(s.toString())));
            if (!mine) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", a.get("type"));
            m.put("severity", a.get("severity"));
            put(m, "subjectType", a.get("subject_type"));
            put(m, "descriptionEn", a.get("descriptionEn"));
            put(m, "clearsWhen", a.get("clearsWhen"));
            Object at = a.get("occurred_at");
            put(m, "occurredAt", at instanceof Timestamp t ? iso(t) : at == null ? null : at.toString());
            out.add(m);
        }
        return out;
    }

    /**
     * The unified order timeline, newest first: the drawer's timeline (order placed, waybills, courier states, waybill
     * changes — its picked / packed summary rows are replaced by the raw piece events), the pieces' events on this
     * order, the return requests' events, exchanges created, and the Shopify webhooks applied to the order (topic and
     * time only — never the payload).
     */
    private List<Map<String, Object>> orderTimeline(UUID orderId, UUID tenant, Map<String, Object> facts,
                                                    List<OrderController.TimelineItem> drawer, Set<UUID> shipmentIds) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (OrderController.TimelineItem t : drawer) {
            if ("picked_up".equals(t.eventKey()) || "packed".equals(t.eventKey())) continue;
            Map<String, Object> m = row(t.occurredAt(), t.eventKey().startsWith("order_") ? "order" : "shipment",
                    t.eventKey());
            put(m, "detail", t.detail());
            put(m, "actor", t.actorName());
            if ("fail".equals(t.kind())) m.put("problem", true);
            put(m, "via", t.source());
            rows.add(m);
        }
        UUID[] ships = shipmentIds.toArray(new UUID[0]);
        jdbc.query("""
                SELECT pe.occurred_at, pe.event_type, pe.from_status::text AS from_status, pe.to_status::text AS to_status,
                       COALESCE(p.short_code, p.barcode) AS code, u.name AS actor, l.name AS location
                  FROM piece_events pe
                  JOIN pieces p ON p.id = pe.piece_id AND p.tenant_id = pe.tenant_id
                  LEFT JOIN users u ON u.id = pe.actor_user_id
                  LEFT JOIN locations l ON l.id = pe.location_id
                 WHERE pe.tenant_id = ?
                   AND pe.piece_id IN (SELECT a.piece_id FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id
                                        WHERE oi.order_id = ? AND oi.tenant_id = ?
                                       UNION SELECT pe2.piece_id FROM piece_events pe2
                                        WHERE pe2.shipment_id = ANY(?) AND pe2.tenant_id = ?)
                   AND (pe.order_id = ? OR pe.shipment_id = ANY(?)
                        -- events with no order / shipment (a restock after the return, a hold…) while the piece was
                        -- still this order's: after its first event here, before it served another order
                        OR (pe.order_id IS NULL AND pe.shipment_id IS NULL
                            AND pe.occurred_at > (SELECT min(x.occurred_at) FROM piece_events x
                                                   WHERE x.piece_id = pe.piece_id AND x.tenant_id = pe.tenant_id
                                                     AND (x.order_id = ? OR x.shipment_id = ANY(?)))
                            AND pe.occurred_at < COALESCE((SELECT min(y.occurred_at) FROM piece_events y
                                                   WHERE y.piece_id = pe.piece_id AND y.tenant_id = pe.tenant_id
                                                     AND y.order_id IS NOT NULL AND y.order_id <> ?
                                                     AND y.occurred_at > (SELECT max(z.occurred_at) FROM piece_events z
                                                          WHERE z.piece_id = pe.piece_id AND z.tenant_id = pe.tenant_id
                                                            AND (z.order_id = ? OR z.shipment_id = ANY(?)))),
                                                   'infinity'::timestamptz)))
                 ORDER BY pe.occurred_at DESC, pe.id DESC
                 LIMIT ?""", rs -> {
            Map<String, Object> m = row(rs.getTimestamp("occurred_at").toInstant(), "piece", rs.getString("event_type"));
            m.put("detail", rs.getString("code") + transition(rs.getString("from_status"), rs.getString("to_status")));
            m.put("actor", rs.getString("actor") != null ? rs.getString("actor") : "System");
            put(m, "location", rs.getString("location"));
            rows.add(m);
        }, tenant, orderId, tenant, ships, tenant, orderId, ships, orderId, ships, orderId, orderId, ships, EVENT_LIMIT);
        jdbc.query("""
                SELECT ev.occurred_at, ev.event_type, r.reference, u.name AS actor
                  FROM return_request_events ev
                  JOIN return_requests r ON r.id = ev.request_id AND r.tenant_id = ev.tenant_id
                  LEFT JOIN users u ON u.id = ev.actor
                 WHERE r.order_id = ? AND r.tenant_id = ?
                 ORDER BY ev.occurred_at DESC LIMIT ?""", rs -> {
            Map<String, Object> m = row(rs.getTimestamp("occurred_at").toInstant(), "return", rs.getString("event_type"));
            m.put("detail", rs.getString("reference"));
            m.put("actor", rs.getString("actor") != null ? rs.getString("actor") : "System");
            rows.add(m);
        }, orderId, tenant, EVENT_LIMIT);
        jdbc.query("""
                SELECT created_at, tracking_number, status FROM exchanges
                 WHERE tenant_id = ? AND (matched_order_id = ? OR outbound_order_id = ?)""", rs -> {
            Map<String, Object> m = row(rs.getTimestamp("created_at").toInstant(), "exchange", "exchange_created");
            m.put("detail", rs.getString("tracking_number") + " · " + rs.getString("status"));
            rows.add(m);
        }, tenant, orderId, orderId);
        String gid = (String) facts.get("external_id");
        if (gid != null && gid.startsWith("gid://shopify/Order/")) {
            // Uses shopify_webhook_events_gid_applied_idx (same predicate). Topic + time only.
            jdbc.query("""
                    SELECT topic, received_at FROM shopify_webhook_events
                     WHERE tenant_id = ? AND payload_raw->>'admin_graphql_api_id' = ?
                       AND processed_at IS NOT NULL AND process_error IS NULL AND superseded_at IS NULL
                     ORDER BY received_at DESC LIMIT 100""", rs -> {
                Map<String, Object> m = row(rs.getTimestamp("received_at").toInstant(), "shopify", "shopify_webhook");
                m.put("detail", rs.getString("topic"));
                rows.add(m);
            }, tenant, gid);
        }
        rows.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("at")).reversed());
        return rows;
    }

    // ── piece ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> piece(String pieceId) {
        UUID tenant = TenantContext.require();
        List<Map<String, Object>> found = jdbc.query("""
                SELECT p.id, p.short_code, p.barcode, p.status::text AS status, p.condition, p.current_order_id,
                       p.created_at, pr.title AS product, v.title AS variant, v.sku, l.name AS location
                  FROM pieces p
                  LEFT JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id
                  LEFT JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = p.tenant_id
                  LEFT JOIN locations l ON l.id = p.current_location_id AND l.tenant_id = p.tenant_id
                 WHERE p.id = ? AND p.tenant_id = ?""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("code", rs.getString("short_code") != null ? rs.getString("short_code") : rs.getString("barcode"));
            put(m, "barcode", rs.getString("barcode"));
            put(m, "product", rs.getString("product"));
            put(m, "variant", rs.getString("variant"));
            put(m, "sku", rs.getString("sku"));
            m.put("status", rs.getString("status"));
            put(m, "condition", rs.getString("condition"));
            put(m, "location", rs.getString("location"));
            UUID cur = rs.getObject("current_order_id", UUID.class);
            put(m, "currentOrderId", cur == null ? null : cur.toString());
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            return m;
        }, pieceId, tenant);
        if (found.isEmpty()) return null;
        Map<String, Object> piece = found.get(0);

        List<Map<String, Object>> events = jdbc.query("""
                SELECT pe.occurred_at, pe.event_type, pe.from_status::text AS from_status, pe.to_status::text AS to_status,
                       pe.order_id, s.tracking_number, u.name AS actor, l.name AS location
                  FROM piece_events pe
                  LEFT JOIN users u ON u.id = pe.actor_user_id
                  LEFT JOIN locations l ON l.id = pe.location_id
                  LEFT JOIN shipments s ON s.id = pe.shipment_id AND s.tenant_id = pe.tenant_id
                 WHERE pe.piece_id = ? AND pe.tenant_id = ?
                 ORDER BY pe.occurred_at DESC, pe.id DESC
                 LIMIT ?""", (rs, i) -> {
            Map<String, Object> m = row(rs.getTimestamp("occurred_at").toInstant(), "piece", rs.getString("event_type"));
            put(m, "from", rs.getString("from_status"));
            put(m, "to", rs.getString("to_status"));
            m.put("actor", rs.getString("actor") != null ? rs.getString("actor") : "System");
            put(m, "location", rs.getString("location"));
            UUID o = rs.getObject("order_id", UUID.class);
            put(m, "orderId", o == null ? null : o.toString());
            put(m, "trackingNumber", rs.getString("tracking_number"));
            return m;
        }, pieceId, tenant, EVENT_LIMIT);

        // Orders over time: from its events and its allocations (any status).
        Map<String, Map<String, Object>> orders = new LinkedHashMap<>();
        jdbc.query("""
                SELECT order_id, MIN(at) AS first_at, MAX(at) AS last_at, string_agg(DISTINCT alloc, ',') AS allocation
                  FROM (SELECT pe.order_id, pe.occurred_at AS at, NULL::text AS alloc FROM piece_events pe
                         WHERE pe.piece_id = ? AND pe.tenant_id = ? AND pe.order_id IS NOT NULL
                        UNION ALL
                        SELECT oi.order_id, a.allocated_at, a.status::text FROM allocations a
                          JOIN order_items oi ON oi.id = a.order_item_id
                         WHERE a.piece_id = ? AND oi.tenant_id = ?) x
                 GROUP BY order_id ORDER BY MIN(at)""", rs -> {
            UUID oid = rs.getObject("order_id", UUID.class);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("orderId", oid.toString());
            Map<String, Object> f = detail.adminOrderFacts(oid, ALL_KINDS);
            put(m, "number", f == null ? null : f.get("number"));
            put(m, "kind", f == null ? null : orderKind(f));
            m.put("firstAt", iso(rs.getTimestamp("first_at")));
            m.put("lastAt", iso(rs.getTimestamp("last_at")));
            put(m, "allocation", rs.getString("allocation"));
            orders.put(oid.toString(), m);
        }, pieceId, tenant, pieceId, tenant);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("piece", piece);
        out.put("orders", new ArrayList<>(orders.values()));
        out.put("timeline", events);
        return out;
    }

    // ── AWB ───────────────────────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> awbByShipment(UUID shipmentId) {
        UUID tenant = TenantContext.require();
        List<String> tn = jdbc.queryForList("SELECT tracking_number FROM shipments WHERE id = ? AND tenant_id = ?",
                String.class, shipmentId, tenant);
        return tn.isEmpty() ? null : awb(tenant, tn.get(0));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> awbByUnlinked(long unlinkedId) {
        UUID tenant = TenantContext.require();
        List<String> tn = jdbc.queryForList(
                "SELECT tracking_number FROM unlinked_bosta_deliveries WHERE id = ? AND tenant_id = ?",
                String.class, unlinkedId, tenant);
        return tn.isEmpty() ? null : awb(tenant, tn.get(0));
    }

    private Map<String, Object> awb(UUID tenant, String tracking) {
        List<Map<String, Object>> legs = new ArrayList<>();
        Set<UUID> shipmentIds = new LinkedHashSet<>();
        UUID linkedOrder = null;
        for (Map<String, Object> s : jdbc.queryForList("""
                SELECT id, order_id, provider::text AS provider, carrier_name, shipment_leg::text AS leg,
                       internal_state::text AS internal_state, created_at, superseded_at, superseded_reason,
                       provider_deleted_at
                  FROM shipments WHERE tenant_id = ? AND tracking_number = ?
                 ORDER BY created_at, id""", tenant, tracking)) {
            UUID id = (UUID) s.get("id");
            UUID orderId = (UUID) s.get("order_id");
            shipmentIds.add(id);
            if (linkedOrder == null && orderId != null) linkedOrder = orderId;
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("id", id.toString());
            l.put("provider", s.get("provider"));
            put(l, "carrierName", s.get("carrier_name"));
            l.put("leg", s.get("leg"));
            l.put("internalState", s.get("internal_state"));
            l.put("createdAt", iso((Timestamp) s.get("created_at")));
            put(l, "supersededAt", iso((Timestamp) s.get("superseded_at")));
            put(l, "supersededReason", s.get("superseded_reason"));
            put(l, "deletedInBostaAt", iso((Timestamp) s.get("provider_deleted_at")));
            if (orderId != null) {
                l.put("orderId", orderId.toString());
                Map<String, Object> f = detail.adminOrderFacts(orderId, ALL_KINDS);
                put(l, "orderNumber", f == null ? null : f.get("number"));
                put(l, "orderKind", f == null ? null : orderKind(f));
            }
            List<Map<String, Object>> hist = jdbc.query("""
                    SELECT internal_state::text AS internal_state, provider_state, exception_code, exception_reason,
                           source, occurred_at
                      FROM shipment_status_history WHERE shipment_id = ? ORDER BY occurred_at DESC, id DESC""",
                    (rs, i) -> {
                        Map<String, Object> h = new LinkedHashMap<>();
                        h.put("state", rs.getString("internal_state"));
                        put(h, "providerState", rs.getObject("provider_state", Integer.class));
                        put(h, "exceptionCode", rs.getObject("exception_code", Integer.class));
                        put(h, "exceptionReason", rs.getString("exception_reason"));
                        put(h, "source", rs.getString("source"));
                        h.put("occurredAt", iso(rs.getTimestamp("occurred_at")));
                        return h;
                    }, id);
            l.put("providerState", hist.isEmpty() ? null : hist.get(0).get("providerState"));
            l.put("history", hist);
            legs.add(l);
        }
        // Dedicated read (listUnlinked is not touched): every unlinked row of this AWB, resolved or not.
        List<Map<String, Object>> unlinked = jdbc.query("""
                SELECT id, resolved, match_reason, relink_outcome, bosta_state_code, bosta_order_type,
                       first_seen_at, last_seen_at
                  FROM unlinked_bosta_deliveries WHERE tenant_id = ? AND tracking_number = ?
                 ORDER BY first_seen_at, id""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("resolved", rs.getBoolean("resolved"));
            put(m, "matchReason", rs.getString("match_reason"));
            put(m, "relinkOutcome", rs.getString("relink_outcome"));
            m.put("bostaState", rs.getInt("bosta_state_code"));
            m.put("bostaType", rs.getString("bosta_order_type"));
            m.put("firstSeenAt", iso(rs.getTimestamp("first_seen_at")));
            m.put("lastSeenAt", iso(rs.getTimestamp("last_seen_at")));
            return m;
        }, tenant, tracking);
        if (legs.isEmpty() && unlinked.isEmpty()) return null;

        List<Map<String, Object>> alerts = alerts(linkedOrder, shipmentIds);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("trackingNumber", tracking);
        out.put("legs", legs);
        out.put("unlinked", unlinked);
        put(out, "orderId", linkedOrder == null ? null : linkedOrder.toString());
        out.put("exceptions", alerts);
        out.put("whyStuck", WhyStuck.explain(jdbc, fulfill, tenant, alerts, linkedOrder));
        return out;
    }

    // ── merchant 360 (lite) ───────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> merchant() {
        UUID tenant = TenantContext.require();
        List<Map<String, Object>> t = jdbc.queryForList("""
                SELECT name, created_at, status::text AS status, is_demo, pick_pack_mode, portal_enabled, portal_slug
                  FROM tenants WHERE id = ?""", tenant);
        if (t.isEmpty()) return null;
        Map<String, Object> row = t.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", tenant.toString());
        m.put("name", row.get("name"));
        m.put("createdAt", iso((Timestamp) row.get("created_at")));
        m.put("status", row.get("status"));
        if (Boolean.TRUE.equals(row.get("is_demo"))) m.put("demo", true);
        m.put("packingMode", row.get("pick_pack_mode"));

        List<Map<String, Object>> owner = jdbc.queryForList("""
                SELECT name, email FROM users WHERE tenant_id = ? AND role = 'owner' AND active
                 ORDER BY created_at, id LIMIT 1""", tenant);
        if (!owner.isEmpty()) {
            Map<String, Object> o = new LinkedHashMap<>();
            put(o, "name", Masking.name((String) owner.get(0).get("name")));
            put(o, "email", Masking.email((String) owner.get(0).get("email")));
            m.put("owner", o);
        }

        Map<String, Object> conn = new LinkedHashMap<>();
        conn.put("stores", jdbc.query("""
                SELECT shop_domain, status::text AS status, connection_type, disconnect_reason, returns_access,
                       last_sync_at
                  FROM stores WHERE tenant_id = ? ORDER BY shop_domain""", (rs, i) -> {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("shopDomain", rs.getString("shop_domain"));
            s.put("status", rs.getString("status"));
            put(s, "connectionType", rs.getString("connection_type"));
            put(s, "disconnectReason", rs.getString("disconnect_reason"));
            put(s, "returnsAccess", rs.getString("returns_access"));
            put(s, "lastSyncAt", iso(rs.getTimestamp("last_sync_at")));
            return s;
        }, tenant));
        conn.put("couriers", jdbc.query("""
                SELECT ca.provider::text AS provider, ca.status::text AS status, ca.key_auth_bad_at,
                       """ + BostaKeyHealth.knownBadSql("ca") + """
                        AS known_bad
                  FROM courier_accounts ca WHERE ca.tenant_id = ? ORDER BY ca.provider""", (rs, i) -> {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("provider", rs.getString("provider"));
            c.put("status", rs.getString("status"));
            c.put("keyHealth", rs.getBoolean("known_bad") ? "rejected" : "ok");
            put(c, "keyRejectedSince", rs.getBoolean("known_bad") ? iso(rs.getTimestamp("key_auth_bad_at")) : null);
            return c;
        }, tenant));
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM tenant_courier_simulation WHERE tenant_id = ?)", Boolean.class, tenant))) {
            conn.put("simulatedCourier", true);
        }
        Map<String, Object> portal = new LinkedHashMap<>();
        portal.put("enabled", Boolean.TRUE.equals(row.get("portal_enabled")));
        put(portal, "slug", row.get("portal_slug"));
        conn.put("returnsPortal", portal);
        m.put("connections", conn);

        List<Map<String, Object>> sub = jdbc.queryForList("""
                SELECT state, plan_code, interval, current_period_end, trial_ends_at, cancel_at_period_end,
                       scheduled_plan_code, past_due_since
                  FROM billing_subscriptions WHERE tenant_id = ?""", tenant);
        if (sub.isEmpty()) {
            m.put("billing", Map.of("state", "none"));
        } else {
            Map<String, Object> s = sub.get(0), b = new LinkedHashMap<>();
            b.put("state", s.get("state"));
            b.put("plan", s.get("plan_code"));
            b.put("interval", s.get("interval"));
            put(b, "currentPeriodEnd", iso((Timestamp) s.get("current_period_end")));
            put(b, "trialEndsAt", iso((Timestamp) s.get("trial_ends_at")));
            if (Boolean.TRUE.equals(s.get("cancel_at_period_end"))) b.put("cancelAtPeriodEnd", true);
            put(b, "scheduledPlan", s.get("scheduled_plan_code"));
            put(b, "pastDueSince", iso((Timestamp) s.get("past_due_since")));
            m.put("billing", b);
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("ordersLast30Days", jdbc.queryForObject(
                "SELECT COUNT(*) FROM merchant_orders WHERE tenant_id = ? AND COALESCE(placed_at, created_at) >= now() - interval '30 days'",
                Long.class, tenant));
        Map<String, Object> pieces = new LinkedHashMap<>();
        jdbc.query("SELECT status::text AS status, COUNT(*) AS n FROM pieces WHERE tenant_id = ? GROUP BY status ORDER BY status",
                rs -> { pieces.put(rs.getString("status"), rs.getLong("n")); }, tenant);
        counts.put("piecesByStatus", pieces);
        Map<String, Integer> sev = new LinkedHashMap<>();
        for (String s : List.of("CRITICAL", "HIGH", "MEDIUM", "LOW")) sev.put(s.toLowerCase(), 0);
        for (Map<String, Object> a : exceptions.detectAllOpen()) {
            String s = a.get("severity") == null ? null : a.get("severity").toString().toLowerCase();
            if (s != null && sev.containsKey(s)) sev.merge(s, 1, Integer::sum);
        }
        counts.put("openExceptions", sev);
        m.put("counts", counts);

        // 2026-12-06 (ClickUp 123ru7v3w2k): each row's status is the DERIVED key the merchant sees
        // (OrderStatusDeriver through OrderDetailService.detail — the order view's own path, no second derivation),
        // never the stored orders.status (it stays 'new' / 'awaiting_pickup' after delivery).
        List<Map<String, Object>> recent = jdbc.query("""
                SELECT id, number, placed_at, created_at FROM merchant_orders
                 WHERE tenant_id = ? ORDER BY placed_at DESC NULLS LAST, created_at DESC, id DESC LIMIT 10""",
                (rs, i) -> {
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("id", rs.getObject("id", UUID.class).toString());
                    o.put("number", rs.getString("number"));
                    o.put("placedAt", iso(rs.getTimestamp("placed_at") != null
                            ? rs.getTimestamp("placed_at") : rs.getTimestamp("created_at")));
                    return o;
                }, tenant);
        for (Map<String, Object> o : recent) {
            try {
                OrderController.OrderDetail d = detail.detail(UUID.fromString((String) o.get("id")), ALL_KINDS);
                o.put("status", d.derivedStatus().primaryKey());
                o.put("statusTone", d.derivedStatus().tone().name().toLowerCase());
            } catch (ResponseStatusException e) {
                o.put("status", null);
            }
        }
        m.put("recentOrders", recent);
        return m;
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────────

    private static Map<String, Object> row(Instant at, String source, String key) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", at.toString());
        m.put("source", source);
        m.put("key", key);
        return m;
    }

    private static String transition(String from, String to) {
        if (from == null && to == null) return "";
        return " · " + (from == null ? "—" : from) + " → " + (to == null ? "—" : to);
    }

    private static void put(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }

    private static String str(Instant i) {
        return i == null ? null : i.toString();
    }

}
