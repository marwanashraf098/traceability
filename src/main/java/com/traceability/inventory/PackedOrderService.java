package com.traceability.inventory;

import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Unpack-order S2 (approved 2026-10-31) — the "Packed, not picked up" list on Pick &amp; Pack, both packing
 * modes. An order is on it while it is packed and still physically in the warehouse:
 * {@link #IN_WAREHOUSE_SQL}, THE one definition (FulfillService.unpackOrder's guards agree with it,
 * UnpackOrderTest pins that).
 *
 * orders.status alone can't say it: it never moves past 'awaiting_pickup' (a closed pickup session moves the
 * pieces to with_courier and leaves the order status) — so the pieces and the forward leg's history decide.
 * Read-only; RLS scopes it.
 */
@Service
public class PackedOrderService {

    /**
     * The order is cancelled — or being cancelled — Traced or Shopify side (ClickUp 123ru7v3m7g, approved 2026-11-30):
     * status 'cancelled', a cancel flagged on a packed order (cancel_requested_at — FulfillService.cancelOrder), a
     * Shopify cancel flagged while in flight (shopify_cancel_requested_at), or Shopify's own cancelled_at on the stored
     * order. THE one definition for the packed list's 'cancelled' reason, the pickup scan / close refusal
     * (PickupSessionService) and unpackOrder's end state. Alias {@code o}; NULL-safe.
     */
    public static final String ORDER_CANCELLED_SQL =
        "(o.status = 'cancelled'::order_status OR o.cancel_requested_at IS NOT NULL " +
        " OR o.shopify_cancel_requested_at IS NOT NULL OR (o.raw ->> 'cancelled_at') IS NOT NULL)";

    /**
     * Packed and still in the warehouse — needs an orders alias {@code o}:
     * status packed / awaiting_pickup / self_pickup_pending — or 'cancelled' while packed pieces are still here (an
     * order cancelled before 2026-11-30's cancelOrder fix: status 'cancelled' with its pieces left packed) —, the
     * forward leg never moved past 'created' (history, like the ALREADY_SHIPPED guard), at least one packed
     * allocation whose piece is packed / awaiting_pickup, and none whose piece left custody. A cancelled /
     * cancel-requested order IS listed (reason 'cancelled', {@link #ORDER_CANCELLED_SQL}): Unpack is how its pieces
     * get back on the shelf. It stays out of pickup (PickupSessionService refuses it) and of the pick queue.
     */
    public static final String IN_WAREHOUSE_SQL =
        "o.status IN ('packed', 'awaiting_pickup', 'self_pickup_pending', 'cancelled') " +
        "AND NOT " + OrderLineFreeze.shippedPastCreatedSql("o.id", "o.tenant_id") + " " +
        "AND EXISTS (SELECT 1 FROM allocations a_iw JOIN order_items oi_iw ON oi_iw.id = a_iw.order_item_id " +
        "            JOIN pieces p_iw ON p_iw.id = a_iw.piece_id " +
        "            WHERE oi_iw.order_id = o.id AND oi_iw.tenant_id = o.tenant_id AND a_iw.status = 'packed' " +
        "              AND p_iw.status IN ('packed', 'awaiting_pickup')) " +
        "AND NOT EXISTS (SELECT 1 FROM allocations a_lc JOIN order_items oi_lc ON oi_lc.id = a_lc.order_item_id " +
        "            JOIN pieces p_lc ON p_lc.id = a_lc.piece_id " +
        "            WHERE oi_lc.order_id = o.id AND oi_lc.tenant_id = o.tenant_id AND a_lc.status = 'packed' " +
        "              AND p_lc.status::text IN (" + OrderLineFreeze.leftCustodySqlList() + ")) ";

    /** The order's NEWEST forward leg was deleted in Bosta (confirmed) — alias {@code o}. Same leg as the list's reason. */
    public static final String NEWEST_LEG_DELETED_SQL =
        "EXISTS (SELECT 1 FROM shipments s_nd WHERE s_nd.order_id = o.id AND s_nd.tenant_id = o.tenant_id " +
        "        AND " + OrderLineFreeze.newestForwardLegSql("s_nd") + " AND s_nd.provider_deleted_at IS NOT NULL)";

