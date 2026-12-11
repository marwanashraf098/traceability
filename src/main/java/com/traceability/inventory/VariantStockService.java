package com.traceability.inventory;

import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PHASE 0/committed-over-counting fix — the ONE place committed/available/on_hand are
 * derived per variant. {@code CatalogController}, {@code InventoryStockController}, and
 * any future stock-breakdown endpoint MUST call this rather than re-deriving the
 * numbers — no second path.
 *
 * <p><b>committed(variant)</b> = SUM over PICKABLE order lines of
 * {@code MAX(0, order_item.quantity - active_allocations_on_that_line)}, where
 * "pickable" is {@link FulfillService#PICKABLE_SHIPMENT_GATE} — the EXACT SAME gate the
 * Fulfill/Pick&Pack queue uses (shared field, not a forked copy), MINUS that class's
 * {@code placed_at} lookback window (a queue-only UX filter — see below).
 *
 * <p>PHASE 0 fixed the first bug: the original formula filtered on
 * {@code orders.status IN (...,'packed','awaiting_pickup')}, but nothing in the codebase
 * ever advances {@code orders.status} past 'awaiting_pickup' for a courier-fulfilled
 * order, so a packed/shipped/delivered order stayed "committed" forever. The Phase 0 fix
 * narrowed to {@code orders.status = 'new'} alone (the only pre-pack value ever written)
 * plus netting against active allocations.
 *
 * <p>That fix was still wrong, proven on live pilot data (The Snouts tenant, 2026-08):
 * {@code orders.status = 'new'} is necessary but not sufficient. An order AWB-linked to
 * Bosta advances to {@code 'awaiting_pickup'} — fine, Phase 0 already excludes that — but
 * {@code orders.status} can ALSO simply never move at all for orders that were never
 * picked in Traced in the first place: an order whose Shopify webhook never triggered a
 * pack (e.g. fulfilled directly in Shopify, bypassing Traced/Bosta entirely — see the
 * committed-over-counting diagnosis: there is no {@code orders/fulfilled} webhook handler
 * at all) sits at {@code 'new'} indefinitely with its {@code shipments.internal_state}
 * showing 'delivered'/'returned'/'with_courier' — the shipment progressed, but nothing
 * ever touches {@code orders.status} for it because Traced's own pack flow never ran. 40
 * of 45 units counted for one live variant were exactly this: real orders, correctly
 * still 'new', but with a forward shipment already delivered/returned/in-transit — not
 * open backlog by any operational definition. The fix: require the SAME shipment-state
 * gate the queue already uses (self-pickup, OR latest forward shipment
 * {@code internal_state = 'created'}) — an order isn't "open demand" just because
 * {@code orders.status} says 'new'; it has to actually be sitting pre-shipment.
 *
 * <p>The lookback window ({@code FulfillService}'s {@code placed_at} filter) is
 * deliberately NOT reused here — that's a Pick & Pack display filter (don't clutter the
 * queue with ancient orders), not a fact about whether the order still owes its customer
 * stock. A genuinely open order placed 45 days ago is still committed.
 *
 * <p>Subtracting active allocations (not just checking order status) also fixes a
 * second, smaller gap: a piece scanned to an order (allocation status='active') already
 * satisfies that unit of demand even before the order is packed — counting it as still-
 * committed until pack would double-cover the same unit (once as a reserved piece, once
 * as demand).
 *
 * <p><b>on_hand(variant)</b> = COUNT(pieces WHERE status='available' AND at an
 * is_fulfillment location). Reserved/packed/beyond pieces are NOT in this number —
 * once a piece is reserved it already exists to satisfy demand (committed already
 * dropped for that line) and is surfaced separately in the per-status breakdown, not
 * folded into these three numbers.
 *
 * <p><b>available(variant)</b> = on_hand - committed. NOT floored at zero — a
 * negative value is a genuine short (promised more than is physically on hand) and
 * must stay visible, not hidden by clamping.
 */
@Service
public class VariantStockService {

    private final JdbcTemplate jdbc;

    public VariantStockService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record VariantStock(long committed, long available, long onHand) {}

    private static final VariantStock ZERO = new VariantStock(0, 0, 0);

    // Binds tenantId TWICE, in this order: (1) the allocations subquery's own filter,
    // (2) FulfillService.PICKABLE_SHIPMENT_GATE's "WHERE o.tenant_id = ?" — the gate is
    // appended verbatim, not re-typed, so this query can never drift from what the
    // Fulfill queue actually shows as pickable.
    private static final String COMMITTED_SQL = """
        SELECT oi.variant_id,
               SUM(GREATEST(oi.quantity - COALESCE(alloc.active_count, 0), 0)) AS committed
        FROM warehouse_orders o
        JOIN order_items oi ON oi.order_id = o.id
        LEFT JOIN (
            SELECT a.order_item_id, COUNT(*) AS active_count
            FROM allocations a
            WHERE a.tenant_id = ? AND a.status = 'active'
            GROUP BY a.order_item_id
        ) alloc ON alloc.order_item_id = oi.id
        """ + FulfillService.PICKABLE_SHIPMENT_GATE + """
          AND o.external_id NOT LIKE 'internal:shopify-exchange:%'
        GROUP BY oi.variant_id
        """;

    /**
     * S3b — a Shopify-native exchange shadow order's replacement is committed from the return's APPROVAL, by count:
     * the shadow's live lines (order_items.quantity = what Traced still has to send, ShopifyShadowOrders) minus their
     * active allocations, while the shadow is in a reserving status ({@link ShopifyShadowOrders#LIVE_STATUSES_SQL}) —
     * no courier leg needed, on_hold ignored (a held exchange keeps its piece aside). Never a pinned piece, never a
     * Shopify write. The pickable gate above excludes the prefix, so no unit is counted twice. Binds tenantId twice.
     */
    private static final String SHADOW_COMMITTED_SQL = """
        SELECT oi.variant_id,
               SUM(GREATEST(oi.quantity - COALESCE(alloc.active_count, 0), 0)) AS committed
        FROM warehouse_orders o
        JOIN order_items oi ON oi.order_id = o.id AND oi.tenant_id = o.tenant_id
        LEFT JOIN (
            SELECT a.order_item_id, COUNT(*) AS active_count
            FROM allocations a
            WHERE a.tenant_id = ? AND a.status = 'active'
            GROUP BY a.order_item_id
        ) alloc ON alloc.order_item_id = oi.id
        WHERE o.tenant_id = ?
          AND o.external_id LIKE 'internal:shopify-exchange:%'
          AND o.status::text IN """ + ShopifyShadowOrders.LIVE_STATUSES_SQL + """

        GROUP BY oi.variant_id
        HAVING SUM(GREATEST(oi.quantity - COALESCE(alloc.active_count, 0), 0)) > 0
        """;

    /**
     * R4 (V287) — a held exchange's replacement is committed from SUBMIT (Traced put it aside in Shopify at the Traced
     * Main location): one unit per still-coming item of a request marked {@code shopify_exchange_hold} that Traced
     * hasn't released (or released only to hold it again with a fresh return — merge, add item, re-approval), in
     * requested / approved / pickup_booked / received, until the replacement ORDER is itself
     * counted — it has a forward leg (the pickable gate above) or an allocation (a Lookup exchange's reserved piece);
     * an approved generic exchange still waiting for its waybill keeps counting here. Never twice. Absent for every
     * request made with the R4 switch off. Binds tenantId once.
     */
    static final String HOLD_COMMITTED_SQL = """
        SELECT i.replacement_variant_id AS variant_id, COUNT(*) AS committed
        FROM return_request_items i
        JOIN return_requests rr ON rr.id = i.request_id AND rr.tenant_id = i.tenant_id
        WHERE rr.tenant_id = ?
          AND rr.shopify_exchange_hold
          AND (rr.shopify_hold_released_at IS NULL
               OR EXISTS (SELECT 1 FROM return_request_events e WHERE e.tenant_id = rr.tenant_id AND e.request_id = rr.id
                            AND e.event_type = 'shopify_exchange_rehold_wanted'
                            AND e.occurred_at >= rr.shopify_hold_released_at))
          AND rr.type = 'exchange' AND rr.merged_into_request_id IS NULL
          AND rr.status::text IN ('requested', 'approved', 'pickup_booked', 'received')
          AND i.replacement_variant_id IS NOT NULL AND i.item_status <> 'not_coming'
          AND NOT EXISTS (
              SELECT 1 FROM (SELECT COALESCE(rr.replacement_order_id,
                                (SELECT x.outbound_order_id FROM exchanges x WHERE x.tenant_id = rr.tenant_id
                                   AND x.return_request_id = rr.id AND x.outbound_order_id IS NOT NULL
                                 ORDER BY x.created_at DESC LIMIT 1)) AS oid) ro
              WHERE ro.oid IS NOT NULL AND (
                    EXISTS (SELECT 1 FROM shipments s WHERE s.tenant_id = rr.tenant_id AND s.order_id = ro.oid
                              AND s.shipment_leg = 'forward')
                 OR EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id
                              AND oi.tenant_id = a.tenant_id
                            WHERE a.tenant_id = rr.tenant_id AND oi.order_id = ro.oid)))
        GROUP BY i.replacement_variant_id
        """;

    /** R4 — the units {@code requestId} itself holds (variant → count): added back when that request's own stock is checked. */
    public static Map<UUID, Long> heldByRequest(JdbcTemplate jdbc, UUID tenantId, UUID requestId) {
        Map<UUID, Long> out = new HashMap<>();
        if (requestId == null) return out;
        jdbc.query(HOLD_COMMITTED_SQL.replace("WHERE rr.tenant_id = ?", "WHERE rr.tenant_id = ? AND rr.id = ?"),
            (RowCallbackHandler) rs -> out.put(rs.getObject("variant_id", UUID.class), rs.getLong("committed")),
            tenantId, requestId);
        return out;
    }

    /**
     * R4 fix 1 (2026-12-11) — the units each held request holds itself (request → variant → count), in one query. Every
     * "is the replacement in stock for THIS request" display adds its own units back, exactly like the approve
     * re-check ({@code ReturnRequestService.replacementsInStock}); a request is never shown sold out for the stock it
     * holds itself.
     */
    public static Map<UUID, Map<UUID, Long>> heldByRequests(JdbcTemplate jdbc, UUID tenantId) {
        String sql = HOLD_COMMITTED_SQL
            .replace("SELECT i.replacement_variant_id AS variant_id, COUNT(*) AS committed",
                     "SELECT rr.id AS request_id, i.replacement_variant_id AS variant_id, COUNT(*) AS committed")
            .replace("GROUP BY i.replacement_variant_id", "GROUP BY rr.id, i.replacement_variant_id");
        if (!sql.contains("AS request_id") || !sql.contains("GROUP BY rr.id")) {
            throw new IllegalStateException("HOLD_COMMITTED_SQL changed shape");
        }
        Map<UUID, Map<UUID, Long>> out = new HashMap<>();
        jdbc.query(sql, (RowCallbackHandler) rs -> out
            .computeIfAbsent(rs.getObject("request_id", UUID.class), k -> new HashMap<>())
            .put(rs.getObject("variant_id", UUID.class), rs.getLong("committed")), tenantId);
        return out;
    }

    private static final String ON_HAND_SQL = """
        SELECT p.variant_id, COUNT(*) AS on_hand
        FROM pieces p
        WHERE p.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
          AND p.status = 'available'::piece_status
          AND p.current_location_id IN (
              SELECT id FROM locations
              WHERE tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                AND is_fulfillment = true
          )
        GROUP BY p.variant_id
        """;

    /**
     * Tenant-scoped (RLS via app_user + explicit {@code tenant_id} predicates as
     * defense-in-depth) stock triple for every variant that has either an open-line
     * commitment or on-hand available stock. A variant absent from both maps has
     * zero for all three and is not a key in the returned map — callers must default
     * missing variants via {@link #forVariant}.
     */
    @Transactional(readOnly = true)
    public Map<UUID, VariantStock> computeAll() {
        UUID tenantId = TenantContext.require();

        Map<UUID, Long> committedByVariant = new HashMap<>();
        jdbc.query(COMMITTED_SQL, (RowCallbackHandler) rs -> committedByVariant.put(
            rs.getObject("variant_id", UUID.class), rs.getLong("committed")),
            tenantId, tenantId);

        jdbc.query(SHADOW_COMMITTED_SQL, (RowCallbackHandler) rs -> committedByVariant.merge(
            rs.getObject("variant_id", UUID.class), rs.getLong("committed"), Long::sum),
            tenantId, tenantId);

        jdbc.query(HOLD_COMMITTED_SQL, (RowCallbackHandler) rs -> committedByVariant.merge(
            rs.getObject("variant_id", UUID.class), rs.getLong("committed"), Long::sum),
            tenantId);

        Map<UUID, Long> onHandByVariant = new HashMap<>();
        jdbc.query(ON_HAND_SQL, (RowCallbackHandler) rs -> onHandByVariant.put(
            rs.getObject("variant_id", UUID.class), rs.getLong("on_hand")));

        Set<UUID> variantIds = new HashSet<>();
        variantIds.addAll(committedByVariant.keySet());
        variantIds.addAll(onHandByVariant.keySet());

        Map<UUID, VariantStock> result = new HashMap<>();
        for (UUID variantId : variantIds) {
            long committed     = committedByVariant.getOrDefault(variantId, 0L);
            long onHandPieces  = onHandByVariant.getOrDefault(variantId, 0L);
            long available     = onHandPieces - committed;
            // on_hand ≡ available + committed by construction (available is defined as
            // on_hand - committed above) — assigned directly rather than re-added.
            result.put(variantId, new VariantStock(committed, available, onHandPieces));
        }
        return result;
    }

    public VariantStock forVariant(Map<UUID, VariantStock> all, UUID variantId) {
        return all.getOrDefault(variantId, ZERO);
    }
}
