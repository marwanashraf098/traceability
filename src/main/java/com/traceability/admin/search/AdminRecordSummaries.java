package com.traceability.admin.search;

import com.traceability.fulfillment.OrderController;
import com.traceability.fulfillment.OrderStatusDeriver;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A2a — what the panel shows about a match, read on the APP pool as the tenant (the caller wraps every call
 * in {@code TenantContext.runAs(tenant, …)}; each method is {@code @Transactional}, so app.current_tenant is set and
 * RLS applies exactly as for that merchant — as app_user in production). Nothing here crosses tenants: the hatch only
 * said WHICH record; this reads it under the record's own tenant, and a record of another tenant is simply not found.
 *
 * <p>Customer data leaves this class MASKED ({@link Masking}) — except through {@link #reveal}, which the controller
 * calls only after a step-up and records in the audit log. Order status comes from {@link OrderStatusDeriver} (the
 * input LATERAL mirrors OrderController's list query), never derived a second way.
 *
 * <p>Orders are read through {@code merchant_orders} (the default view): portal pre-connect rows and Shopify-exchange
 * shadow rows have no summary in A2a (their match label still shows) — reading them needs an
 * OrdersTableAccessGuardTest entry, to be approved first.
 */
@Service
public class AdminRecordSummaries {

    /** The fields {@link #reveal} may return, per entity type. Everything else is refused. */
    public static final Map<String, Set<String>> REVEALABLE = Map.of(
            "order", Set.of("customer_name", "customer_phone", "address"),
            "return_request", Set.of("customer_email"),
            "user", Set.of("name", "email", "phone"));

    private final JdbcTemplate jdbc;

    public AdminRecordSummaries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Ref(String entityType, String entityId) {
        public String key() { return entityType + ":" + entityId; }
    }

    /** Summaries keyed by {@link Ref#key()}; a record the tenant can't see (or a portal / shadow order) is absent. */
    @Transactional(readOnly = true)
    public Map<String, Map<String, Object>> load(List<Ref> refs) {
        UUID tenant = TenantContext.require();
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Ref r : refs) {
            Map<String, Object> s = switch (r.entityType()) {
                case "order" -> order(tenant, uuid(r.entityId()));
                case "shipment" -> shipment(tenant, uuid(r.entityId()));
                case "piece" -> piece(tenant, r.entityId());
                case "return_request" -> returnRequest(tenant, uuid(r.entityId()));
                case "unlinked_delivery" -> unlinked(tenant, r.entityId());
                case "exchange" -> exchange(tenant, uuid(r.entityId()));
                case "tenant" -> tenant(tenant, uuid(r.entityId()));
                case "user" -> user(tenant, uuid(r.entityId()));
                default -> null;
            };
            if (s != null) out.put(r.key(), s);
        }
        return out;
    }

    /** The unmasked value of one whitelisted field, or null when the record isn't this tenant's / has no value. */
    @Transactional(readOnly = true)
    public String reveal(String entityType, String entityId, String field) {
        UUID tenant = TenantContext.require();
        if (!REVEALABLE.getOrDefault(entityType, Set.of()).contains(field)) {
            throw new IllegalArgumentException("not revealable");
        }
        String column = switch (entityType + "." + field) {
            case "order.customer_name" -> "customer_name";
            case "order.customer_phone" -> "customer_phone";
            case "order.address" -> "COALESCE(address::text, shopify_address::text)";
            case "return_request.customer_email" -> "customer_email";
            case "user.name" -> "name";
            case "user.email" -> "email";
            case "user.phone" -> "phone";
            default -> throw new IllegalArgumentException("not revealable");
        };
        String table = switch (entityType) {
            case "order" -> "merchant_orders";
            case "return_request" -> "return_requests";
            default -> "users";
        };
        UUID id = uuid(entityId);
        if (id == null) return null;
        List<String> v = jdbc.query("SELECT " + column + " FROM " + table + " WHERE id = ? AND tenant_id = ?",
                (rs, i) -> rs.getString(1), id, tenant);
        return v.isEmpty() ? null : v.get(0);
    }

    // ── per type ──────────────────────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> order(UUID tenant, UUID id) {
        if (id == null) return null;
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT o.number, o.placed_at, o.status::text AS status, o.customer_name, o.customer_phone,
                       (o.address IS NOT NULL OR o.shopify_address IS NOT NULL) AS has_address,
                       o.not_traced_at, o.pii_redacted_at,
                       """ + OrderStatusDeriver.cancelPendingSql("o") + """
                        AS cancel_pending,
                       s.tracking_number, s.internal_state AS delivery_state, s.provider AS forward_provider,
                       COALESCE(s.number_of_attempts, 0) AS number_of_attempts,
                       COALESCE(s.failed_delivery_attempts, 0) AS failed_delivery_attempts,
                       s.exception_code, s.max_progress_rank, s.is_delayed, s.sla_breached
                  FROM merchant_orders o
                  LEFT JOIN LATERAL (
                      SELECT tracking_number, internal_state::text AS internal_state, provider::text AS provider,
                             is_delayed, sla_breached, number_of_attempts, exception_code,
                             (SELECT COUNT(*) FROM shipment_status_history h2
                               LEFT JOIN ndr_codes n ON n.code = h2.exception_code
                              WHERE h2.shipment_id = sh.id AND h2.internal_state = 'exception'
                                AND h2.exception_code IS NOT NULL
                                AND (n.category = 'forward' OR n.category IS NULL)) AS failed_delivery_attempts,
                             COALESCE(
                                 (SELECT MAX(CASE h.internal_state WHEN 'created' THEN 1 WHEN 'with_courier' THEN 2
                                                 WHEN 'returning' THEN 3 WHEN 'exception' THEN 0 END)
                                    FROM shipment_status_history h WHERE h.shipment_id = sh.id),
                                 CASE sh.internal_state WHEN 'created' THEN 1 WHEN 'with_courier' THEN 2
                                      WHEN 'returning' THEN 3 WHEN 'exception' THEN 0 END) AS max_progress_rank
                  """ + OrderController.LATEST_FORWARD_LEG_SQL + """
                  ) s ON true
                 WHERE o.id = ? AND o.tenant_id = ?""",
                (rs, i) -> {
                    var derived = OrderStatusDeriver.derive(
                            OrderStatusDeriver.statusForDerive(rs.getString("status"), rs.getBoolean("cancel_pending")),
                            rs.getString("delivery_state"),
                            rs.getObject("max_progress_rank", Integer.class),
                            rs.getInt("number_of_attempts"),
                            rs.getInt("failed_delivery_attempts"),
                            rs.getObject("exception_code", Integer.class),
                            rs.getObject("is_delayed", Boolean.class),
                            rs.getObject("sla_breached", Boolean.class),
                            rs.getTimestamp("not_traced_at") != null,
                            rs.getString("forward_provider"));
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("number", rs.getString("number"));
                    m.put("placedAt", iso(rs.getTimestamp("placed_at")));
                    m.put("status", derived.primaryKey());
                    m.put("statusTone", derived.tone().name().toLowerCase());
                    m.put("orderStatus", rs.getString("status"));
                    put(m, "awb", rs.getString("tracking_number"));
                    put(m, "customer", Masking.name(rs.getString("customer_name")));
                    put(m, "phone", Masking.phone(rs.getString("customer_phone")));
                    if (rs.getTimestamp("pii_redacted_at") != null) m.put("redacted", true);
                    List<String> fields = new ArrayList<>();
                    if (rs.getString("customer_name") != null) fields.add("customer_name");
                    if (rs.getString("customer_phone") != null) fields.add("customer_phone");
                    if (rs.getBoolean("has_address")) fields.add("address");
                    m.put("revealable", fields);
                    return m;
                }, id, tenant);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> shipment(UUID tenant, UUID id) {
        if (id == null) return null;
        return one("""
                SELECT s.tracking_number, s.shipment_leg, s.internal_state::text AS internal_state,
                       s.provider::text AS provider, s.carrier_name, s.created_at, s.superseded_at, s.provider_deleted_at,
                       o.number AS order_number
                  FROM shipments s
                  LEFT JOIN merchant_orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id
                 WHERE s.id = ? AND s.tenant_id = ?""", (rs, m) -> {
            m.put("awb", rs.getString("tracking_number"));
            m.put("leg", rs.getString("shipment_leg"));
            m.put("state", rs.getString("internal_state"));
            m.put("courier", "generic".equals(rs.getString("provider"))
                    ? (rs.getString("carrier_name") == null ? "Other courier" : rs.getString("carrier_name")) : "Bosta");
            put(m, "orderNumber", rs.getString("order_number"));
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            if (rs.getTimestamp("superseded_at") != null) m.put("superseded", true);
            if (rs.getTimestamp("provider_deleted_at") != null) m.put("deletedInBosta", true);
        }, id, tenant);
    }

    private Map<String, Object> piece(UUID tenant, String id) {
        return one("""
                SELECT p.id, p.short_code, p.status::text AS status, p.condition, pr.title AS product, v.title AS variant,
                       v.sku, l.name AS location
                  FROM pieces p
                  LEFT JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id
                  LEFT JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = p.tenant_id
                  LEFT JOIN locations l ON l.id = p.current_location_id AND l.tenant_id = p.tenant_id
                 WHERE p.id = ? AND p.tenant_id = ?""", (rs, m) -> {
            m.put("code", rs.getString("short_code") != null ? rs.getString("short_code") : rs.getString("id"));
            put(m, "product", rs.getString("product"));
            put(m, "variant", rs.getString("variant"));
            put(m, "sku", rs.getString("sku"));
            m.put("status", rs.getString("status"));
            put(m, "condition", rs.getString("condition"));
            put(m, "location", rs.getString("location"));
        }, id, tenant);
    }

    private Map<String, Object> returnRequest(UUID tenant, UUID id) {
        if (id == null) return null;
        return one("""
                SELECT r.reference, r.type, r.status::text AS status, r.origin, r.created_at, r.customer_email,
                       r.booking_status, r.bosta_tracking_number, o.number AS order_number
                  FROM return_requests r
                  LEFT JOIN merchant_orders o ON o.id = r.order_id AND o.tenant_id = r.tenant_id
                 WHERE r.id = ? AND r.tenant_id = ?""", (rs, m) -> {
            m.put("reference", rs.getString("reference"));
            m.put("type", rs.getString("type"));
            m.put("status", rs.getString("status"));
            put(m, "origin", rs.getString("origin"));
            put(m, "orderNumber", rs.getString("order_number"));
            put(m, "booking", rs.getString("booking_status"));
            put(m, "awb", rs.getString("bosta_tracking_number"));
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            put(m, "email", Masking.email(rs.getString("customer_email")));
            m.put("revealable", rs.getString("customer_email") != null ? List.of("customer_email") : List.of());
        }, id, tenant);
    }

    private Map<String, Object> unlinked(UUID tenant, String id) {
        long n;
        try {
            n = Long.parseLong(id);
        } catch (NumberFormatException e) {
            return null;
        }
        return one("""
                SELECT tracking_number, resolved, match_reason, relink_outcome, first_seen_at, last_seen_at
                  FROM unlinked_bosta_deliveries WHERE id = ? AND tenant_id = ?""", (rs, m) -> {
            m.put("awb", rs.getString("tracking_number"));
            m.put("resolved", rs.getBoolean("resolved"));
            put(m, "matchReason", rs.getString("match_reason"));
            put(m, "relinkOutcome", rs.getString("relink_outcome"));
            m.put("firstSeenAt", iso(rs.getTimestamp("first_seen_at")));
            m.put("lastSeenAt", iso(rs.getTimestamp("last_seen_at")));
        }, n, tenant);
    }

    private Map<String, Object> exchange(UUID tenant, UUID id) {
        if (id == null) return null;
        return one("""
                SELECT e.tracking_number, e.status, e.created_at, o.number AS order_number,
                       (e.return_request_id IS NOT NULL) AS from_request
                  FROM exchanges e
                  LEFT JOIN merchant_orders o ON o.id = e.matched_order_id AND o.tenant_id = e.tenant_id
                 WHERE e.id = ? AND e.tenant_id = ?""", (rs, m) -> {
            m.put("awb", rs.getString("tracking_number"));
            m.put("status", rs.getString("status"));
            put(m, "orderNumber", rs.getString("order_number"));
            m.put("fromRequest", rs.getBoolean("from_request"));
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
        }, id, tenant);
    }

    private Map<String, Object> tenant(UUID tenant, UUID id) {
        if (id == null || !id.equals(tenant)) return null;
        Map<String, Object> m = one("""
                SELECT status::text AS status, created_at, is_demo FROM tenants WHERE id = ?""", (rs, mm) -> {
            mm.put("status", rs.getString("status"));
            mm.put("createdAt", iso(rs.getTimestamp("created_at")));
            if (rs.getBoolean("is_demo")) mm.put("demo", true);
        }, tenant);
        if (m == null) return null;
        m.put("shops", jdbc.query("""
                SELECT shop_domain || ' · ' || status::text FROM stores WHERE tenant_id = ? ORDER BY shop_domain""",
                (rs, i) -> rs.getString(1), tenant));
        return m;
    }

    private Map<String, Object> user(UUID tenant, UUID id) {
        if (id == null) return null;
        return one("""
                SELECT role::text AS role, active, name, email, phone FROM users WHERE id = ? AND tenant_id = ?""",
                (rs, m) -> {
                    m.put("role", rs.getString("role"));
                    m.put("active", rs.getBoolean("active"));
                    put(m, "name", Masking.name(rs.getString("name")));
                    put(m, "email", Masking.email(rs.getString("email")));
                    List<String> fields = new ArrayList<>();
                    if (rs.getString("name") != null) fields.add("name");
                    if (rs.getString("email") != null) fields.add("email");
                    if (rs.getString("phone") != null) fields.add("phone");
                    m.put("revealable", fields);
                }, id, tenant);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────────

    private interface Fill {
        void fill(ResultSet rs, Map<String, Object> m) throws SQLException;
    }

    private Map<String, Object> one(String sql, Fill fill, Object... args) {
        List<Map<String, Object>> rows = jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            fill.fill(rs, m);
            return m;
        }, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static void put(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }

    static UUID uuid(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