    /**
     * Packed, still here, and it can't go to the courier: cancelled, or its waybill was deleted in Bosta (ClickUp
     * 123ru7v3m7g). THE rule for the guided_unpack alert (Needs attention, Overview) — the rows the packed list marks
     * with a reason, plus the pre-2026-11-30 rule (a cancel requested on a packed order). Alias {@code o}.
     */
    public static final String NEEDS_UNPACK_SQL =
        "((" + IN_WAREHOUSE_SQL + " AND (" + ORDER_CANCELLED_SQL + " OR " + NEWEST_LEG_DELETED_SQL + ")) " +
        // The guided_unpack rule before 2026-11-30, kept whole so no alert that fired before stops firing.
        " OR (o.cancel_requested_at IS NOT NULL AND o.status IN ('packed'::order_status, 'self_pickup_pending'::order_status)))";

    // ── Repack needed (ClickUp 123ru7v2cc2, approved 2026-12-01) ─────────────────────────────────────────────────

    /**
     * The order's packed pieces are physically here, decided from the pieces and the waybill, NEVER from orders.status
     * (BRK-47705-EG: status 'awaiting_pickup', its piece released and packed for another order, waybill delivered —
     * not here). Alias {@code o}: nothing of the order ever left ({@link OrderLineFreeze#frozenSql}: no forward-leg
     * movement, no packed piece out of custody, no piece ever left with the order) and at least one packed allocation
     * whose piece is packed / awaiting_pickup.
     */
    public static final String PACKED_HERE_SQL =
        "(NOT " + OrderLineFreeze.frozenSql("o.id", "o.tenant_id") + " " +
        " AND EXISTS (SELECT 1 FROM allocations a_ph JOIN order_items oi_ph ON oi_ph.id = a_ph.order_item_id " +
        "             JOIN pieces p_ph ON p_ph.id = a_ph.piece_id " +
        "             WHERE oi_ph.order_id = o.id AND oi_ph.tenant_id = o.tenant_id AND a_ph.status = 'packed' " +
        "               AND p_ph.status IN ('packed', 'awaiting_pickup')))";

    /**
     * One row per needed unit-count / packed piece of order {@code orderExpr}: (variant_id, need, box). Needed = the
     * order's CURRENT line quantities (orders/updated keeps them current while the order isn't frozen), only lines
     * Traced tracks: a catalog variant with at least one piece in this tenant — a line with no variant, or a variant
     * Traced has never had a piece of, is left out. Box = every packed allocation's PIECE variant (what is really in
     * the parcel). Packed pieces always have a tracked variant, so untracked lines are left out on both sides.
     */
    /**
     * A variant Traced manages for the tenant — what a box is compared on. Traced has had a piece of it, or it is
     * stocked at the Traced Main Warehouse location in Shopify (the analytics read pass / inventory_levels webhook,
     * {@code variant_shopify_levels}) and is not a gift card (the receiving import's gift-card test). The schema has no
     * "inventory tracked" flag: Shopify's inventory_management is not stored on any prod variant (2026-12-01).
     */
    static String trackedVariantSql(String variantExpr, String tenantExpr) {
        return "(EXISTS (SELECT 1 FROM pieces pv_tv WHERE pv_tv.tenant_id = " + tenantExpr +
               "         AND pv_tv.variant_id = " + variantExpr + ") " +
               " OR (" + stockedAtTracedLocationSql(variantExpr, tenantExpr) + " " +
               "     AND NOT EXISTS (SELECT 1 FROM variants v_tv JOIN products pr_tv ON pr_tv.id = v_tv.product_id " +
               "             WHERE v_tv.id = " + variantExpr + " AND v_tv.tenant_id = " + tenantExpr +
               "               AND (pr_tv.raw ->> 'gift_card' = 'true' OR pr_tv.raw ->> 'isGiftCard' = 'true' " +
               "                    OR lower(btrim(coalesce(pr_tv.raw ->> 'product_type', ''))) = 'gift card'))))";
    }

    /**
     * READ-ONLY, the repack-needed tracked-line check — never writes Shopify inventory. The variant is stocked at the
     * Traced Main Warehouse location in Shopify: a {@code variant_shopify_levels} row (analytics slice-10 read pass /
     * inventory_levels webhook) at the fulfillment location's numeric id. The ONLY place outside the analytics package
     * that reads that table (ShopifyInventoryReadGuardTest allows exactly this file, for exactly this table).
     */
    private static String stockedAtTracedLocationSql(String variantExpr, String tenantExpr) {
        return "EXISTS (SELECT 1 FROM variant_shopify_levels l_tv JOIN locations lo_tv " +
               "        ON lo_tv.tenant_id = l_tv.tenant_id AND lo_tv.is_fulfillment = true " +
               "       AND lo_tv.shopify_location_id IS NOT NULL " +
               "       AND regexp_replace(lo_tv.shopify_location_id, '^.*/', '') = l_tv.location_id " +
               "        WHERE l_tv.variant_id = " + variantExpr + " AND l_tv.tenant_id = " + tenantExpr + ")";
    }

