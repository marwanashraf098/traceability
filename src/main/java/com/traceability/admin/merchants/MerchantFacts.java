package com.traceability.admin.merchants;

import com.traceability.admin.platform.AdminTenantLoop;
import com.traceability.admin.platform.AdminTimings;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A3a — one tenant's facts for the Merchants list, read under that tenant ({@code TenantContext.runAs} by
 * {@link AdminTenantLoop}) in a read-only transaction on app_user + RLS, with a 5 s statement timeout. Nothing here is
 * written and nothing leaves this class unmasked except through {@link MerchantsService}, which masks / hashes.
 *
 * <p>Definitions (one place):
 * <ul>
 *   <li><b>Pieces barcoded</b> — every piece row of the tenant.</li>
 *   <li><b>% barcoded</b> — order lines of the last 30 days (merchant orders, not internal, not cancelled) that
 *       carried a barcoded piece (an allocation of any status) ÷ all such lines.</li>
 *   <li><b>% packed in Traced</b> — orders of the last 30 days that left the warehouse (a forward leg past
 *       {@code created}, not cancelled) and had a Traced {@code pack} event ÷ all such orders.</li>
 *   <li><b>Open portal requests</b> — return requests not yet finished (requested, approved, pickup booked, received,
 *       refund pending).</li>
 *   <li><b>Last activity</b> — the newest warehouse piece event of {@link #ACTIVITY_EVENTS}; <b>last packing</b> —
 *       of {@link #PACKING_EVENTS}. Each is a max per event type on piece_events (tenant_id, event_type, occurred_at),
 *       so a big tenant costs one index probe per type.</li>
 * </ul>
 */
@Service
public class MerchantFacts {

    /** Worker pick / pack scans (ActivityStatus: Active). */
    public static final List<String> PACKING_EVENTS = List.of("scan", "pack", "handover", "handed_to_courier");
    /** Any warehouse work (ActivityStatus: last activity / went quiet). */
    public static final List<String> ACTIVITY_EVENTS = List.of("received", "scan", "pack", "handover",
            "handed_to_courier", "return_received", "restock", "adjusted", "unpacked", "unscan");

    private final JdbcTemplate jdbc;

    public MerchantFacts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A store row; {@code shopDomain} never leaves the job's memory (the snapshot keeps the id only). */
    public record Store(UUID id, String shopDomain, String status, Instant disconnectedAt, Instant reconnectedAt,
                        String disconnectReason) {}

    /** The last-30-days order numbers (the costly part — left out for a flagged tenant, see SnapshotTiers). */
    public record Orders30(long lines, long trackedLines, long shipped, long packed) {}

    /**
     * {@code orders30} is null when only the core was read ({@link #readCore}). {@code lastOrderAt}: the newest
     * merchant order's placed_at (the snapshot's activity signal). {@code ownerEmail / ownerPhone} are raw — they go
     * only to the job's in-memory directory (masked + hashed there), never into the snapshot.
     */
    public record Facts(boolean demo, boolean simulated, boolean genericCourier, List<String> couriers,
                        List<Store> stores, long pieces, Instant lastActivityAt, Instant lastPackingAt,
                        Instant lastOrderAt, Orders30 orders30, long openPortalRequests,
                        UUID ownerUserId, String ownerEmail, String ownerPhone) {
        public long lines30() { return orders30 == null ? 0 : orders30.lines(); }
        public long trackedLines30() { return orders30 == null ? 0 : orders30.trackedLines(); }
        public long shipped30() { return orders30 == null ? 0 : orders30.shipped(); }
        public long packed30() { return orders30 == null ? 0 : orders30.packed(); }
    }

    /** Owner + stores only — fills the snapshot job's in-memory directory for a tenant that isn't due. */
    public record Identity(UUID ownerUserId, String ownerEmail, String ownerPhone, List<Store> stores) {}

    /** Everything (the Merchants row as A3 computed it live). */
    @Transactional(readOnly = true)
    public Facts read(UUID tenantId) {
        return read(tenantId, true);
    }

    /** Everything but the last-30-days order numbers (a flagged tenant). */
    @Transactional(readOnly = true)
    public Facts readCore(UUID tenantId) {
        return read(tenantId, false);
    }

    @Transactional(readOnly = true)
    public Identity readIdentity(UUID tenantId) {
        check(tenantId);
        Map<String, Object> owner = owner(tenantId);
        return new Identity(owner == null ? null : (UUID) owner.get("id"),
                owner == null ? null : (String) owner.get("email"), owner == null ? null : (String) owner.get("phone"),
                stores(tenantId));
    }

    private void check(UUID tenantId) {
        if (!tenantId.equals(TenantContext.get())) throw new IllegalStateException("tenant context mismatch");
        jdbc.execute(AdminTenantLoop.STATEMENT_TIMEOUT_SQL);
    }

    private Facts read(UUID tenantId, boolean withOrders30) {
        check(tenantId);
        Map<String, Object> t = AdminTimings.time("merchants.tenant", () -> jdbc.queryForMap("""
                SELECT t.is_demo, COALESCE(t.generic_courier_enabled, false) AS generic,
                       EXISTS (SELECT 1 FROM tenant_courier_simulation s WHERE s.tenant_id = t.id) AS simulated,
                       (SELECT COUNT(*) FROM pieces p WHERE p.tenant_id = t.id) AS pieces,
                       (SELECT max(m) FROM unnest(?::text[]) et,
                               LATERAL (SELECT max(pe.occurred_at) AS m FROM piece_events pe
                                         WHERE pe.tenant_id = t.id AND pe.event_type = et) x) AS last_activity,
                       (SELECT max(m) FROM unnest(?::text[]) et,
                               LATERAL (SELECT max(pe.occurred_at) AS m FROM piece_events pe
                                         WHERE pe.tenant_id = t.id AND pe.event_type = et) x) AS last_packing,
                       (SELECT COUNT(*) FROM return_requests r WHERE r.tenant_id = t.id
                           AND r.status IN ('requested', 'approved', 'pickup_booked', 'received', 'refund_pending'))
                           AS open_requests,
                       (SELECT max(o.placed_at) FROM merchant_orders o WHERE o.tenant_id = t.id) AS last_order
                  FROM tenants t WHERE t.id = ?""",
                ACTIVITY_EVENTS.toArray(new String[0]), PACKING_EVENTS.toArray(new String[0]), tenantId));

        Orders30 orders30 = withOrders30 ? orders30(tenantId) : null;
        List<String> couriers = AdminTimings.time("merchants.couriers", () -> jdbc.queryForList("""
                SELECT provider::text FROM courier_accounts WHERE tenant_id = ? AND status = 'active' ORDER BY provider""",
                String.class, tenantId));
        List<Store> stores = stores(tenantId);
        Map<String, Object> owner = owner(tenantId);

        return new Facts(Boolean.TRUE.equals(t.get("is_demo")), Boolean.TRUE.equals(t.get("simulated")),
                Boolean.TRUE.equals(t.get("generic")), couriers, stores, num(t.get("pieces")),
                instant((Timestamp) t.get("last_activity")), instant((Timestamp) t.get("last_packing")),
                instant((Timestamp) t.get("last_order")), orders30, num(t.get("open_requests")),
                owner == null ? null : (UUID) owner.get("id"),
                owner == null ? null : (String) owner.get("email"),
                owner == null ? null : (String) owner.get("phone"));
    }

    private Orders30 orders30(UUID tenantId) {
        Map<String, Object> o = AdminTimings.time("merchants.orders30", () -> jdbc.queryForMap("""
                WITH recent AS (
                    SELECT o.id FROM merchant_orders o
                     WHERE o.tenant_id = ? AND o.placed_at >= now() - interval '30 days'
                       AND o.external_id NOT LIKE 'internal:%' AND o.status <> 'cancelled'),
                packed AS (
                    SELECT DISTINCT pe.order_id FROM piece_events pe
                     WHERE pe.tenant_id = ? AND pe.event_type = 'pack' AND pe.occurred_at >= now() - interval '45 days'
                       AND pe.order_id IS NOT NULL),
                shipped AS (
                    SELECT r.id FROM recent r
                     WHERE EXISTS (SELECT 1 FROM shipments s WHERE s.order_id = r.id AND s.tenant_id = ?
                                     AND s.shipment_leg = 'forward' AND s.internal_state NOT IN ('created', 'cancelled')))
                SELECT (SELECT COUNT(*) FROM order_items oi JOIN recent r ON r.id = oi.order_id WHERE oi.tenant_id = ?) AS lines,
                       (SELECT COUNT(*) FROM order_items oi JOIN recent r ON r.id = oi.order_id
                         WHERE oi.tenant_id = ? AND EXISTS (SELECT 1 FROM allocations a WHERE a.order_item_id = oi.id)) AS tracked,
                       (SELECT COUNT(*) FROM shipped) AS shipped,
                       (SELECT COUNT(*) FROM shipped s JOIN packed p ON p.order_id = s.id) AS packed""",
                tenantId, tenantId, tenantId, tenantId, tenantId));
        return new Orders30(num(o.get("lines")), num(o.get("tracked")), num(o.get("shipped")), num(o.get("packed")));
    }

    private List<Store> stores(UUID tenantId) {
        return AdminTimings.time("merchants.stores", () -> jdbc.query("""
                SELECT id, shop_domain, status::text AS status, disconnected_at, reconnected_at, disconnect_reason
                  FROM stores WHERE tenant_id = ? ORDER BY shop_domain""",
                (rs, i) -> new Store(rs.getObject("id", UUID.class), rs.getString("shop_domain"), rs.getString("status"),
                        instant(rs.getTimestamp("disconnected_at")), instant(rs.getTimestamp("reconnected_at")),
                        rs.getString("disconnect_reason")), tenantId));
    }

    private Map<String, Object> owner(UUID tenantId) {
        List<Map<String, Object>> owner = AdminTimings.time("merchants.owner", () -> jdbc.queryForList("""
                SELECT id, email, phone FROM users WHERE tenant_id = ? AND role = 'owner' AND active
                 ORDER BY created_at, id LIMIT 1""", tenantId));
        return owner.isEmpty() ? null : owner.get(0);
    }

    static long num(Object o) {
        return o == null ? 0 : ((Number) o).longValue();
    }

    static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
