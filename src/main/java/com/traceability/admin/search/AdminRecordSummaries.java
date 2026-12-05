package com.traceability.admin.search;

import com.traceability.fulfillment.OrderController;
import com.traceability.fulfillment.OrderDetailService;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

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
 * calls only after a step-up and records in the audit log. Order status is the drawer's ({@code OrderStatusDeriver}
 * through {@link OrderDetailService#detail}), never derived a second way.
 *
 * <p>Orders (summary, number, reveal) are read through {@link OrderDetailService} with {@code ADMIN_ALL_KINDS} (A2b) —
 * the merchant drawer's own derivation, every order kind: portal pre-connect and Shopify-exchange shadow rows have a
 * summary too. Its one OrdersTableAccessGuardTest entry is {@code OrderDetailService#adminOrderSql} (MUST_INCLUDE).
 */
@Service
public class AdminRecordSummaries {

    /** The fields {@link #reveal} may return, per entity type. Everything else is refused. */
    public static final Map<String, Set<String>> REVEALABLE = Map.of(
            "order", Set.of("customer_name", "customer_phone", "address"),
            "return_request", Set.of("customer_email"),
            "user", Set.of("name", "email", "phone"));

    private static final OrderDetailService.Scope ALL_KINDS = OrderDetailService.Scope.ADMIN_ALL_KINDS;

    private final JdbcTemplate jdbc;
    private final OrderDetailService detail;

    public AdminRecordSummaries(JdbcTemplate jdbc, OrderDetailService detail) {
        this.jdbc = jdbc;
        this.detail = detail;
    }

    public record Ref(String entityType, String entityId) {
        public String key() { return entityType + ":" + entityId; }
    }

    /** Summaries keyed by {@link Ref#key()}; a record the tenant can't see is absent. */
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
            case "order.customer_name", "order.customer_phone", "order.address" -> null; // through adminOrderFacts
            case "return_request.customer_email" -> "customer_email";
            case "user.name" -> "name";
            case "user.email" -> "email";
            case "user.phone" -> "phone";
            default -> throw new IllegalArgumentException("not revealable");
        };
        String table = switch (entityType) {
            case "return_request" -> "return_requests";
            default -> "users";
        };
        UUID id = uuid(entityId);
        if (id == null) return null;
        if ("order".equals(entityType)) {
            Map<String, Object> f = detail.adminOrderFacts(id, ALL_KINDS);
            if (f == null) return null;
            Object v = f.get("address".equals(field) ? "address_text" : field);
            return v == null ? null : v.toString();
        }
        List<String> v = jdbc.query("SELECT " + column + " FROM " + table + " WHERE id = ? AND tenant_id = ?",
                (rs, i) -> rs.getString(1), id, tenant);
        return v.isEmpty() ? null : v.get(0);
    }

    // ── per type ──────────────────────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> order(UUID tenant, UUID id) {
        if (id == null) return null;
        Map<String, Object> facts = detail.adminOrderFacts(id, ALL_KINDS);
        if (facts == null) return null;
        OrderController.OrderDetail d;
        try {
            d = detail.detail(id, ALL_KINDS);
        } catch (ResponseStatusException e) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("number", d.number());
        m.put("placedAt", d.placedAt() == null ? null : d.placedAt().toString());
        m.put("status", d.derivedStatus().primaryKey());
        m.put("statusTone", d.derivedStatus().tone().name().toLowerCase());
        m.put("orderStatus", d.status());
        d.shipments().stream().filter(sh -> "forward".equals(sh.shipmentLeg())).reduce((a, b) -> b)
                .ifPresent(sh -> m.put("awb", sh.trackingNumber()));
        put(m, "customer", Masking.name((String) facts.get("customer_name")));
        put(m, "phone", Masking.phone((String) facts.get("customer_phone")));
        if (facts.get("pii_redacted_at") != null) m.put("redacted", true);
        List<String> fields = new ArrayList<>();
        if (facts.get("customer_name") != null) fields.add("customer_name");
        if (facts.get("customer_phone") != null) fields.add("customer_phone");
        if (facts.get("address_text") != null) fields.add("address");
        m.put("revealable", fields);
        return m;
    }

    /** The order's number, any kind (portal pre-connect and shadow rows too), or null. */
    private String orderNumber(UUID orderId) {
        if (orderId == null) return null;
        Map<String, Object> f = detail.adminOrderFacts(orderId, ALL_KINDS);
        return f == null ? null : (String) f.get("number");
    }

    private Map<String, Object> shipment(UUID tenant, UUID id) {
        if (id == null) return null;
        return one("""
                SELECT s.tracking_number, s.shipment_leg, s.internal_state::text AS internal_state,
                       s.provider::text AS provider, s.carrier_name, s.created_at, s.superseded_at, s.provider_deleted_at,
                       s.order_id
                  FROM shipments s
                 WHERE s.id = ? AND s.tenant_id = ?""", (rs, m) -> {
            m.put("awb", rs.getString("tracking_number"));
            m.put("leg", rs.getString("shipment_leg"));
            m.put("state", rs.getString("internal_state"));
            m.put("courier", "generic".equals(rs.getString("provider"))
                    ? (rs.getString("carrier_name") == null ? "Other courier" : rs.getString("carrier_name")) : "Bosta");
            put(m, "orderNumber", orderNumber(rs.getObject("order_id", UUID.class)));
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
                       r.booking_status, r.bosta_tracking_number, r.order_id
                  FROM return_requests r
                 WHERE r.id = ? AND r.tenant_id = ?""", (rs, m) -> {
            m.put("reference", rs.getString("reference"));
            m.put("type", rs.getString("type"));
            m.put("status", rs.getString("status"));
            put(m, "origin", rs.getString("origin"));
            put(m, "orderNumber", orderNumber(rs.getObject("order_id", UUID.class)));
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
                SELECT e.tracking_number, e.status, e.created_at, e.matched_order_id AS order_id,
                       (e.return_request_id IS NOT NULL) AS from_request
                  FROM exchanges e
                 WHERE e.id = ? AND e.tenant_id = ?""", (rs, m) -> {
            m.put("awb", rs.getString("tracking_number"));
            m.put("status", rs.getString("status"));
            put(m, "orderNumber", orderNumber(rs.getObject("order_id", UUID.class)));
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