    static String contentsRowsSql(String orderExpr, String tenantExpr) {
        return "SELECT oi_rn.order_id, oi_rn.variant_id, oi_rn.quantity::bigint AS need, 0::bigint AS box " +
               "FROM order_items oi_rn WHERE oi_rn.order_id = " + orderExpr + " AND oi_rn.tenant_id = " + tenantExpr + " " +
               "  AND oi_rn.variant_id IS NOT NULL AND oi_rn.quantity > 0 " +
               "  AND " + trackedVariantSql("oi_rn.variant_id", "oi_rn.tenant_id") + " " +
               "UNION ALL " +
               "SELECT oi_rb.order_id, p_rb.variant_id, 0::bigint, 1::bigint " +
               "FROM order_items oi_rb JOIN allocations a_rb ON a_rb.order_item_id = oi_rb.id AND a_rb.status = 'packed' " +
               "JOIN pieces p_rb ON p_rb.id = a_rb.piece_id " +
               "WHERE oi_rb.order_id = " + orderExpr + " AND oi_rb.tenant_id = " + tenantExpr;
    }

    /** The parcel's tracked contents differ from the order's tracked lines, by variant (alias {@code o}). */
    public static final String CONTENTS_DIFFER_SQL =
        "EXISTS (SELECT 1 FROM (" + contentsRowsSql("o.id", "o.tenant_id") + ") c_rn " +
        "        GROUP BY c_rn.variant_id HAVING sum(c_rn.need) <> sum(c_rn.box))";

    /** Everything in {@link #REPACK_NEEDED_SQL} but the freeze check (single-order callers use OrderLineFreeze.isFrozen). */
    static final String REPACK_NEEDED_UNFROZEN_SQL =
        "(NOT " + ORDER_CANCELLED_SQL + " AND NOT " + NEWEST_LEG_DELETED_SQL + " " +
        // Never a Shopify-native exchange shadow order, never a Lookup exchange's replacement (reserved, never picked).
        " AND o.external_id NOT LIKE '" + ShopifyShadowOrders.PREFIX + "%' " +
        " AND NOT EXISTS (SELECT 1 FROM return_requests rr_lx WHERE rr_lx.replacement_order_id = o.id " +
        "                 AND rr_lx.tenant_id = o.tenant_id AND rr_lx.origin = 'lookup') " +
        " AND EXISTS (SELECT 1 FROM allocations a_ph JOIN order_items oi_ph ON oi_ph.id = a_ph.order_item_id " +
        "             JOIN pieces p_ph ON p_ph.id = a_ph.piece_id " +
        "             WHERE oi_ph.order_id = o.id AND oi_ph.tenant_id = o.tenant_id AND a_ph.status = 'packed' " +
        "               AND p_ph.status IN ('packed', 'awaiting_pickup')) " +
        " AND " + CONTENTS_DIFFER_SQL + ")";

    /**
     * THE "repack needed" rule (alias {@code o}): packed and really here ({@link #PACKED_HERE_SQL}), the parcel's
     * tracked contents no longer match the order's tracked lines ({@link #CONTENTS_DIFFER_SQL}), and the order is not
     * cancelled / its waybill not deleted (those already say "unpack" — guided_unpack), not a shadow order, not a
     * Lookup replacement. Clears by itself: unpack (allocations released), a repack that matches, an edit reverted in
     * Shopify, or the parcel leaving. Read by the packed list's 'repack' reason, the repack_needed alert, the Pick &amp;
     * Pack banner and the worker unpack gate. Set-based readers start from {@link #PACKED_ORDER_IDS_SQL}.
     */
    public static final String REPACK_NEEDED_SQL =
        "(" + REPACK_NEEDED_UNFROZEN_SQL + " AND NOT " + OrderLineFreeze.frozenSql("o.id", "o.tenant_id") + ")";

    /**
     * The tenant's orders with a packed piece on the shelf right now (one '?' = tenant) — the small set every
     * set-based repack reader starts from, so the per-order rule never runs over the tenant's whole order history.
     * Every {@link #IN_WAREHOUSE_SQL} order is in it.
     */
    static final String PACKED_ORDER_IDS_SQL =
        "SELECT oi_pk.order_id FROM pieces p_pk " +
        "JOIN allocations a_pk ON a_pk.piece_id = p_pk.id AND a_pk.status = 'packed' " +
        "JOIN order_items oi_pk ON oi_pk.id = a_pk.order_item_id " +
        "WHERE p_pk.tenant_id = ? AND p_pk.status IN ('packed', 'awaiting_pickup')";

    /**
     * The order's open pickup session holding one of its shipments, if any — LATERAL on {@code o}, alias
     * {@code ops}, columns pickup_id, scheduled_date, scheduled_time_slot. A Bosta-scheduled pickup row
     * (session_status 'closed' from the start) moves no pieces and is not one.
     */
    static final String OPEN_PICKUP_SESSION_LATERAL =
        "LEFT JOIN LATERAL ( " +
        "    SELECT pu.id AS pickup_id, pu.scheduled_date, pu.scheduled_time_slot " +
        "    FROM pickup_shipments ps " +
        "    JOIN pickups pu ON pu.id = ps.pickup_id AND pu.tenant_id = ps.tenant_id " +
        "    JOIN shipments sh ON sh.id = ps.shipment_id AND sh.tenant_id = ps.tenant_id " +
        "    WHERE sh.order_id = o.id AND sh.tenant_id = o.tenant_id AND pu.session_status = 'open' " +
        // UUIDv4 is not time-ordered — order by created_at, never id (see CLAUDE.md invariant)
        "    ORDER BY pu.created_at DESC, pu.id DESC LIMIT 1 " +
        ") ops ON true ";

    public record PackedOrderRow(UUID orderId, String orderNumber, String customerName, String status,
                                 boolean selfPickup, String trackingNumber, String courier, String carrierName,
                                 Instant packedAt, String packedByName, int pieces,
                                 UUID pickupSessionId, LocalDate pickupDate, String pickupTimeSlot,
                                 boolean editConflict, boolean codMismatch, BigDecimal bostaCod, BigDecimal orderCod,
                                 String reason,
                                 // Repack needed only: what the parcel has vs what the order needs now. Absent otherwise,
                                 // so every other row's JSON is unchanged.
                                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                 RepackNeeded.Change repackChange) {}

    /** Why a packed order can't go to the courier: cancelled | waybill_deleted | repack (else null). */
    public static final String REASON_CANCELLED = "cancelled";
    public static final String REASON_WAYBILL_DELETED = "waybill_deleted";
    /** Edited in Shopify after packing: the parcel's contents no longer match the order ({@link #REPACK_NEEDED_SQL}). */
    public static final String REASON_REPACK = "repack";

    private final JdbcTemplate jdbc;

    public PackedOrderService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Packed, not picked up — newest pack first. */
    @Transactional(readOnly = true)
    public List<PackedOrderRow> list() {
        return list(null);
    }

    /** {@link #list()} filtered by the Fulfill search (S5) — same predicate, exact matches first. null = everything. */
    @Transactional(readOnly = true)
    public List<PackedOrderRow> list(FulfillSearch search) {
        UUID tenantId = TenantContext.require();
        List<Object> binds = new java.util.ArrayList<>();
        binds.add(tenantId);
        binds.add(tenantId);
        if (search != null) { binds.addAll(search.matchBinds()); binds.addAll(search.rankBinds()); }
        List<PackedOrderRow> rows = jdbc.query(
            "SELECT o.id AS order_id, o.number, o.customer_name, o.status::text AS status, o.is_self_pickup, " +
            "       o.payment_method::text AS payment_method, o.cod_amount AS order_cod, " +
            "       (o.shopify_edit_conflict_at IS NOT NULL) AS edit_conflict, " +
            "       s.tracking_number, s.provider, s.carrier_name, s.cod_amount AS leg_cod, " +
            "       pk.pieces, pe.created_at AS packed_at, pe.packed_by, " +
            "       ops.pickup_id, ops.scheduled_date, ops.scheduled_time_slot, " +
            "       CASE WHEN " + ORDER_CANCELLED_SQL + " THEN '" + REASON_CANCELLED + "' " +
            "            WHEN s.provider_deleted_at IS NOT NULL THEN '" + REASON_WAYBILL_DELETED + "' " +
            "            WHEN " + REPACK_NEEDED_SQL + " THEN '" + REASON_REPACK + "' END AS reason " +
            "FROM warehouse_orders o " +
            // The newest forward leg (UUIDv4 is not time-ordered — created_at, id only as the tie-break).
            "LEFT JOIN LATERAL ( " +
            "    SELECT fs.tracking_number, fs.provider::text AS provider, fs.carrier_name, fs.cod_amount, fs.provider_deleted_at " +
            "    FROM shipments fs WHERE fs.order_id = o.id AND fs.tenant_id = o.tenant_id AND fs.shipment_leg = 'forward' " +
            "    ORDER BY fs.created_at DESC, fs.id DESC LIMIT 1 " +
            ") s ON true " +
            "LEFT JOIN LATERAL ( " +
            "    SELECT COUNT(*)::int AS pieces FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id " +
            "    WHERE oi.order_id = o.id AND oi.tenant_id = o.tenant_id AND a.status = 'packed' " +
            ") pk ON true " +
            // Latest pack: the newest 'pack' piece event of the order (bigserial id only as the tie-break).
            "LEFT JOIN LATERAL ( " +
            "    SELECT e.created_at, u.name AS packed_by FROM piece_events e LEFT JOIN users u ON u.id = e.actor_user_id " +
            "    WHERE e.order_id = o.id AND e.tenant_id = o.tenant_id AND e.event_type = 'pack' " +
            "    ORDER BY e.created_at DESC, e.id DESC LIMIT 1 " +
            ") pe ON true " +
            OPEN_PICKUP_SESSION_LATERAL +
            // Starts from the orders with a packed piece on the shelf (every IN_WAREHOUSE_SQL order is one), then the
            // status-based rule — or the status-free repack rule (ClickUp 123ru7v2cc2).
            "WHERE o.tenant_id = ? AND o.id IN (" + PACKED_ORDER_IDS_SQL + ") " +
            "  AND ((" + IN_WAREHOUSE_SQL + ") OR " + REPACK_NEEDED_SQL + ") " +
            (search == null ? "" : "AND " + search.matchSql("o") + " ") +
            "ORDER BY " + (search == null ? "" : search.rankSql("o") + ", ") + "pe.created_at DESC NULLS LAST, o.number ASC",
            (rs, i) -> {
                String provider = rs.getString("provider");
                BigDecimal legCod = rs.getBigDecimal("leg_cod");
                BigDecimal orderCod = rs.getBigDecimal("order_cod");
                // Bosta legs only (a generic courier's COD isn't Traced's to compare), COD orders only.
                boolean mismatch = "bosta".equals(provider) && "cod".equals(rs.getString("payment_method"))
                    && legCod != null && orderCod != null && legCod.compareTo(orderCod) != 0;
                Timestamp packedAt = rs.getTimestamp("packed_at");
                java.sql.Date pickupDate = rs.getDate("scheduled_date");
                return new PackedOrderRow(
                    rs.getObject("order_id", UUID.class), rs.getString("number"), rs.getString("customer_name"),
                    rs.getString("status"), rs.getBoolean("is_self_pickup"),
                    rs.getString("tracking_number"), provider, rs.getString("carrier_name"),
                    packedAt == null ? null : packedAt.toInstant(), rs.getString("packed_by"), rs.getInt("pieces"),
                    rs.getObject("pickup_id", UUID.class), pickupDate == null ? null : pickupDate.toLocalDate(),
                    rs.getString("scheduled_time_slot"), rs.getBoolean("edit_conflict"),
                    mismatch, mismatch ? legCod : null, mismatch ? orderCod : null, rs.getString("reason"), null);
            },
            binds.toArray());
        List<UUID> repack = rows.stream().filter(r -> REASON_REPACK.equals(r.reason())).map(PackedOrderRow::orderId).toList();
        if (repack.isEmpty()) return rows;
        java.util.Map<UUID, RepackNeeded.Change> changes = RepackNeeded.changes(jdbc, tenantId, repack);
        return rows.stream().map(r -> !REASON_REPACK.equals(r.reason()) ? r : new PackedOrderRow(
            r.orderId(), r.orderNumber(), r.customerName(), r.status(), r.selfPickup(), r.trackingNumber(), r.courier(),
            r.carrierName(), r.packedAt(), r.packedByName(), r.pieces(), r.pickupSessionId(), r.pickupDate(),
            r.pickupTimeSlot(), r.editConflict(), r.codMismatch(), r.bostaCod(), r.orderCod(), r.reason(),
            changes.get(r.orderId()))).toList();
    }

    /** Pick &amp; Pack banner (ClickUp 123ru7v2cc2): the tenant's repack-needed orders, oldest first. */
    @Transactional(readOnly = true)
    public RepackNeeded.Summary repackNeeded() {
        UUID tenantId = TenantContext.require();
        List<RepackNeeded.Order> orders = RepackNeeded.list(jdbc, tenantId);
        return new RepackNeeded.Summary(orders.size(), orders);
    }
}
