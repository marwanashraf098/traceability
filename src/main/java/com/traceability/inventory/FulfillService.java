package com.traceability.inventory;

import com.traceability.account.AuditService;
import com.traceability.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.*;

@Service
public class FulfillService {

    private final JdbcTemplate    jdbc;
    private final InventoryLedger ledger;
    private final AuditService    auditService;
    private final int             lookbackDays;

    /**
     * The Bosta re-link, run after an unpack closes a waybill deleted in Bosta (BROEK BRK-48413-EG). Set by Spring
     * through {@link #setBostaRelink}; null when the service is built by hand (tests) — the unpack then only closes
     * the dead waybill and the next relink trigger (ActiveForwardLegCheckJob) links the new one.
     */
    private org.springframework.beans.factory.ObjectProvider<com.traceability.integrations.bosta.BostaRelink> bostaRelink;

    public FulfillService(JdbcTemplate jdbc,
                          InventoryLedger ledger,
                          AuditService auditService,
                          @Value("${shopify.import.lookback-days:30}") int lookbackDays) {
        this.jdbc         = jdbc;
        this.ledger       = ledger;
        this.auditService = auditService;
        this.lookbackDays = lookbackDays;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setBostaRelink(org.springframework.beans.factory.ObjectProvider<com.traceability.integrations.bosta.BostaRelink> bostaRelink) {
        this.bostaRelink = bostaRelink;
    }

    // ── Queue ─────────────────────────────────────────────────────────────────

    /**
     * Shared eligibility predicate for "is this order still actionable in the pick
     * flow" — the SAME set of orders getQueue() and getGatherList() must show,
     * extracted here so the two screens can never silently drift apart again.
     *
     * Requires the query to alias the orders table as {@code o} and to bind exactly
     * two params, in order, immediately before any additional params the caller's
     * own query needs: (1) tenantId, (2) lookbackDays.
     *
     * status IN ('new','ready_to_pick','self_pickup_pending') — 'new' is included
     * because the new→ready_to_pick confirmation flow isn't built yet, so real orders
     * sit in 'new' the whole time they're pickable; self_pickup_pending orders are
     * fully packed and only awaiting customer handover (not gatherable, but still
     * "in the queue").
     *
     * Shipment-state gate, tightened 2026-07-28 (Marawan): an order qualifies iff it is
     * self-pickup, OR its latest shipment_leg='forward' shipment has internal_state =
     * 'created'. No forward shipment AND not self-pickup ⇒ excluded — "Shipment not
     * created" means the Shopify plugin hasn't handed this order to Bosta yet, so there
     * is nothing to physically pick in Traced for it (Mode B: the plugin owns delivery
     * creation, Traced only ingests/links). Previously this read
     * "internal_state IS NULL OR = 'created'", which wrongly kept EVERY no-shipment
     * order in the queue regardless of self-pickup status.
     *
     * Self-pickup exemption keys on o.is_self_pickup (boolean column on orders), not on
     * shipment absence: self-pickup orders never get a forward shipment created by
     * design (complete() routes them straight to 'self_pickup_pending', skipping the
     * AWB-link step entirely — see complete()'s isSelfPickup branch), and
     * convertToSelfPickup() sets is_self_pickup=true in the same UPDATE as the status
     * flip, so every self_pickup_pending order already satisfies this. Confirmed
     * reliable regardless of shipment state — the exemption doesn't depend on
     * latest_shipment being NULL, so it would still hold even if a stale shipment row
     * somehow existed.
     *
     * This is the state-gate filter alone — deliberately NOT also filtered on
     * not_traced_at (see NotTracedTagger): the two mechanisms are independent so a
     * 'created'-state order that was wrongly tagged still shows up here.
     *
     * FR-EXCHANGE: an exchange's forward shipment is now created+linked at MAP time
     * (ExchangeService.map() → ShipmentLinkService.linkAtMapTime()), not at pack — so a
     * mapped exchange order already has a `'created'` forward shipment by the time it
     * would ever reach this filter. No exchange-specific disjunct is needed: the existing
     * `latest_shipment.internal_state = 'created'` clause already covers it, the exact
     * same way it already covers a normal Shopify order whose AWB was webhook-auto-
     * matched before pack (ShipmentLinkService.tryMatchDelivery() — see
     * OrderStatusDeriver's packedConfirmed javadoc for the same "shipment exists is not
     * proof of packing" invariant this relies on). An earlier pass added a redundant
     * `EXISTS(exchanges...status='mapped')` disjunct before this ordering existed; removed.
     */
    /**
     * Package-private (not private) — {@link VariantStockService} reuses this verbatim
     * for its committed(V) derivation, binding exactly one param (tenantId) immediately
     * before any of its own query's remaining params. Requires the query to alias the
     * orders table as {@code o}, same as {@link #PICKABLE_ORDERS_FILTER}.
     *
     * This is the pickable-order GATE only — status/on_hold/self-pickup-or-shipment-
     * created. It deliberately excludes the {@code placed_at} lookback window: that
     * window is a Pick & Pack UX filter (don't clutter the queue with ancient orders),
     * not a truth about whether the order still reserves stock — a genuinely open order
     * placed 45 days ago still owes its customer that unit regardless of the queue's
     * display window. {@link #PICKABLE_ORDERS_FILTER} below is this gate PLUS the
     * lookback, for the queue's own use; VariantStockService takes the gate alone.
     */
    static final String PICKABLE_SHIPMENT_GATE =
        "LEFT JOIN LATERAL ( " +
        "    SELECT internal_state " +
        "    FROM shipments " +
        "    WHERE order_id = o.id AND tenant_id = o.tenant_id " +
        "      AND shipment_leg = 'forward' " +
        // UUIDv4 is not time-ordered — order by created_at, never id (see CLAUDE.md invariant)
        "    ORDER BY created_at DESC, id DESC " +
        "    LIMIT 1 " +
        ") latest_shipment ON true " +
        "WHERE o.tenant_id = ? " +
        "  AND o.status IN ('new','ready_to_pick','self_pickup_pending') " +
        "  AND o.on_hold = false " +
        "  AND (o.is_self_pickup = true " +
        "       OR latest_shipment.internal_state = 'created') ";

    /** Queue-only UX filter — appended after {@link #PICKABLE_SHIPMENT_GATE}, binds one
     *  more param (lookbackDays) after the gate's own tenantId param. */
    private static final String PICKABLE_LOOKBACK_CLAUSE =
        "  AND o.placed_at > now() - (? * INTERVAL '1 day') ";

    /** Package-private (visibility only, S2) — {@link PackPrintBatchService} builds the
     *  "ready to print" candidate set on exactly this queue predicate. Same binding rules:
     *  alias orders as {@code o}, bind (tenantId, lookbackDays) first. */
    static final String PICKABLE_ORDERS_FILTER =
        PICKABLE_SHIPMENT_GATE + PICKABLE_LOOKBACK_CLAUSE;

    /**
     * S3c — a RELEASED Shopify-native exchange shadow order still at S3b's 'confirmed' (its status is never written
     * backward to 'new' — OrderStatusBackwardWriteGuardTest): pickable exactly like an order PICKABLE_SHIPMENT_GATE
     * admits — not on hold, self-pickup or its newest forward leg 'created' (a courier leg like any order) — while its
     * reservation is live and Shopify has released it ({@link ShopifyShadowOrders#heldSql}). Same LATERAL, same
     * binding rules (alias {@code o}, tenantId first). PICKABLE_SHIPMENT_GATE itself is untouched.
     */
    static final String SHADOW_PICKABLE_GATE =
        "LEFT JOIN LATERAL ( " +
        "    SELECT internal_state " +
        "    FROM shipments " +
        "    WHERE order_id = o.id AND tenant_id = o.tenant_id " +
        "      AND shipment_leg = 'forward' " +
        "    ORDER BY created_at DESC, id DESC " +
        "    LIMIT 1 " +
        ") latest_shipment ON true " +
        "WHERE o.tenant_id = ? " +
        "  AND o.external_id LIKE '" + ShopifyShadowOrders.PREFIX + "%' " +
        "  AND o.status = 'confirmed' " +
        "  AND o.on_hold = false " +
        "  AND (o.is_self_pickup = true " +
        "       OR latest_shipment.internal_state = 'created') " +
        "  AND " + ShopifyShadowOrders.liveShadowSql("o") + " " +
        "  AND NOT " + ShopifyShadowOrders.heldSql("o") + " ";

    /**
     * S3c — THE Pick &amp; Pack order set: {@link #PICKABLE_ORDERS_FILTER} minus held / ended shadows (a shadow Unpack put
     * back to 'new' passes the gate, so the queue drops it itself), plus released shadows at 'confirmed'
     * ({@link #SHADOW_PICKABLE_GATE} + the lookback). A subquery of order ids; binds (tenantId, lookbackDays,
     * tenantId, lookbackDays). Shared by the queue, the gather list and print batches.
     */
    static final String QUEUE_ORDER_IDS_SQL =
        "(SELECT o.id FROM warehouse_orders o " + PICKABLE_ORDERS_FILTER +
        "   AND NOT " + ShopifyShadowOrders.notPackableShadowSql("o") + " " +
        " UNION ALL " +
        " SELECT o.id FROM warehouse_orders o " + SHADOW_PICKABLE_GATE + PICKABLE_LOOKBACK_CLAUSE + ")";

    /**
     * Returns orders eligible for action — see {@link #PICKABLE_ORDERS_FILTER} for the
     * exact predicate, shared verbatim with {@link #getGatherList(Integer)}.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getQueue() {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT o.id, o.number, o.customer_name, o.customer_phone, " +
            "       o.status, o.payment_method, o.cod_amount, o.placed_at, " +
            "       o.locked_by, o.locked_at, o.is_self_pickup, " +
            // S3c: a Shopify-native exchange shadow order carries the exchange badge too.
            "       (e.id IS NOT NULL OR o.external_id LIKE '" + ShopifyShadowOrders.PREFIX + "%') AS is_exchange, " +
            "       COALESCE(SUM(oi.quantity), 0) AS total_units, " +
            "       COALESCE(( " +
            "           SELECT COUNT(*) FROM allocations a " +
            "           JOIN order_items oi2 ON oi2.id = a.order_item_id " +
            "           WHERE oi2.order_id = o.id AND a.status IN ('active','packed') " +
            "       ), 0) AS scanned_units, " +
            // S2: has the order's latest forward shipment been in any print batch? Same
            // latest-forward-shipment rule as the gate (created_at DESC, id DESC).
            "       EXISTS ( " +
            "           SELECT 1 FROM pack_print_batch_items bi " +
            "           WHERE bi.tenant_id = o.tenant_id AND bi.shipment_id = ( " +
            "               SELECT s2.id FROM shipments s2 " +
            "               WHERE s2.order_id = o.id AND s2.tenant_id = o.tenant_id " +
            "                 AND s2.shipment_leg = 'forward' " +
            "               ORDER BY s2.created_at DESC, s2.id DESC LIMIT 1) " +
            "       ) AS awb_printed " +
            "FROM warehouse_orders o " +
            "LEFT JOIN order_items oi ON oi.order_id = o.id " +
            // Badge derivation only (FR-EXCHANGE Phase 3/4 §0e) — no new orders column.
            "LEFT JOIN exchanges e ON e.outbound_order_id = o.id " +
            "WHERE o.tenant_id = ? AND o.id IN " + QUEUE_ORDER_IDS_SQL + " " +
            // warehouse_orders is a view: Postgres can't infer the other o.* columns from o.id
            // (no primary key on a view), so every selected / ordered o column is listed.
            "GROUP BY o.id, o.tenant_id, o.number, o.customer_name, o.customer_phone, o.status, " +
            "         o.payment_method, o.cod_amount, o.placed_at, o.locked_by, o.locked_at, " +
            "         o.is_self_pickup, o.created_at, o.external_id, e.id " +
            "ORDER BY o.created_at ASC",
            tenantId, tenantId, lookbackDays, tenantId, lookbackDays);
        decorateShadows(tenantId, rows);
        decorateReplacements(tenantId, rows);
        return rows;
    }

    /**
     * 2026-11-16 — a Bosta exchange's replacement order (internal:exchange:&lt;AWB&gt;, named by an exchanges row's
     * outbound_order_id) says which order it replaces: {@code replacementFor} {number} — the exchange's matched
     * original's order NUMBER and nothing else (approved 2026-11-16, PortalOrderLeakTest b_ / i_): the original may be a
     * pre-connect order imported on demand (origin portal_pre_connect, so read from {@code orders}, never a merchant
     * list), whose id, GID, customer, totals and lines never reach Pick &amp; Pack. Plain text, never a link. Present ONLY
     * on such rows with a known original; never on a shadow (those carry exchangeFor — S3c's held / short logic keys
     * on it). Rows need "id".
     */
    void decorateReplacements(UUID tenantId, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) return;
        UUID[] ids = rows.stream().filter(r -> !r.containsKey("exchangeFor"))
            .map(r -> (UUID) r.get("id")).toArray(UUID[]::new);
        if (ids.length == 0) return;
        Map<UUID, Map<String, Object>> info = new HashMap<>();
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(
                "SELECT e.outbound_order_id, po.number AS original_number " +
                "FROM exchanges e " +
                "JOIN orders po ON po.id = e.matched_order_id AND po.tenant_id = e.tenant_id " +
                "WHERE e.tenant_id = ? AND e.outbound_order_id = ANY(?)");
            ps.setObject(1, tenantId);
            ps.setArray(2, con.createArrayOf("uuid", ids));
            return ps;
        }, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("number", rs.getString("original_number"));   // the number only — never the original's id
            info.put(rs.getObject("outbound_order_id", UUID.class), m);
        });
        for (Map<String, Object> r : rows) {
            if (r.containsKey("exchangeFor")) continue;
            Map<String, Object> m = info.get((UUID) r.get("id"));
            if (m != null) r.put("replacementFor", m);
        }
    }

    /**
     * 2026-11-16 — THE "exchange to map" rule for Pick &amp; Pack: a dashboard Bosta exchange (no return request) still
     * needing its replacement mapped, whose original is a PRE-CONNECT order imported on demand (Storm "#2739:#2739-R1"),
     * whose trip Bosta hasn't picked up yet (state 10 / 11 / 20 — the replacement still has to leave the warehouse),
     * inside the queue's lookback. Never pickable: there is no order until it is mapped (ExchangeService.map →
     * EXC-&lt;AWB&gt; + its forward leg, which then enters the queue through the unchanged gate). Other unmapped
     * exchanges stay on Returns &amp; exchanges only. Alias {@code e}; binds (tenantId, lookbackDays).
     */
    static final String EXCHANGES_TO_MAP_SQL =
        "FROM exchanges e " +
        "JOIN orders po ON po.id = e.matched_order_id AND po.tenant_id = e.tenant_id " +
        "WHERE e.tenant_id = ? AND e.status = 'needs_mapping' AND e.return_request_id IS NULL " +
        "  AND e.outbound_order_id IS NULL " +
        "  AND po.origin = 'portal_pre_connect' " +
        "  AND COALESCE((e.raw -> 'state' ->> 'code')::int, -1) IN (10, 11, 20) " +
        "  AND e.created_at > now() - (? * INTERVAL '1 day') ";

    /**
     * GET /fulfill/exchanges-to-map — {@link #EXCHANGES_TO_MAP_SQL}, oldest first. Each row: exchangeId,
     * trackingNumber, createdAt, outboundDescription, inboundDescription, replacementFor {number}. Beside the
     * queue, never in it (its rows open the mapping screen, not the pick screen).
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getExchangesToMap() {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT e.id, e.tracking_number, e.created_at, e.outbound_description, e.inbound_description, " +
            "       po.number AS original_number " + EXCHANGES_TO_MAP_SQL +
            "ORDER BY e.created_at ASC, e.id ASC",
            tenantId, lookbackDays);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("exchangeId", r.get("id"));
            m.put("trackingNumber", r.get("tracking_number"));
            m.put("createdAt", r.get("created_at"));
            m.put("outboundDescription", r.get("outbound_description"));
            m.put("inboundDescription", r.get("inbound_description"));
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("number", r.get("original_number"));   // the number only — never the pre-connect row's id
            m.put("replacementFor", f);
            out.add(m);
        }
        return out;
    }

    /**
     * S3c: rows of Shopify-native exchange shadow orders get {@code exchangeFor} (the original order's number and id) and
     * {@code shortBy} (units of this shadow available stock can't cover — {@link ShopifyShadowOrders#shortages}). Keys
     * present ONLY on shadow rows, so every other order's row is exactly as before. Rows need "id".
     */
    void decorateShadows(UUID tenantId, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) return;
        UUID[] ids = rows.stream().map(r -> (UUID) r.get("id")).toArray(UUID[]::new);
        Map<UUID, Map<String, Object>> info = new HashMap<>();
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(
                "SELECT s.order_id, s.original_order_id, oo.number AS original_number " +
                "FROM shopify_exchange_shadows s " +
                "JOIN merchant_orders oo ON oo.id = s.original_order_id AND oo.tenant_id = s.tenant_id " +
                "WHERE s.tenant_id = ? AND s.order_id = ANY(?)");
            ps.setObject(1, tenantId);
            ps.setArray(2, con.createArrayOf("uuid", ids));
            return ps;
        }, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("orderId", rs.getObject("original_order_id", UUID.class));
            m.put("number", rs.getString("original_number"));
            info.put(rs.getObject("order_id", UUID.class), m);
        });
        if (info.isEmpty()) return;
        Map<UUID, Integer> shortBy = shadowShortBy();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = info.get((UUID) r.get("id"));
            if (m == null) continue;
            r.put("exchangeFor", m);
            r.put("shortBy", shortBy.getOrDefault((UUID) r.get("id"), 0));
        }
    }

    /** Short by N per shadow order (summed over its variants). Current tenant. */
    private Map<UUID, Integer> shadowShortBy() {
        Map<UUID, Integer> out = new HashMap<>();
        for (ShopifyShadowOrders.VariantShort v : ShopifyShadowOrders.shortages(jdbc).values()) {
            for (ShopifyShadowOrders.ShadowShort sh : v.shadows()) out.merge(sh.orderId(), sh.shortBy(), Integer::sum);
        }
        return out;
    }

    /**
     * S3c — "Waiting for release": Shopify-native exchange shadow orders whose replacement is kept aside but which
     * Shopify hasn't released for fulfilment yet ({@link ShopifyShadowOrders#heldSql} — unprocessed, or its
     * fulfillment order on hold / scheduled). Beside the queue, never in it; no lookback (a held exchange is shown
     * until Shopify releases or ends it). Oldest approval first. Each row: id, number, placed_at (the approval),
     * exchangeFor {orderId, number}, shortBy, items [{variant_id, product_title, variant_title, sku, quantity}].
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getWaitingForRelease() {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT o.id, o.number, o.placed_at, o.status, " +
            // S3d: held for a reason Traced can't explain (#1009) — owners / managers may release the reservation
            "       " + ShopifyShadowOrders.unexplainedHoldSql("o") + " AS unexplained " +
            "FROM warehouse_orders o " +
            "WHERE o.tenant_id = ? AND o.external_id LIKE '" + ShopifyShadowOrders.PREFIX + "%' " +
            "  AND o.status::text IN " + ShopifyShadowOrders.LIVE_STATUSES_SQL + " " +
            "  AND " + ShopifyShadowOrders.heldSql("o") + " " +
            "ORDER BY o.placed_at ASC, o.created_at ASC",
            tenantId);
        if (rows.isEmpty()) return rows;
        decorateShadows(tenantId, rows);
        for (Map<String, Object> r : rows) {
            r.put("items", jdbc.queryForList(
                "SELECT oi.variant_id, p.title AS product_title, v.title AS variant_title, v.sku, oi.quantity " +
                "FROM order_items oi JOIN variants v ON v.id = oi.variant_id JOIN products p ON p.id = v.product_id " +
                "WHERE oi.order_id = ? AND oi.tenant_id = ? AND oi.quantity > 0 ORDER BY oi.id",
                r.get("id"), tenantId));
        }
        return rows;
    }

    /**
     * Pick &amp; Pack empty-state hint: how many open orders are kept out of the queue ONLY
     * because no Bosta waybill (forward shipment) exists for them yet.
     *
     * Same base conditions as {@link #PICKABLE_SHIPMENT_GATE} — tenant, status IN
     * ('new','ready_to_pick','self_pickup_pending'), on_hold=false, same latest-forward-
     * shipment LATERAL — plus the queue's own {@link #PICKABLE_LOOKBACK_CLAUSE}, reused
     * as-is. The shipment branch is the complement of the gate's: no forward shipment at
     * all AND not self-pickup. An order whose latest forward shipment exists but isn't
     * 'created' (already moving/terminal) is excluded for a different reason and is NOT
     * counted. The gate's base predicates can't be shared as a fragment without splitting
     * PICKABLE_SHIPMENT_GATE (which must not be touched), so they're restated here;
     * AwaitingWaybillCountTest pins the equivalence — an order counted here is absent
     * from getQueue(), and appears there the moment a 'created' shipment is linked.
     */
    @Transactional(readOnly = true)
    public int getAwaitingWaybillCount() {
        UUID tenantId = TenantContext.require();
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM warehouse_orders o " +
            "LEFT JOIN LATERAL ( " +
            "    SELECT internal_state " +
            "    FROM shipments " +
            "    WHERE order_id = o.id AND tenant_id = o.tenant_id " +
            "      AND shipment_leg = 'forward' " +
            // UUIDv4 is not time-ordered — order by created_at, never id (see CLAUDE.md invariant)
            "    ORDER BY created_at DESC, id DESC " +
            "    LIMIT 1 " +
            ") latest_shipment ON true " +
            "WHERE o.tenant_id = ? " +
            // S3c: a released shadow at 'confirmed' needs its courier leg like any order (SHADOW_PICKABLE_GATE).
            "  AND (o.status IN ('new','ready_to_pick','self_pickup_pending') " +
            "       OR (o.external_id LIKE '" + ShopifyShadowOrders.PREFIX + "%' AND o.status = 'confirmed' " +
            "           AND " + ShopifyShadowOrders.liveShadowSql("o") + ")) " +
            "  AND NOT " + ShopifyShadowOrders.notPackableShadowSql("o") + " " +
            "  AND o.on_hold = false " +
            "  AND o.is_self_pickup = false " +
            "  AND latest_shipment.internal_state IS NULL " +
            // 2026-12-06 (ClickUp 123ru7v3w2k): an order already fulfilled in Shopify, or one Shopify names another
            // carrier for ('other_known' / 'unknown' — V139), went out without Traced; it is never waiting for a
            // Bosta waybill. NULL class = no fulfillment and no shipment yet — still waiting.
            "  AND NOT COALESCE(o.shopify_fulfilled, false) " +
            "  AND (o.shipping_carrier_class IS NULL OR o.shipping_carrier_class = '" +
            com.traceability.fulfillment.OrderCarrier.BOSTA + "') " +
            PICKABLE_LOOKBACK_CLAUSE,
            Integer.class, tenantId, lookbackDays);
        return count == null ? 0 : count;
    }

    // ── Gather list (FR-8.7) ─────────────────────────────────────────────────

    /**
     * FR-8.7 Option A — read-only pick-wave aggregation over the SAME order set as
     * getQueue() (see {@link #PICKABLE_ORDERS_FILTER} — both use it verbatim, so they
     * can never drift apart). Bug fixed 2026-07-28 (Marawan): this previously filtered
     * on {@code status = 'ready_to_pick'} only, but the new→ready_to_pick confirmation
     * flow isn't built, so real orders sit in 'new' the whole time they're pickable —
     * the queue showed them and gather silently didn't. One row per variant.
     * Stateless: recomputed on every call, no wave locking.
     *
     * needed = remaining-to-gather, NOT the raw order_item quantity. 'picking' is a
     * defined order_status value but nothing in this codebase ever assigns it
     * (confirmed absent from every migration and service) — an order stays 'new' or
     * 'ready_to_pick' for its ENTIRE scan lifecycle, so it can already carry active
     * allocations (partially scanned) when this runs. needed subtracts each
     * order_item's allocation count where status IN ('active','packed') — 'packed' is
     * included (not just 'active') because self_pickup_pending orders are now part of
     * this same order set (matching getQueue()) and are fully packed already:
     * complete() flips their allocations to 'packed' in the very transaction that
     * moves them off 'new'/'ready_to_pick', so for those orders this correctly nets
     * out to needed=0 — nothing left to gather. For 'new'/'ready_to_pick' orders this
     * is equivalent to the old 'active'-only check, since their allocations are never
     * 'packed' while in those statuses. Do not revert to the raw-quantity sum, and do
     * not narrow this back to 'active' only.
     *
     * Two further corrections (2026-07-28, Marawan review) that still apply:
     *   1. Each order_item's (quantity - allocation_count) is wrapped in
     *      GREATEST(..., 0) BEFORE the SUM, not after. Without per-line flooring, one
     *      corrupted/stray-over-allocated line (allocation_count > quantity — should
     *      never happen given scan()'s FOR-UPDATE guard, but the aggregate must not
     *      trust that silently) would go negative and cannibalize a healthy line's
     *      demand in the same variant's SUM. Floor per line, not on the total.
     *   2. The allocations/pieces correlated subqueries do NOT bind a fresh tenantId
     *      parameter — that would be a second, hand-rolled tenancy mechanism parallel
     *      to (not derived from) the RLS GUC the rest of this method relies on.
     *      Instead they correlate tenant_id to the already-RLS-scoped outer row
     *      (a.tenant_id = oi.tenant_id, p.tenant_id = v.tenant_id), the same style as
     *      getOrder()'s "s.tenant_id = o.tenant_id" join. RLS (FORCE ROW LEVEL
     *      SECURITY + the app.current_tenant GUC fired automatically by
     *      TenantAwareConnection) is the only tenancy enforcement in this query; the
     *      join equality is schema consistency, not a second boundary.
     */
    @Transactional(readOnly = true)
    public GatherListResponse getGatherList(Integer limit) {
        return getGatherList(limit, null);
    }

    /**
     * S2: {@code batchId} (optional) narrows the same pickable set to the orders printed in
     * that print batch — the pick list for one batch. RLS hides another tenant's batch, so a
     * foreign or unknown id yields an empty list. Null = unscoped, unchanged.
     */
    @Transactional(readOnly = true)
    public GatherListResponse getGatherList(Integer limit, UUID batchId) {
        UUID tenantId = TenantContext.require();

        String batchClause = batchId != null
            ? "  AND o.id IN (SELECT bi.order_id FROM pack_print_batch_items bi " +
              "               WHERE bi.batch_id = ? AND bi.tenant_id = o.tenant_id) "
            : "";
        List<Object> params = new ArrayList<>(List.of(tenantId, tenantId, lookbackDays, tenantId, lookbackDays));
        if (batchId != null) params.add(batchId);
        if (limit != null)   params.add(limit);

        List<Map<String, Object>> eligibleOrders = jdbc.queryForList(
            "SELECT o.id FROM warehouse_orders o WHERE o.tenant_id = ? AND o.id IN " + QUEUE_ORDER_IDS_SQL + " " + batchClause +
            "ORDER BY o.created_at ASC" + (limit != null ? " LIMIT ?" : ""),
            params.toArray());

        if (eligibleOrders.isEmpty()) {
            return new GatherListResponse(Instant.now(), 0, List.of());
        }

        UUID[] orderIds = eligibleOrders.stream()
            .map(r -> (UUID) r.get("id"))
            .toArray(UUID[]::new);

        List<GatherRow> rows = jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(
                "SELECT v.id AS variant_id, v.title AS name, v.sku AS sku, pr.title AS product_title, " +
                "       SUM(GREATEST(oi.quantity - COALESCE(( " +
                "           SELECT COUNT(*) FROM allocations a " +
                "           WHERE a.order_item_id = oi.id AND a.tenant_id = oi.tenant_id " +
                "                 AND a.status IN ('active','packed') " +
                "       ), 0), 0)) AS needed, " +
                "       array_agg(DISTINCT o.number) AS order_numbers, " +
                "       (SELECT COUNT(*) FROM pieces p " +
                "        WHERE p.variant_id = v.id AND p.tenant_id = v.tenant_id AND p.status = 'available'" +
                "       ) AS available_count " +
                "FROM warehouse_orders o " +
                "JOIN order_items oi ON oi.order_id = o.id " +
                "JOIN variants v ON v.id = oi.variant_id " +
                "JOIN products pr ON pr.id = v.product_id " +
                "WHERE o.tenant_id = ? AND o.id = ANY(?) " +
                // pr.title is NOT functionally dependent on v.id across the products/variants
                // FK — Postgres only infers that within one table's own primary key — so it
                // must be listed explicitly or the GROUP BY is rejected.
                "GROUP BY v.id, v.title, v.sku, pr.title " +
                "ORDER BY pr.title ASC, v.title ASC");
            ps.setObject(1, tenantId);
            ps.setArray(2, con.createArrayOf("uuid", orderIds));
            return ps;
        }, (rs, rowNum) -> {
            long needed    = rs.getLong("needed");
            long available = rs.getLong("available_count");
            java.sql.Array arr = rs.getArray("order_numbers");
            List<String> orderNumbers = arr != null
                ? Arrays.asList((String[]) arr.getArray())
                : List.of();
            // "product - variant" (ProductDisplayName). The piece label prints the same two
            // parts on separate rows (PieceLabelLayout).
            String displayName = ProductDisplayName.compose(
                rs.getString("product_title"), rs.getString("name"));
            return new GatherRow(
                (UUID) rs.getObject("variant_id"),
                rs.getString("name"),
                rs.getString("sku"),
                displayName,
                (int) needed,
                (int) available,
                available < needed,
                orderNumbers);
        });

        return new GatherListResponse(Instant.now(), eligibleOrders.size(), rows);
    }

    // ── Order detail ──────────────────────────────────────────────────────────

    /** Order + items + allocated pieces for the pick screen. */
    @Transactional(readOnly = true)
    public Map<String, Object> getOrder(UUID orderId) {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT o.id, o.number, o.customer_name, o.customer_phone, o.address, " +
            "       o.status, o.payment_method, o.cod_amount, o.placed_at, " +
            "       o.locked_by, o.locked_at, o.is_self_pickup, o.cancel_requested_at, " +
            "       (e.id IS NOT NULL OR o.external_id LIKE '" + ShopifyShadowOrders.PREFIX + "%') AS is_exchange, " +
            "       s.id AS shipment_id, s.tracking_number, " +
            // "Has courier" == "Print Waybill can succeed": the same account resolution as
            // BostaAwbService.printAwb() (tenant's bosta row, status 'active'). NOT
            // shipments.courier_account_id — no ingest path ever populates that column.
            // Review mode (V130): a simulated-courier tenant has no courier row but its print
            // succeeds (BostaAwbService renders the waybill locally), so it "has courier" too.
            // G2: a generic (other-courier) leg has no Traced-printable waybill — never "has courier".
            "       (s.id IS NOT NULL AND s.provider = 'bosta' AND (EXISTS (" +
            "           SELECT 1 FROM courier_accounts ca " +
            "           WHERE ca.tenant_id = o.tenant_id AND ca.provider = 'bosta' " +
            "             AND ca.status = 'active') " +
            "        OR EXISTS (SELECT 1 FROM tenant_courier_simulation sim " +
            "           WHERE sim.tenant_id = o.tenant_id))) AS shipment_has_courier, " +
            // S2: the forward shipment's waybill was printed in a print batch — PickScreen
            // then doesn't ask for a reprint before Complete.
            "       (s.id IS NOT NULL AND EXISTS (" +
            "           SELECT 1 FROM pack_print_batch_items bi " +
            "           WHERE bi.shipment_id = s.id AND bi.tenant_id = o.tenant_id)) AS \"awbPrinted\", " +
            "       s.provider AS g2_provider, s.carrier_name AS g2_carrier " +
            "FROM warehouse_orders o " +
            // One forward leg, deterministically: an active one (not terminated / cancelled) before
            // an ended one, newest first. A plain join returned one row per forward leg and
            // rows.get(0) picked an arbitrary one once an order had an old terminated leg.
            // UUIDv4 is not time-ordered — order by created_at, never id (see CLAUDE.md invariant)
            "LEFT JOIN LATERAL ( " +
            "    SELECT fs.id, fs.tracking_number, fs.provider::text AS provider, fs.carrier_name FROM shipments fs " +
            "    WHERE fs.order_id = o.id AND fs.tenant_id = o.tenant_id AND fs.shipment_leg = 'forward' " +
            "    ORDER BY (fs.internal_state IN ('terminated', 'cancelled')) ASC, " +
            "             fs.created_at DESC, fs.id DESC " +
            "    LIMIT 1 " +
            ") s ON true " +
            // Badge derivation only (FR-EXCHANGE Phase 3/4 §0e) — no new orders column.
            "LEFT JOIN exchanges e ON e.outbound_order_id = o.id AND e.tenant_id = o.tenant_id " +
            "WHERE o.id = ? AND o.tenant_id = ?",
            orderId, tenantId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");

        Map<String, Object> order = new LinkedHashMap<>(rows.get(0));
        // G2: an order on another courier's waybill says so (shipment_provider 'generic' + the carrier as
        // Shopify named it) — keys present ONLY then, so a Bosta order's detail is exactly as before.
        Object provider = order.remove("g2_provider");
        Object carrier  = order.remove("g2_carrier");
        if ("generic".equals(provider)) {
            order.put("shipment_provider", "generic");
            order.put("shipment_carrier", carrier);
        }
        // S3c: a Shopify-native exchange shadow says what it is (exchangeFor / shortBy) and whether Shopify holds it.
        List<Map<String, Object>> self = new ArrayList<>(List.of(order));
        decorateShadows(tenantId, self);
        if (order.containsKey("exchangeFor")) {
            order.put("heldForRelease", ShopifyShadowOrders.pickState(jdbc, tenantId, orderId) == ShopifyShadowOrders.PickState.HELD);
        }
        decorateReplacements(tenantId, self);
        List<Map<String, Object>> items = getItemsWithAllocations(orderId, tenantId);
        order.put("items", items);
        // Flexible labeling slice 4: per-line label status + the order's label counter (switched-on tenants only).
        com.traceability.labels.PackLabels.decorate(jdbc, tenantId, orderId, order, items);
        return order;
    }

    // ── Locking ───────────────────────────────────────────────────────────────

    @Transactional
    public void lockOrder(UUID orderId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requirePickableStatus(orderId, tenantId);

        int rows = jdbc.update(
            "UPDATE warehouse_orders SET locked_by = ?, locked_at = now() " +
            "WHERE id = ? AND tenant_id = ? " +
            "  AND (locked_by IS NULL OR locked_by = ?)",
            actorUserId, orderId, tenantId, actorUserId);

        if (rows == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order is already locked by another worker");
        }
    }

    @Transactional
    public void releaseOrder(UUID orderId, UUID actorUserId, boolean isManager) {
        UUID tenantId = TenantContext.require();
        requireMerchantOrder(orderId, tenantId);
        String sql = isManager
            ? "UPDATE warehouse_orders SET locked_by = NULL, locked_at = NULL WHERE id = ? AND tenant_id = ?"
            : "UPDATE warehouse_orders SET locked_by = NULL, locked_at = NULL WHERE id = ? AND tenant_id = ? AND locked_by = ?";

        int rows = isManager
            ? jdbc.update(sql, orderId, tenantId)
            : jdbc.update(sql, orderId, tenantId, actorUserId);

        if (rows == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order not locked by you — only a manager can release it");
        }
    }

    // ── Scan ──────────────────────────────────────────────────────────────────

    /**
     * Validates and processes a barcode scan against an order.
     *
     * Isolation: READ_COMMITTED is pinned explicitly so that when transition()
     * joins this transaction via REQUIRED propagation, both run at READ_COMMITTED.
     * The outer transaction governs the combined isolation.
     *
     * Over-allocation guard: SELECT FOR UPDATE on the order_item row serializes
     * concurrent scans for the same (order, variant) pair. The second thread
     * blocks on the lock until the first commits, then re-reads the allocation
     * count and sees capacity exhausted — rejected without a partial write.
     *
     * Validation order (approved):
     *   1. PIECE_NOT_FOUND   — no piece with this barcode in this tenant
     *   2. DUPLICATE_SCAN    — piece already allocated to this order
     *   3. ALREADY_RESERVED  — piece has a live allocation to another order
     *   4a. WRONG_VARIANT    — piece variant matches NO line on this order
     *   4b. LINE_FILLED      — variant matches a line, but it is already fully allocated
     *   4c. REMOVED_IN_SHOPIFY — every line of this variant is at quantity 0 (removed by a Shopify
     *                          order edit — the line is kept, OrderLineFreeze)
     *   5. WRONG_STATUS      — piece is not 'available'
     *   6. transition()      — available→reserved; StateConflictException → ALREADY_RESERVED
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ScanResult scan(UUID orderId, String barcode, UUID actorUserId) {
        return scan(orderId, barcode, actorUserId, null);
    }

    /**
     * {@code preferredOrderItemId}: flexible labeling slice 4 — the line the pack screen has highlighted. Used only
     * when an issued label code is bound at this scan, and only if that line is of the label's variant and has room;
     * otherwise the first line of the variant with room (line order = the pack screen's, by id). Ignored for pieces.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ScanResult scan(UUID orderId, String barcode, UUID actorUserId, UUID preferredOrderItemId) {
        UUID tenantId = TenantContext.require();

        // 0. Re-verify eligibility server-side — the queue list filter (PICKABLE_ORDERS_FILTER)
        //    is a display-time filter only, never re-checked at any write. See CLAUDE.md
        //    invariant: scan()/complete() must not trust the queue list alone.
        if (hasEverShippedPastCreated(orderId, tenantId)) {
            return ScanResult.rejected("ALREADY_SHIPPED", ALREADY_SHIPPED_MESSAGE);
        }
        // 0'. S1 (123ru7v34j5): its Bosta waybill is suspected / confirmed deleted in Bosta — never packed.
        String inBosta = waybillInBosta(orderId, tenantId);
        if (inBosta != null) {
            WaybillInBostaException e = WaybillInBostaException.of(inBosta);
            return ScanResult.rejectedLocalized(e.errorCode(), e.messageEn(), e.messageAr());
        }
        // 0a. C2: a Lookup exchange's replacement is never picked — its piece is reserved when the exchange is made
        //     and hands over when the tracking number is entered.
        if (isUnpickableLookupReplacement(orderId, tenantId)) {
            return ScanResult.rejected("NOT_PICKABLE", NOT_PICKABLE_MESSAGE);
        }
        // 0a'. S3c: a Shopify-native exchange shadow order is packed only once Shopify releases it.
        ShopifyShadowOrders.PickState shadow = ShopifyShadowOrders.pickState(jdbc, tenantId, orderId);
        if (shadow == ShopifyShadowOrders.PickState.HELD) {
            return ScanResult.rejectedLocalized("HELD_FOR_RELEASE", HELD_FOR_RELEASE_MESSAGE, HELD_FOR_RELEASE_MESSAGE_AR);
        }
        if (shadow == ShopifyShadowOrders.PickState.ENDED) {
            return ScanResult.rejected("NOT_PICKABLE", SHADOW_ENDED_MESSAGE);
        }

        // 0b. Pick & Pack S3 (Q2): another packer holds a live claim on this order (waybill
        //     mode opened it) — refuse, in queue mode too. Queue mode never takes claims itself;
        //     a stale claim (PackClaim.STALE_AFTER_MINUTES) no longer blocks.
        PackClaim.Holder holder = PackClaim.heldByOther(jdbc, orderId, tenantId, actorUserId);
        if (holder != null) {
            return ScanResult.rejected("CLAIMED_BY_OTHER",
                "Being packed by " + (holder.name() != null ? holder.name() : "another packer"));
        }

        // 1. Look up piece by barcode — accept both:
        //    • new label format: scanner returns the raw ULID (matches p.id)
        //    • old label format: scanner returns "PC-<ULID>" (matches p.barcode)
        //    The lookup value is normalized (Caps Lock / Arabic layout — ScanInputNormalizer);
        //    the result keeps echoing the raw scan.
        String lookup = ScanInputNormalizer.normalizePiece(barcode);
        List<Map<String, Object>> pieceRows = jdbc.queryForList(
            "SELECT p.id, p.variant_id, p.status, p.short_code FROM pieces p " +
            "WHERE (p.barcode = ? OR p.id = ? OR p.short_code = ?) AND p.tenant_id = ?",
            lookup, lookup, lookup, tenantId);
        if (pieceRows.isEmpty()) {
            // Flexible labeling slice 4: an issued label code nobody has stuck on a piece yet is bound HERE, to an
            // untagged piece of its variant, and packed in the same transaction (switched-on tenants only).
            var unused = com.traceability.labels.UnusedLabels.find(jdbc, tenantId, lookup);
            if (unused.isPresent()) {
                if (!com.traceability.labels.FlexibleLabeling.enabled(jdbc, tenantId)) {
                    return ScanResult.rejected(com.traceability.labels.UnusedLabels.codeFor(unused.get()),
                        com.traceability.labels.UnusedLabels.messageEnFor(unused.get()));
                }
                // A factory label becomes a piece only through its factory run's receiving — never bound at packing.
                if (unused.get().factory()) {
                    return ScanResult.rejectedLocalized(com.traceability.labels.UnusedLabels.FACTORY_CODE,
                        com.traceability.labels.UnusedLabels.FACTORY_MESSAGE_EN, com.traceability.labels.UnusedLabels.FACTORY_MESSAGE_AR);
                }
                return scanLabel(orderId, tenantId, unused.get(), barcode, actorUserId, preferredOrderItemId);
            }
            if (com.traceability.labels.UnusedLabels.isVoided(jdbc, tenantId, lookup) && com.traceability.labels.FlexibleLabeling.enabled(jdbc, tenantId)) {
                var e = com.traceability.labels.LabelCodeException.codeVoided();
                return ScanResult.rejectedLocalized("CODE_VOIDED", e.messageEn(), e.messageAr());
            }
            return ScanResult.rejected("PIECE_NOT_FOUND", "Barcode not found in inventory");
        }
        // Flexible labeling: an untagged piece has no printed code — matched here only through its
        // typed internal code. It is packed by binding a blank label (slice 4), never this way.
        if (pieceRows.get(0).get("short_code") == null) {
            return ScanResult.rejected("PIECE_UNTAGGED", UNTAGGED_SCAN_MESSAGE);
        }
        Map<String, Object> piece     = pieceRows.get(0);
        String              pieceId   = (String) piece.get("id");
        UUID                variantId = (UUID)   piece.get("variant_id");
        String              status    = (String) piece.get("status");

        // P4a: the piece is real — before anything touches allocations, the order must be a
        // merchant order (never a portal pre-connect order). After the piece lookup so a scan with
        // no tenant context still answers PIECE_NOT_FOUND first (Day9Test n_cross_tenant).
        requireMerchantOrder(orderId, tenantId);

        // 2. DUPLICATE_SCAN: piece already allocated to this order
        Integer dupCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE a.piece_id = ? AND oi.order_id = ? AND a.status IN ('active','packed')",
            Integer.class, pieceId, orderId);
        if (dupCount != null && dupCount > 0) {
            return ScanResult.rejected("DUPLICATE_SCAN", "Piece already scanned for this order");
        }

        // 2b. RETURNED_NEEDS_INSPECTION: the piece came back from the courier and still waits for its return
        //     verdict. Its allocation on the old order is released only by Scan returns (ReturnService.restock),
        //     so without this the packer saw ALREADY_RESERVED ("reserved for another order") and didn't know what
        //     to do (BROEK, 2026-11-05). Message only — the piece is refused exactly as before.
        if ("return_pending_inspection".equals(status)) {
            return ScanResult.rejectedLocalized("RETURNED_NEEDS_INSPECTION", RETURNED_NEEDS_INSPECTION_EN,
                RETURNED_NEEDS_INSPECTION_AR);
        }

        // 2c. PLAN_HELD (Kashier S7b): the store's plan put this piece aside — only an upgrade releases it.
        if ("plan_held".equals(status)) {
            return ScanResult.rejectedLocalized("PLAN_HELD", PLAN_HELD_EN, PLAN_HELD_AR);
        }

        // 3. ALREADY_RESERVED: piece has an active allocation on any other order
        Integer reservedCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM allocations WHERE piece_id = ? AND status IN ('active','packed')",
            Integer.class, pieceId);
        if (reservedCount != null && reservedCount > 0) {
            return ScanResult.rejected("ALREADY_RESERVED", "Piece is already reserved for another order");
        }

        // 4. Find the order_item for this variant that still has capacity
        //    (without lock yet — just to know the item exists)
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT oi.id AS order_item_id, oi.quantity, " +
            "       COALESCE((" +
            "           SELECT COUNT(*) FROM allocations a " +
            "           WHERE a.order_item_id = oi.id AND a.status IN ('active','packed')" +
            "       ), 0) AS allocated " +
            "FROM order_items oi " +
            "WHERE oi.order_id = ? AND oi.variant_id = ? AND oi.tenant_id = ?",
            orderId, variantId, tenantId);

        if (items.isEmpty()) {
            return ScanResult.rejected("WRONG_VARIANT", "This variant is not on the order");
        }

        // Find a line with remaining capacity
        Map<String, Object> targetItem = null;
        for (Map<String, Object> item : items) {
            long allocated = ((Number) item.get("allocated")).longValue();
            long quantity  = ((Number) item.get("quantity")).longValue();
            if (allocated < quantity) {
                targetItem = item;
                break;
            }
        }
        if (targetItem == null) {
            // Every line of this variant is at quantity 0: removed from the order in Shopify.
            if (items.stream().allMatch(i -> ((Number) i.get("quantity")).longValue() == 0)) {
                return ScanResult.rejected("REMOVED_IN_SHOPIFY", "This item was removed from the order in Shopify");
            }
            // Variant is on the order but every line for it is already fully allocated.
            // Distinct from WRONG_VARIANT (which means no matching line exists at all).
            return ScanResult.rejected("LINE_FILLED", "This line is already complete");
        }

        UUID orderItemId = (UUID) targetItem.get("order_item_id");

        // 5. Acquire row lock on order_item — serializes concurrent scans against the same line.
        //    The second thread blocks here until the first commits and releases the lock.
        //
        //    CRITICAL: the allocation count must be a SEPARATE SQL statement (not a subquery
        //    in the same FOR UPDATE statement). Under READ_COMMITTED, a single SQL statement
        //    sees data committed before THAT STATEMENT began. Embedding the count in the
        //    FOR UPDATE gives T2 a stale snapshot taken before the lock was granted, missing
        //    T1's committed INSERT. A second, independent SELECT COUNT sees the snapshot at
        //    its own start time — after T1 committed — and correctly reads 1.
        List<Map<String, Object>> lockedItem = jdbc.queryForList(
            "SELECT quantity FROM order_items WHERE id = ? FOR UPDATE",
            orderItemId);

        if (lockedItem.isEmpty()) {
            return ScanResult.rejected("WRONG_VARIANT", "Order item not found");
        }
        long lockedQuantity = ((Number) lockedItem.get(0).get("quantity")).longValue();

        // Fresh statement after the lock is held — sees committed state from the winner thread.
        Long countResult = jdbc.queryForObject(
            "SELECT COUNT(*) FROM allocations WHERE order_item_id = ? AND status IN ('active','packed')",
            Long.class, orderItemId);
        long lockedAllocated = countResult != null ? countResult : 0L;

        if (lockedQuantity == 0) {
            // Post-lock re-read: a Shopify edit removed the line meanwhile.
            return ScanResult.rejected("REMOVED_IN_SHOPIFY", "This item was removed from the order in Shopify");
        }
        if (lockedAllocated >= lockedQuantity) {
            // Post-lock re-read: the winning concurrent thread just filled this line.
            // The piece is correct-variant, just nothing left to scan for this line.
            return ScanResult.rejected("LINE_FILLED", "This line is already complete");
        }

        // 6. WRONG_STATUS: piece must be available
        if (!"available".equals(status)) {
            return ScanResult.rejected("WRONG_STATUS", "Piece is not available (status: " + status + ")");
        }

        // 7. Atomic transition available → reserved; catches the 5→6 race on the same piece
        try {
            ledger.transition(pieceId, PieceStatus.AVAILABLE, PieceStatus.RESERVED,
                "scan", actorUserId, TransitionContext.forOrder(orderId, orderId));
        } catch (StateConflictException e) {
            return ScanResult.rejected("ALREADY_RESERVED", "Piece was claimed by a concurrent scan");
        }

        // 8. Insert allocation
        jdbc.update(
            "INSERT INTO allocations (id, tenant_id, order_item_id, piece_id, status, allocated_by, allocated_at) " +
            "VALUES (gen_random_uuid(), ?, ?, ?, 'active', ?, now())",
            tenantId, orderItemId, pieceId, actorUserId);

        long newAllocated = lockedAllocated + 1;
        boolean allComplete = isOrderFullyScanned(orderId, tenantId);

        return ScanResult.success(pieceId, barcode, variantId, orderItemId,
            (int) newAllocated, (int) lockedQuantity, allComplete);
    }

    /**
     * Slice 4 — an issued label code scanned on an order: the code's variant must match a line WITH ROOM (the
     * same line checks and FOR UPDATE as a piece scan, all BEFORE anything is written); then
     * {@link InventoryLedger#bindLabel} tags an untagged piece of that variant and the piece goes through the
     * existing reserve / allocate step — one transaction, so an allocate failure rolls the bind back too (every
     * failure after the bind throws; nothing after it returns a rejection). A label printed for ANOTHER order of
     * the same variant is allowed; the order it was printed for is recorded on the label_bound event.
     */
    private ScanResult scanLabel(UUID orderId, UUID tenantId, com.traceability.labels.UnusedLabels.Unused label,
                                 String barcode, UUID actorUserId, UUID preferredOrderItemId) {
        requireMerchantOrder(orderId, tenantId);
        UUID variantId = label.variantId();
        // Lines of the label's variant, in the pack screen's line order (getItemsWithAllocations: ORDER BY oi.id).
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT oi.id AS order_item_id, oi.quantity, " +
            "       (SELECT COUNT(*) FROM allocations a " +
            "        WHERE a.order_item_id = oi.id AND a.status IN ('active','packed')) AS allocated " +
            "FROM order_items oi WHERE oi.order_id = ? AND oi.variant_id = ? AND oi.tenant_id = ? ORDER BY oi.id",
            orderId, variantId, tenantId);
        if (items.isEmpty()) return labelWrongVariant(orderId, tenantId, label);

        UUID orderItemId = null;
        for (Map<String, Object> item : items) {
            boolean room = ((Number) item.get("allocated")).longValue() < ((Number) item.get("quantity")).longValue();
            if (!room) continue;
            UUID id = (UUID) item.get("order_item_id");
            if (id.equals(preferredOrderItemId)) { orderItemId = id; break; }
            if (orderItemId == null) orderItemId = id;
        }
        if (orderItemId == null) {
            if (items.stream().allMatch(i -> ((Number) i.get("quantity")).longValue() == 0)) {
                return ScanResult.rejected("REMOVED_IN_SHOPIFY", "This item was removed from the order in Shopify");
            }
            return ScanResult.rejected("LINE_FILLED", "This line is already complete");
        }

        // Same lock-then-recount as a piece scan (see scan() step 5 for why the count is a separate statement).
        long lockedQuantity = ((Number) jdbc.queryForList(
            "SELECT quantity FROM order_items WHERE id = ? FOR UPDATE", orderItemId).get(0).get("quantity")).longValue();
        Long counted = jdbc.queryForObject(
            "SELECT COUNT(*) FROM allocations WHERE order_item_id = ? AND status IN ('active','packed')",
            Long.class, orderItemId);
        long lockedAllocated = counted != null ? counted : 0L;
        if (lockedQuantity == 0) return ScanResult.rejected("REMOVED_IN_SHOPIFY", "This item was removed from the order in Shopify");
        if (lockedAllocated >= lockedQuantity) return ScanResult.rejected("LINE_FILLED", "This line is already complete");

        UUID labelOrderId = jdbc.queryForObject("SELECT order_id FROM label_codes WHERE id = ?", UUID.class, label.id());
        InventoryLedger.BindResult bound;
        try {
            bound = ledger.bindLabel(label.id(), actorUserId, InventoryLedger.BindRef.packScan(orderId, labelOrderId), barcode);
        } catch (com.traceability.labels.LabelCodeException e) {
            // Thrown before bindLabel writes anything (its noRollbackFor contract) — a plain refusal.
            return ScanResult.rejectedLocalized(e.code().name(), e.messageEn(), e.messageAr());
        }
        // A code bound meanwhile (a concurrent scan won it) is that piece now — the piece path's answer.
        if (bound.alreadyBound()) return ScanResult.rejected("LABEL_JUST_USED", "This label was just used by another scan — scan it again");

        // From here on nothing returns a rejection: a failure must throw so the bind rolls back with it.
        ledger.transition(bound.pieceId(), PieceStatus.AVAILABLE, PieceStatus.RESERVED,
            "scan", actorUserId, TransitionContext.forOrder(orderId, orderId));
        jdbc.update(
            "INSERT INTO allocations (id, tenant_id, order_item_id, piece_id, status, allocated_by, allocated_at) " +
            "VALUES (gen_random_uuid(), ?, ?, ?, 'active', ?, now())",
            tenantId, orderItemId, bound.pieceId(), actorUserId);
        return ScanResult.success(bound.pieceId(), barcode, variantId, orderItemId,
            (int) lockedAllocated + 1, (int) lockedQuantity, isOrderFullyScanned(orderId, tenantId));
    }

    /** "This label is for <product · variant>, this order needs <the order's unfilled lines>". */
    private ScanResult labelWrongVariant(UUID orderId, UUID tenantId, com.traceability.labels.UnusedLabels.Unused label) {
        List<String> needs = jdbc.queryForList(
            "SELECT pr.title || CASE WHEN v.title IS NULL OR v.title = 'Default Title' THEN '' ELSE ' · ' || v.title END " +
            "FROM order_items oi JOIN variants v ON v.id = oi.variant_id JOIN products pr ON pr.id = v.product_id " +
            "WHERE oi.order_id = ? AND oi.tenant_id = ? AND oi.quantity > " +
            "      (SELECT COUNT(*) FROM allocations a WHERE a.order_item_id = oi.id AND a.status IN ('active','packed')) " +
            "ORDER BY oi.id", String.class, orderId, tenantId);
        String is = label.productTitle() + (label.variantTitle() == null || "Default Title".equals(label.variantTitle())
            ? "" : " · " + label.variantTitle());
        String need = needs.isEmpty() ? "nothing more" : String.join(", ", needs);
        String needAr = needs.isEmpty() ? "لا شيء آخر" : String.join("، ", needs);
        return ScanResult.rejectedLocalized("WRONG_VARIANT",
            "This label is for " + is + ", this order needs " + need,
            "هذا الملصق لـ " + is + "، وهذا الطلب يحتاج " + needAr);
    }

    // ── Un-scan ───────────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unscan(UUID orderId, String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireMerchantOrder(orderId, tenantId);

        // Find the active allocation for this piece on this order
        List<Map<String, Object>> allocs = jdbc.queryForList(
            "SELECT a.id FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE a.piece_id = ? AND oi.order_id = ? AND a.status = 'active' AND a.tenant_id = ?",
            pieceId, orderId, tenantId);

        if (allocs.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "No active allocation for this piece on this order");
        }

        UUID allocId = (UUID) allocs.get(0).get("id");

        // Transition piece: reserved → available
        ledger.transition(pieceId, PieceStatus.RESERVED, PieceStatus.AVAILABLE,
            "unscan", actorUserId, new TransitionContext(orderId, null, null, null, null));

        // Release the allocation
        jdbc.update("UPDATE allocations SET status = 'released' WHERE id = ?", allocId);
    }

    // ── Complete ──────────────────────────────────────────────────────────────

    /**
     * Completes picking for an order: validates all lines are fully scanned,
     * transitions all reserved pieces to packed, marks allocations packed,
     * and sets order status to 'packed'.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int complete(UUID orderId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        // Re-verify eligibility server-side — same guard as scan(), see its comment.
        if (hasEverShippedPastCreated(orderId, tenantId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This order's shipment has already left 'created' — cannot complete picking");
        }
        // S1 (123ru7v34j5): same refusal as scan() — nothing packs on a suspected / deleted Bosta waybill.
        String inBosta = waybillInBosta(orderId, tenantId);
        if (inBosta != null) throw WaybillInBostaException.of(inBosta);
        if (isUnpickableLookupReplacement(orderId, tenantId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, NOT_PICKABLE_MESSAGE);
        }
        ShopifyShadowOrders.PickState shadow = ShopifyShadowOrders.pickState(jdbc, tenantId, orderId);
        if (shadow == ShopifyShadowOrders.PickState.HELD) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, HELD_FOR_RELEASE_MESSAGE);
        }
        if (shadow == ShopifyShadowOrders.PickState.ENDED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, SHADOW_ENDED_MESSAGE);
        }
        requireMerchantOrder(orderId, tenantId);

        // Ensure all lines are fully scanned
        List<Map<String, Object>> lines = jdbc.queryForList(
            "SELECT oi.id, oi.quantity, " +
            "       COALESCE((" +
            "           SELECT COUNT(*) FROM allocations a " +
            "           WHERE a.order_item_id = oi.id AND a.status IN ('active','packed')" +
            "       ), 0) AS allocated " +
            "FROM order_items oi " +
            "WHERE oi.order_id = ? AND oi.tenant_id = ?",
            orderId, tenantId);

        if (lines.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Order has no items");
        }
        // Every line removed in Shopify (kept at quantity 0): never pack an empty parcel.
        if (lines.stream().allMatch(l -> ((Number) l.get("quantity")).longValue() == 0)) {
            throw new AllItemsRemovedException();
        }
        for (Map<String, Object> line : lines) {
            long qty    = ((Number) line.get("quantity")).longValue();
            long alloc  = ((Number) line.get("allocated")).longValue();
            if (alloc < qty) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Not all items are scanned — complete scanning before packing");
            }
        }

        // Gather all reserved pieces for this order
        List<String> pieceIds = jdbc.queryForList(
            "SELECT a.piece_id FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE oi.order_id = ? AND a.status = 'active' AND a.tenant_id = ?",
            String.class, orderId, tenantId);

        // Transition each piece: reserved → packed
        for (String pieceId : pieceIds) {
            ledger.transition(pieceId, PieceStatus.RESERVED, PieceStatus.PACKED,
                "pack", actorUserId, TransitionContext.forOrder(orderId, orderId));
        }

        // Mark all active allocations as packed
        jdbc.update(
            "UPDATE allocations SET status = 'packed' " +
            "WHERE order_item_id IN (" +
            "    SELECT id FROM order_items WHERE order_id = ? AND tenant_id = ?" +
            ") AND status = 'active'",
            orderId, tenantId);

        // Advance order: self-pickup orders go to self_pickup_pending (no AWB step);
        // standard orders go to packed (then await AWB-link).
        Boolean isSelfPickup = jdbc.queryForObject(
            "SELECT is_self_pickup FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            Boolean.class, orderId, tenantId);
        String newOrderStatus = Boolean.TRUE.equals(isSelfPickup) ? "self_pickup_pending" : "packed";
        jdbc.update(
            "UPDATE warehouse_orders SET status = ?::order_status WHERE id = ? AND tenant_id = ?",
            newOrderStatus, orderId, tenantId);

        return pieceIds.size();
    }

    // ── Self-pickup ───────────────────────────────────────────────────────────

    /**
     * Toggles the self-pickup flag before picking begins (new / ready_to_pick only).
     * Post-complete statuses (packed / awaiting_pickup / self_pickup_pending) must use
     * convertToSelfPickup() — toggling the flag there is a silent dead-end.
     */
    @Transactional
    public void setSelfPickup(UUID orderId, boolean selfPickup) {
        UUID tenantId = TenantContext.require();

        String status = jdbc.query(
            "SELECT status FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString("status") : null,
            orderId, tenantId);
        if (status == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }

        // Post-complete: flag toggle has no effect — pieces are already packed/in transit.
        // Redirect the caller to the dedicated action.
        if ("packed".equals(status) || "awaiting_pickup".equals(status)
                || "self_pickup_pending".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order is past picking — use the convert-to-self-pickup action (current: " + status + ")");
        }

        if ("cancelled".equals(status) || "delivered".equals(status)
                || "returned".equals(status) || "lost".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Cannot change self-pickup flag on order in terminal status: " + status);
        }

        jdbc.update(
            "UPDATE warehouse_orders SET is_self_pickup = ? WHERE id = ? AND tenant_id = ?",
            selfPickup, orderId, tenantId);
    }

    /**
     * FR-9.9b — Convert a packed or awaiting_pickup order to the self-pickup path.
     * Allowed only to Owner/Manager (enforced at controller layer).
     *
     * Sequence (Bosta call FIRST if awaiting_pickup; DB writes only on success):
     *   1. If awaiting_pickup + shipment linked: cancelDelivery() at Bosta.
     *      On 409 (terminal/already-delivered) or 502 (5xx): abort — order unchanged.
     *      [FR-4.6 endpoint pending confirmation — see Item 3 STOP note]
     *   2. removeFromPickupManifest() — idempotent DELETE of pickup_shipments row.
     *   3. UPDATE orders: status→self_pickup_pending, is_self_pickup=true, metadata=audit record.
     *   Pieces STAY Packed — no piece_events for this transition.
     *   Idempotent: already self_pickup_pending → no-op.
     */
    @Transactional
    public void convertToSelfPickup(UUID orderId, String reason, UUID actorUserId) {
        if (reason == null || reason.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "reason is required for convert-to-self-pickup");
        }

        UUID tenantId = TenantContext.require();

        String status = jdbc.query(
            "SELECT status FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString("status") : null,
            orderId, tenantId);
        if (status == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }

        if ("self_pickup_pending".equals(status)) {
            return; // idempotent — already in target state, no double record
        }

        if (!"packed".equals(status) && !"awaiting_pickup".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "convertToSelfPickup requires packed or awaiting_pickup (current: " + status + ")");
        }

        // Step 1: Cancel at Bosta if the order already has an AWB / is on a pickup manifest.
        // FR-4.6 not yet implemented — block the awaiting_pickup path until cancelDelivery()
        // is wired. Proceeding without it would leave a live Bosta AWB on a self-pickup order.
        if ("awaiting_pickup".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Self-pickup conversion after AWB link requires Bosta delivery cancellation " +
                "(FR-4.6) — not yet available. Cancel the Bosta AWB manually first, " +
                "then contact support to force the transition.");
        }

        // Step 2: Remove from pickup manifest (no-op for packed orders — they can't be on one).
        removeFromPickupManifest(orderId, tenantId);

        // Step 3: Advance order + write order-level audit record.
        jdbc.update(
            "UPDATE warehouse_orders " +
            "SET status       = 'self_pickup_pending'::order_status, " +
            "    is_self_pickup = true, " +
            "    metadata       = json_build_object(" +
            "        'type',            'converted_to_self_pickup'," +
            "        'reason',          ?::text," +
            "        'actor',           ?::text," +
            "        'previous_status', ?::text," +
            "        'converted_at',    now()::text" +
            "    )::jsonb " +
            "WHERE id = ? AND tenant_id = ?",
            reason, actorUserId != null ? actorUserId.toString() : null,
            status, orderId, tenantId);
        // Pieces STAY Packed — handover() takes over from here unchanged.
        auditService.record(actorUserId, "convert_to_self_pickup", "order", orderId.toString(),
            Map.of("reason", reason, "previous_status", status));
    }

    /**
     * Confirms customer collection for a self-pickup order.
     * Transitions all packed pieces → delivered (event_type='handover').
     * Order advances to 'delivered'.
     *
     * Idempotent (review of PR #20): a repeat call for an order this hand-over already delivered — a self-pickup order
     * now 'delivered' with its 'handover' ledger transitions recorded, e.g. the worker's retry after the first answer was
     * lost to a dropped connection — returns the number of pieces that hand-over delivered and writes nothing. Every
     * other status is still 409. The order row is locked so two concurrent calls can't both hand it over. Each hand-over
     * writes one audit_log row (HANDOVER_AUDIT_ACTION, metadata.pieces) — also when it delivered 0 pieces (an order with
     * no tracked pieces), so its retry gets 200 with 0 too; hand-overs before that row existed fall back to the ledger.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int handover(UUID orderId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        Map<String, Object> order = jdbc.query(
            "SELECT status::text AS status, is_self_pickup FROM warehouse_orders WHERE id = ? AND tenant_id = ? FOR UPDATE",
            rs -> rs.next() ? Map.<String, Object>of("status", rs.getString("status"),
                                                     "self", rs.getBoolean("is_self_pickup")) : null,
            orderId, tenantId);
        if (order == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        String status = (String) order.get("status");
        if ("delivered".equals(status) && Boolean.TRUE.equals(order.get("self"))) {
            // The hand-over's own record (every hand-over since PR #20 review round 2, 0 pieces included) …
            List<Integer> recorded = jdbc.queryForList(
                "SELECT COALESCE((metadata->>'pieces')::int, 0) FROM audit_log " +
                "WHERE tenant_id = ? AND action = '" + HANDOVER_AUDIT_ACTION + "' AND target_type = 'order' " +
                "  AND target_id = ? ORDER BY created_at DESC, id DESC LIMIT 1",
                Integer.class, tenantId, orderId.toString());
            if (!recorded.isEmpty()) return recorded.get(0);
            // … else, for a hand-over recorded before that, its ledger events.
            Integer handedOver = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT piece_id) FROM piece_events " +
                "WHERE tenant_id = ? AND order_id = ? AND event_type = 'handover' AND to_status = 'delivered'",
                Integer.class, tenantId, orderId);
            if (handedOver != null && handedOver > 0) return handedOver;
        }
        if (!"self_pickup_pending".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order must be in 'self_pickup_pending' to confirm handover (current: " + status + ")");
        }
        // ClickUp 123ru7v2cc2: edited in Shopify after packing and the box no longer matches — never hand it over.
        if (RepackNeeded.needsRepack(jdbc, tenantId, orderId)) throw RepackNeededException.handOver();

        List<String> pieceIds = jdbc.queryForList(
            "SELECT a.piece_id FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE oi.order_id = ? AND a.tenant_id = ? AND a.status = 'packed'",
            String.class, orderId, tenantId);

        for (String pieceId : pieceIds) {
            ledger.transition(pieceId, PieceStatus.PACKED, PieceStatus.DELIVERED,
                "handover", actorUserId,
                new TransitionContext(orderId, null, null, orderId, "{\"self_pickup\":true}"));
        }

        jdbc.update(
            "UPDATE warehouse_orders SET status = 'delivered'::order_status WHERE id = ? AND tenant_id = ?",
            orderId, tenantId);
        // Recorded even with 0 pieces (an order with no tracked pieces): a retry reads it back (above).
        auditService.record(actorUserId, HANDOVER_AUDIT_ACTION, "order", orderId.toString(),
            Map.of("pieces", pieceIds.size()));

        return pieceIds.size();
    }

    /** audit_log action of a self-pickup hand-over; metadata.pieces = pieces it delivered (0 allowed). */
    static final String HANDOVER_AUDIT_ACTION = "self_pickup_handover";

    // ── Cancellation ─────────────────────────────────────────────────────────

    /**
     * Cancels an order:
     * - Pre-pack (reserved pieces only): auto-releases → order → cancelled (200).
     * - Post-pack (packed pieces): sets cancel_requested_at; returns 202 with
     *   remaining packed count. Worker must unpack each piece via unpackPiece().
     * - Physically with courier (isPhysicallyWithCourier(), history-based — see
     *   FulfillService.hasEverShippedPastCreated()): 409 — pieces are at Bosta.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void releaseHold(UUID orderId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        int updated = jdbc.update(
            "UPDATE warehouse_orders SET on_hold = false, hold_reason = NULL " +
            "WHERE id = ? AND tenant_id = ? AND on_hold = true",
            orderId, tenantId);
        if (updated == 0) {
            // Check if order exists at all
            Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
                Integer.class, orderId, tenantId);
            if (count == null || count == 0)
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
            // Exists but not on hold — 409 so the caller knows it is a no-op
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Order is not on hold");
        }
        auditService.record(actorUserId, "release_hold", "order", orderId.toString(), null);
    }

    /**
     * FR-7.4 — Manually hold an order with a required reason.
     *
     * Gated on isPhysicallyWithCourier() (same predicate as cancelOrder()) — an order
     * already handed to the courier can't be held back from picking, since picking is
     * already done. This was previously ungated. releaseHold() above is deliberately
     * NOT gated — releasing a hold must stay allowed even when with-courier.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void holdOrder(UUID orderId, UUID actorUserId, String reason) {
        if (reason == null || reason.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Hold reason is required");
        UUID tenantId = TenantContext.require();

        if (isPhysicallyWithCourier(orderId, tenantId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order has been handed to courier — contact Bosta to arrange cancellation. " +
                "Pieces will be released once the courier returns them.");
        }

        int updated = jdbc.update(
            "UPDATE warehouse_orders SET on_hold = true, hold_reason = ? " +
            "WHERE id = ? AND tenant_id = ? AND on_hold = false",
            reason.strip(), orderId, tenantId);
        if (updated == 0) {
            Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
                Integer.class, orderId, tenantId);
            if (count == null || count == 0)
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Order is already on hold");
        }
        auditService.record(actorUserId, "hold_order", "order", orderId.toString(), Map.of("reason", reason.strip()));
    }

    /**
     * FR-7.5 — Update COD amount; allowed only while order is pre-pack (new / ready_to_pick) AND its waybill hasn't
     * moved past 'created' ({@link #isPhysicallyWithCourier} — the Hold / Cancel rule, not a copy). The stored status
     * stays 'new' for an order packed outside Traced while Bosta already carries it (2026-12-06), so the status alone
     * let the COD change under the courier → 409 {@link CodFrozenException} (COD_FROZEN_WITH_COURIER).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void updateCod(UUID orderId, UUID actorUserId, java.math.BigDecimal amount) {
        if (amount == null || amount.compareTo(java.math.BigDecimal.ZERO) <= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "COD amount must be greater than 0");
        if (amount.compareTo(java.math.BigDecimal.valueOf(30_000)) > 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "COD amount cannot exceed 30,000 EGP");
        UUID tenantId = TenantContext.require();
        if (isPhysicallyWithCourier(orderId, tenantId)) throw new CodFrozenException();
        int updated = jdbc.update(
            "UPDATE merchant_orders SET cod_amount = ? " +
            "WHERE id = ? AND tenant_id = ? AND status IN ('new', 'ready_to_pick')",
            amount, orderId, tenantId);
        if (updated == 0) {
            String status = jdbc.query(
                "SELECT status FROM merchant_orders WHERE id = ? AND tenant_id = ?",
                rs -> rs.next() ? rs.getString("status") : null,
                orderId, tenantId);
            if (status == null)
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "COD is frozen — order is already " + status);
        }
        auditService.record(actorUserId, "update_cod", "order", orderId.toString(),
            Map.of("amount", amount));
    }

    // ── Cancel ────────────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CancelResult cancelOrder(UUID orderId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        String status = jdbc.query(
            "SELECT status FROM merchant_orders WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString("status") : null,
            orderId, tenantId);
        if (status == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");

        if ("cancelled".equals(status) || "delivered".equals(status) ||
            "returned".equals(status)  || "lost".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order is already in terminal status: " + status);
        }
        // C2 (approved 2026-10-28): a Lookup exchange's replacement order is cancelled only through that exchange's
        // Cancel exchange — cancelling it here would free the piece but leave the request open.
        String lookupExchange = com.traceability.portal.LookupExchangeService.openReferenceFor(jdbc, tenantId, orderId);
        if (lookupExchange != null) {
            throw com.traceability.portal.LookupExchangeException.cancelOrderRefused(lookupExchange);
        }
        if (isPhysicallyWithCourier(orderId, tenantId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order has been handed to courier — contact Bosta to arrange cancellation. " +
                "Pieces will be released once the courier returns them.");
        }

        // Post-pack: all pieces are physically in a box. awaiting_pickup is post-pack too (ClickUp 123ru7v3m7g,
        // approved 2026-11-30): before, it fell through to the pre-pack branch below, which set the order 'cancelled'
        // with its packed allocations and awaiting_pickup pieces left in place — stuck, off every list. An order with
        // packed pieces is never set straight to 'cancelled': it is flagged (cancel_requested_at) and shows on
        // "Packed, not picked up" as Cancelled until it is unpacked; the unpack sets it 'cancelled'. Both callers —
        // the Shopify orders/cancelled webhook and Traced's Cancel button — come through here.
        if ("packed".equals(status) || "self_pickup_pending".equals(status) || "awaiting_pickup".equals(status)) {
            Integer packedCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM allocations a " +
                "JOIN order_items oi ON oi.id = a.order_item_id " +
                "WHERE oi.order_id = ? AND a.tenant_id = ? AND a.status = 'packed'",
                Integer.class, orderId, tenantId);
            int packed = packedCount != null ? packedCount : 0;

            if (packed > 0) {
                jdbc.update(
                    "UPDATE merchant_orders SET cancel_requested_at = COALESCE(cancel_requested_at, now()) " +
                    "WHERE id = ? AND tenant_id = ?",
                    orderId, tenantId);
                // FR-9.11: packed orders can't be on a pickup manifest, but call is idempotent.
                removeFromPickupManifest(orderId, tenantId);
                return new CancelResult("cancel_requested",
                    "Pieces are packed — each piece must be physically unpacked before cancellation completes",
                    packed);
            }
            // packed == 0 fallthrough: shouldn't happen for these statuses, but handle gracefully
        }

        // Pre-pack auto-release: free all reserved pieces
        List<String> reservedPieces = jdbc.queryForList(
            "SELECT a.piece_id FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE oi.order_id = ? AND a.tenant_id = ? AND a.status = 'active'",
            String.class, orderId, tenantId);

        for (String pieceId : reservedPieces) {
            try {
                ledger.transition(pieceId, PieceStatus.RESERVED, PieceStatus.AVAILABLE,
                    "unreserved", actorUserId,
                    new TransitionContext(orderId, null, null, null, null));
            } catch (StateConflictException | IllegalTransitionException e) {
                // Piece already moved (concurrent unscan or earlier release) — skip
            }
        }

        jdbc.update(
            "UPDATE allocations SET status = 'released' " +
            "WHERE order_item_id IN (SELECT id FROM order_items WHERE order_id = ? AND tenant_id = ?) " +
            "  AND status = 'active'",
            orderId, tenantId);

        jdbc.update(
            "UPDATE merchant_orders SET status = 'cancelled'::order_status, cancel_requested_at = NULL " +
            "WHERE id = ? AND tenant_id = ?",
            orderId, tenantId);

        // FR-9.11: pre-pack orders can't be on a manifest, but call is idempotent.
        removeFromPickupManifest(orderId, tenantId);
        return new CancelResult("cancelled", "Order cancelled", 0);
    }

    /**
     * Physically unpacks one packed piece for a post-pack cancellation.
     * Transitions packed → available (event_type='unpacked').
     * When the last packed piece is unpacked, automatically cancels the order.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UnpackResult unpackPiece(UUID orderId, String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireMerchantOrder(orderId, tenantId);

        Integer check = jdbc.queryForObject(
            "SELECT COUNT(*) FROM warehouse_orders " +
            "WHERE id = ? AND tenant_id = ? " +
            "  AND ((cancel_requested_at IS NOT NULL " +
            "        AND status IN ('packed'::order_status, 'self_pickup_pending'::order_status, 'awaiting_pickup'::order_status)) " +
            // A cancelled order still holding packed pieces (the pre-fix awaiting_pickup cancel, ClickUp 123ru7v3m7g).
            "       OR status = 'cancelled'::order_status)",
            Integer.class, orderId, tenantId);
        if (check == null || check == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "No pending cancellation on this order");
        }

        List<Map<String, Object>> allocs = jdbc.queryForList(
            "SELECT a.id, p.status::text AS piece_status FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id JOIN pieces p ON p.id = a.piece_id " +
            "WHERE a.piece_id = ? AND oi.order_id = ? AND a.status = 'packed' AND a.tenant_id = ?",
            pieceId, orderId, tenantId);
        if (allocs.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Piece is not in packed state for this order");
        }

        UUID allocId = (UUID) allocs.get(0).get("id");
        // awaiting_pickup:available is an existing ledger edge; any other state is expected as PACKED so the ledger's
        // race guard refuses it.
        PieceStatus from = "awaiting_pickup".equals(allocs.get(0).get("piece_status"))
            ? PieceStatus.AWAITING_PICKUP : PieceStatus.PACKED;

        ledger.transition(pieceId, from, PieceStatus.AVAILABLE,
            "unpacked", actorUserId,
            new TransitionContext(orderId, null, null, null, null));

        jdbc.update("UPDATE allocations SET status = 'released' WHERE id = ?", allocId);

        Integer remaining = jdbc.queryForObject(
            "SELECT COUNT(*) FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE oi.order_id = ? AND a.tenant_id = ? AND a.status = 'packed'",
            Integer.class, orderId, tenantId);
        int remainingCount = remaining != null ? remaining : 0;

        if (remainingCount == 0) {
            jdbc.update(
                "UPDATE warehouse_orders SET status = 'cancelled'::order_status, cancel_requested_at = NULL " +
                "WHERE id = ? AND tenant_id = ?",
                orderId, tenantId);
            // FR-9.11: packed orders can't be on a manifest, but idempotent.
            removeFromPickupManifest(orderId, tenantId);
            return new UnpackResult(true, 0);
        }

        return new UnpackResult(false, remainingCount);
    }

    // ── Unpack a whole order, then repack it (unpack-order S3, approved 2026-10-31) ──

    /** The reasons a manager can give; stored in each piece event's metadata and the audit row. */
    public static final List<String> UNPACK_REASONS = List.of("customer_edited_order", "packed_wrong_item", "other", "order_cancelled");
    static final int UNPACK_NOTE_MAX = 200;
    private static final com.fasterxml.jackson.databind.ObjectMapper UNPACK_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Unpacks every packed piece of a packed order that is still in the warehouse and puts the order back where it
     * was before packing, NOT cancelled: pieces packed / awaiting_pickup → available (event 'unpacked', existing ledger
     * edges), their allocations released, the order back to 'new' — so it satisfies PICKABLE_SHIPMENT_GATE again on
     * its own (the gate is not touched) and is packed again against its CURRENT line quantities. is_self_pickup is
     * kept, so a self-pickup order goes back to the self-pickup queue. The edit-conflict signal is cleared here (the
     * order is pickable again and follows Shopify). Its waybill and print-batch stamp stay.
     *
     * One transaction, order row locked first; any refusal is thrown before a write, and a ledger StateConflict
     * rolls the whole order back. No Shopify write (packing never changed Shopify) and no Bosta call (Mode B — the
     * COD stays the merchant's to update in Bosta). Owner / manager only (FulfillController).
     *
     * {@code actorIsWorker}: a worker may unpack ONLY an order that needs a repack (ClickUp 123ru7v2cc2, approved
     * 2026-12-01 — RepackNeeded.needsRepack, checked under the order lock); anything else is 403, nothing changed.
     * Owner / manager: unchanged. (The 4-argument overload below is the owner / manager call; it sits after this
     * method so OrderStatusBackwardWriteGuardTest finds the backward write inside the first unpackOrder.)
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UnpackOrderResult unpackOrder(UUID orderId, UUID actorUserId, String reasonCode, String note,
                                         boolean actorIsWorker) {
        UUID tenantId = TenantContext.require();
        String reason = reasonCode == null || reasonCode.isBlank() ? null : reasonCode.trim();
        String cleanNote = note == null || note.isBlank() ? null : note.strip();
        if (reason == null) {
            // Default: "Order cancelled" for a cancelled order (ClickUp 123ru7v3m7g), else "Customer edited the order".
            // queryForList: an unknown / other tenant's order has no row here — the 404 below still decides it.
            reason = jdbc.queryForList(
                "SELECT " + PackedOrderService.ORDER_CANCELLED_SQL + " FROM warehouse_orders o WHERE o.id = ? AND o.tenant_id = ?",
                Boolean.class, orderId, tenantId).contains(Boolean.TRUE) ? "order_cancelled" : "customer_edited_order";
        }
        if (!UNPACK_REASONS.contains(reason) || ("other".equals(reason)
                && (cleanNote == null || cleanNote.length() > UNPACK_NOTE_MAX))) {
            throw new UnpackOrderException(UnpackOrderException.Code.BAD_REASON,
                "Choose a reason. \"Other\" needs a note of up to " + UNPACK_NOTE_MAX + " characters.",
                "اختر سببًا. «سبب آخر» يحتاج ملاحظة حتى " + UNPACK_NOTE_MAX + " حرفًا.");
        }
        if (!"other".equals(reason)) cleanNote = null;

        // Lock the order row first — every check below and the writes see the same order.
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT number, status::text AS status, cancel_requested_at, is_self_pickup, " +
            "       shopify_edit_conflict_diff::text AS edit_diff " +
            "FROM warehouse_orders WHERE id = ? AND tenant_id = ? FOR UPDATE",
            orderId, tenantId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        if (actorIsWorker && !RepackNeeded.needsRepack(jdbc, tenantId, orderId)) {
            throw new org.springframework.security.access.AccessDeniedException(
                "Workers can unpack only an order that was changed in Shopify after packing");
        }
        Map<String, Object> order = rows.get(0);
        String number = (String) order.get("number");
        String n = number != null ? number : orderId.toString().substring(0, 8);
        String status = (String) order.get("status");
        boolean selfPickup = Boolean.TRUE.equals(order.get("is_self_pickup"));

        // A Lookup exchange's replacement is reserved, never picked (C2) — it is never unpacked here either.
        if (com.traceability.portal.LookupExchangeService.isLookupReplacementOrder(jdbc, tenantId, orderId)) {
            throw new UnpackOrderException(UnpackOrderException.Code.LOOKUP_EXCHANGE,
                "Order " + n + " is the replacement of a Lookup exchange. Use Cancel exchange on that request instead.",
                "الطلب " + n + " هو بديل استبدال من البحث. استخدم «إلغاء الاستبدال» في ذلك الطلب بدلاً من ذلك.");
        }
        if (!UNPACKABLE_STATUSES.contains(status)) {
            throw notPacked(n);
        }
        // ClickUp 123ru7v3m7g (approved 2026-11-30): a cancelled / cancel-requested order is unpacked here too and ENDS
        // 'cancelled' — never back in the pick queue. Before, a cancel request refused (CANCEL_REQUESTED) and a
        // 'cancelled' status refused (NOT_PACKED), so its pieces had no way back. Same definition as the packed list.
        boolean cancelled = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT " + PackedOrderService.ORDER_CANCELLED_SQL + " FROM warehouse_orders o WHERE o.id = ? AND o.tenant_id = ?",
            Boolean.class, orderId, tenantId));
        if ("cancelled".equals(status) && !cancelled) throw notPacked(n);
        // Clauses 1 + 2 of OrderLineFreeze, single-order form (incident 2026-11-25: never a tenant-wide plan).
        if (OrderLineFreeze.hasLeftCustody(jdbc, orderId, tenantId)) {
            throw new UnpackOrderException(UnpackOrderException.Code.LEFT_CUSTODY,
                "Order " + n + " has already left with the courier. It can't be unpacked.",
                "الطلب " + n + " خرج بالفعل مع شركة الشحن. لا يمكن فكّه.");
        }
        // A cancelled order never ships, so its waybill's state doesn't decide anything (LEFT_CUSTODY above still
        // refuses when a piece left); the waybill check below is for an order going back to the queue.
        UUID deadBostaLeg = null;
        if (!selfPickup && !cancelled) {
            // The newest forward leg (UUIDv4 is not time-ordered — created_at, id only as the tie-break). Ended or
            // deleted at the courier → unpacking would put the order outside the pickable gate, hidden everywhere.
            List<Map<String, Object>> leg = jdbc.queryForList(
                "SELECT id, provider, internal_state::text AS state, provider_deleted_at FROM shipments " +
                "WHERE order_id = ? AND tenant_id = ? AND shipment_leg = 'forward' " +
                "ORDER BY created_at DESC, id DESC LIMIT 1",
                orderId, tenantId);
            // D3 (approved 2026-11-16, BRK-47903-EG): a waybill deleted in Bosta while still 'created' no longer blocks
            // the unpack when no piece of the order ever left (OrderLineFreeze, D1) — the order goes back to 'new' and
            // waits for its next waybill (Shopify's refulfill links it, D2). Other ended states still refuse.
            boolean deletedBeforeItMoved = !leg.isEmpty() && "created".equals(leg.get(0).get("state"))
                && leg.get(0).get("provider_deleted_at") != null && !OrderLineFreeze.isFrozen(jdbc, orderId, tenantId);
            if (!leg.isEmpty() && !deletedBeforeItMoved
                    && (!"created".equals(leg.get(0).get("state")) || leg.get(0).get("provider_deleted_at") != null)) {
                throw new UnpackOrderException(UnpackOrderException.Code.WAYBILL_ENDED,
                    "The waybill for order " + n + " was cancelled or deleted at the courier. Sort out the waybill first — " +
                    "unpacking now would hide the order.",
                    "بوليصة الطلب " + n + " أُلغيت أو حُذفت لدى شركة الشحن. عالج البوليصة أولاً — فكّ الطلب الآن سيُخفيه.");
            }
            if (deletedBeforeItMoved && "bosta".equals(leg.get(0).get("provider"))) {
                deadBostaLeg = (UUID) leg.get(0).get("id");
            }
        }
        List<Map<String, Object>> session = jdbc.queryForList(
            "SELECT ops.pickup_id, ops.scheduled_date::text AS scheduled_date, ops.scheduled_time_slot " +
            "FROM warehouse_orders o " + PackedOrderService.OPEN_PICKUP_SESSION_LATERAL +
            "WHERE o.id = ? AND o.tenant_id = ? AND ops.pickup_id IS NOT NULL",
            orderId, tenantId);
        if (!session.isEmpty()) {
            Map<String, Object> s = session.get(0);
            String date = (String) s.get("scheduled_date");
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("pickupSessionId", s.get("pickup_id").toString());
            details.put("pickupDate", date);
            details.put("pickupTimeSlot", s.get("scheduled_time_slot"));
            throw new UnpackOrderException(UnpackOrderException.Code.IN_PICKUP_SESSION,
                "Order " + n + " is in an open pickup session" + (date != null ? " (" + date + ")" : "") +
                ". Remove its waybill from that pickup session first, then unpack it.",
                "الطلب " + n + " في جلسة استلام مفتوحة" + (date != null ? " (" + date + ")" : "") +
                ". أزل بوليصته من جلسة الاستلام أولاً، ثم فُكّه.",
                details);
        }
        PackClaim.Holder holder = PackClaim.heldByOther(jdbc, orderId, tenantId, actorUserId);
        if (holder != null) {
            String who = holder.name() != null ? holder.name() : "Another packer";
            String whoAr = holder.name() != null ? holder.name() : "موظف آخر";
            throw new UnpackOrderException(UnpackOrderException.Code.HELD_BY_PACKER,
                who + " has order " + n + " open right now. Try again when they're done.",
                whoAr + " يعمل على الطلب " + n + " الآن. حاول مرة أخرى عندما ينتهي.");
        }

        List<Map<String, Object>> packed = jdbc.queryForList(
            "SELECT a.id AS allocation_id, a.piece_id, p.status::text AS piece_status " +
            "FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id JOIN pieces p ON p.id = a.piece_id " +
            "WHERE oi.order_id = ? AND oi.tenant_id = ? AND a.status = 'packed' " +
            "ORDER BY a.allocated_at, a.id",
            orderId, tenantId);
        if (packed.isEmpty()) throw notPacked(n);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("scope", "order");
        meta.put("reason", reason);
        if (cleanNote != null) meta.put("note", cleanNote);
        String metaJson;
        try {
            metaJson = UNPACK_JSON.writeValueAsString(meta);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("unpack metadata", e);
        }

        // Pieces back to available through the ledger's existing edges (packed:available, awaiting_pickup:available).
        // A StateConflict is NOT caught: it rolls the whole order back.
        List<String> pieceIds = new ArrayList<>();
        for (Map<String, Object> p : packed) {
            String pieceId = (String) p.get("piece_id");
            // Only ever from packed / awaiting_pickup: a piece in any other state is expected as PACKED, so the
            // ledger's race guard refuses it (StateConflict) instead of taking some other edge (e.g. damaged:available).
            PieceStatus from = "awaiting_pickup".equals(p.get("piece_status")) ? PieceStatus.AWAITING_PICKUP : PieceStatus.PACKED;
            ledger.transition(pieceId, from, PieceStatus.AVAILABLE,
                "unpacked", actorUserId, new TransitionContext(orderId, null, null, null, metaJson));
            pieceIds.add(pieceId);
        }
        int released = 0;
        for (Map<String, Object> p : packed) {
            released += jdbc.update("UPDATE allocations SET status = 'released' WHERE id = ? AND status = 'packed'",
                p.get("allocation_id"));
        }
        if (released != packed.size()) {
            throw new IllegalStateException("Released " + released + " of " + packed.size() + " packed allocations");
        }

        if (cancelled) {
            // Cancelled (ClickUp 123ru7v3m7g): the order ends 'cancelled' — a terminal status, outside every pickable
            // and pickup gate — its cancel flag cleared like the guided unpack's last piece.
            int done = jdbc.update(
                "UPDATE warehouse_orders SET status = 'cancelled'::order_status, cancel_requested_at = NULL, " +
                "       locked_by = NULL, locked_at = NULL, shopify_edit_conflict_at = NULL, shopify_edit_conflict_diff = NULL " +
                "WHERE id = ? AND tenant_id = ? AND status::text IN ('packed', 'awaiting_pickup', 'self_pickup_pending', 'cancelled')",
                orderId, tenantId);
            if (done != 1) throw new IllegalStateException("Order " + orderId + " changed status during unpack");
            removeFromPickupManifest(orderId, tenantId);
            Map<String, Object> audit = new LinkedHashMap<>();
            audit.put("reason", reason);
            if (cleanNote != null) audit.put("note", cleanNote);
            audit.put("previousStatus", status);
            audit.put("cancelled", true);
            audit.put("pieceIds", pieceIds);
            // Never silent: no Shopify write — packing never changed Shopify, and a Shopify cancel already released or
            // restocked the units itself (an unpack is not a return restock, so no +1 is ever queued).
            audit.put("shopify", SHOPIFY_UNPACK_NO_WRITE);
            if (order.get("edit_diff") != null) audit.put("shopifyEditDiff", order.get("edit_diff"));
            auditService.record(actorUserId, "order_unpacked", "order", orderId.toString(), audit);
            return new UnpackOrderResult(orderId, number, pieceIds.size(), status, "cancelled", selfPickup);
        }

        // APPROVED BACKWARD ORDER-STATUS WRITE (Marawan, 2026-10-31, unpack-order decision 1): packed /
        // awaiting_pickup / self_pickup_pending → 'new'. This is the ONLY code path allowed to move an order back to
        // a pickable status (OrderStatusBackwardWriteGuardTest); 'new' + the kept is_self_pickup puts it back in the
        // right queue. The edit-conflict signal clears with it (the diff is kept in the audit row).
        int updated = jdbc.update(
            "UPDATE warehouse_orders SET status = 'new'::order_status, locked_by = NULL, locked_at = NULL, " +
            "       shopify_edit_conflict_at = NULL, shopify_edit_conflict_diff = NULL " +
            "WHERE id = ? AND tenant_id = ? AND status::text IN ('packed', 'awaiting_pickup', 'self_pickup_pending')",
            orderId, tenantId);
        if (updated != 1) throw new IllegalStateException("Order " + orderId + " changed status during unpack");
        // D2 (2026-11-16): reopened → follows Shopify again; a line stored at 0 while the order looked frozen takes
        // Shopify's current quantity (the ingest's code path).
        int linesRestored = com.traceability.integrations.shopify.ShopifySyncService
            .restoreAddedLineQuantities(jdbc, tenantId, orderId);
        // BROEK BRK-48413-EG (2026-12-11): the waybill Bosta deleted was kept 'created' only because the parcel was
        // packed on it (BostaDeletionService KEPT_PIECES_OUT). Unpacked, the leg is left exactly as it is — still
        // 'created', so the order stays the newest-leg-'created' order the pickable gate wants (in the queue, its stock
        // reserved). Closing it here hid the order and released its stock until a new waybill arrived (review fix,
        // 2026-12-11). The re-link after commit links a waybill the merchant already booked again; the link itself
        // closes the dead leg in the same transaction as the new leg's INSERT (ShipmentLinkService.createOrFindShipment).

        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("reason", reason);
        if (linesRestored > 0) audit.put("linesRestored", linesRestored);
        if (cleanNote != null) audit.put("note", cleanNote);
        audit.put("previousStatus", status);
        audit.put("pieceIds", pieceIds);
        if (order.get("edit_diff") != null) audit.put("shopifyEditDiff", order.get("edit_diff"));
        if (deadBostaLeg != null) audit.put("deletedWaybillRelink", deadBostaLeg.toString());
        auditService.record(actorUserId, "order_unpacked", "order", orderId.toString(), audit);
        if (deadBostaLeg != null && bostaRelink != null) {
            com.traceability.integrations.bosta.BostaRelink relink = bostaRelink.getIfAvailable();
            if (relink != null) relink.relinkAfterCommit(tenantId, orderId, "unpack_deleted_waybill");
        }

        return new UnpackOrderResult(orderId, number, pieceIds.size(), status, "new", selfPickup);
    }

    /** Owner / manager unpack — {@link #unpackOrder(UUID, UUID, String, String, boolean)} with actorIsWorker false. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UnpackOrderResult unpackOrder(UUID orderId, UUID actorUserId, String reasonCode, String note) {
        return unpackOrder(orderId, actorUserId, reasonCode, note, false);
    }

    private static final Set<String> UNPACKABLE_STATUSES = Set.of("packed", "awaiting_pickup", "self_pickup_pending", "cancelled");

    /** Audit value on an unpack of a cancelled order: no Shopify write, and why. */
    public static final String SHOPIFY_UNPACK_NO_WRITE = "no_write: packing never changed Shopify";

    private static UnpackOrderException notPacked(String n) {
        return new UnpackOrderException(UnpackOrderException.Code.NOT_PACKED,
            "Order " + n + " isn't packed, so there is nothing to unpack.",
            "الطلب " + n + " غير مغلّف، فلا يوجد ما يُفك.");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * FR-9.11 — Removes all pickup_shipments rows whose shipment belongs to this order.
     * Idempotent: if the order has no shipment or was never on a manifest, this is a no-op.
     * Called from cancelOrder() success branches and unpackPiece() auto-cancel path.
     * Also called from ShopifyWebhookProcessorJob.handleOrderCancelled() unconditionally,
     * which is the only path that cleans up awaiting_pickup manifest rows (since those orders
     * 409 out of cancelOrder() before reaching this code).
     */
    @Transactional
    public void removeFromPickupManifest(UUID orderId) {
        UUID tenantId = TenantContext.require();
        removeFromPickupManifest(orderId, tenantId);
    }

    private void removeFromPickupManifest(UUID orderId, UUID tenantId) {
        jdbc.update(
            "DELETE FROM pickup_shipments " +
            "WHERE tenant_id = ? " +
            "  AND shipment_id IN (" +
            "      SELECT id FROM shipments WHERE order_id = ? AND tenant_id = ?" +
            "  )",
            tenantId, orderId, tenantId);
    }

    /**
     * ALREADY_SHIPPED eligibility guard for scan()/complete() — see CLAUDE.md invariant
     * "Pick scan() and complete() must re-verify eligibility server-side via
     * shipment_status_history, never trusting the queue list filter alone."
     *
     * Reads shipment_status_history (append-only), never shipments.internal_state — the
     * live column is exactly what a Bosta "back at hub" webhook can blindly rewind to
     * 'created' (see BostaWebhookJob.applyMappedState()'s monotonic-vs-created guard,
     * added for the same 2026-08-23 incident this guard defends against independently).
     * Self-pickup orders never get a forward shipment, so this always returns false for
     * them — no carve-out needed.
     */
    static final String NOT_PICKABLE_MESSAGE =
        "This is an exchange made in Lookup — its piece is already reserved and goes out when the tracking number is entered";

    /**
     * C2 — status-based refusal for a Lookup exchange's replacement order (and only that): not in a pickable status
     * ('confirmed' until it leaves, then 'with_courier'). PICKABLE_SHIPMENT_GATE is not touched; regular and portal
     * orders never match.
     */
    private boolean isUnpickableLookupReplacement(UUID orderId, UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM merchant_orders o WHERE o.id = ? AND o.tenant_id = ? " +
            "  AND o.status::text NOT IN " + com.traceability.portal.LookupExchangeService.PICKABLE_STATUSES_SQL + ") " +
            "AND " + "EXISTS (SELECT 1 FROM return_requests rr WHERE rr.replacement_order_id = ? AND rr.tenant_id = ? " +
            "  AND rr.origin = 'lookup')", Boolean.class, orderId, tenantId, orderId, tenantId));
    }

    /** S3c: a Shopify-native exchange Shopify hasn't released yet (ShopifyShadowOrders.heldSql). */
    static final String HELD_FOR_RELEASE_MESSAGE =
        "This exchange is waiting for release in Shopify — keep the piece aside and pack it once Shopify releases it";
    static final String HELD_FOR_RELEASE_MESSAGE_AR =
        "هذا الاستبدال في انتظار الإفراج عنه في شوبيفاي — احتفظ بالقطعة جانباً وجهّزها بعد الإفراج عنه";
    /** S3c: a Shopify-native exchange whose reservation ended (declined / cancelled / fulfilled in Shopify). */
    static final String SHADOW_ENDED_MESSAGE =
        "This exchange ended in Shopify — there is nothing left to pack";

    private boolean hasEverShippedPastCreated(UUID orderId, UUID tenantId) {
        return OrderLineFreeze.hasShippedPastCreated(jdbc, orderId, tenantId);
    }

    /**
     * S1 (ClickUp 123ru7v34j5): the order's newest forward leg (created_at, id only as the tie-break) is a Bosta waybill
     * confirmed deleted ({@link PackSessionStore#WAYBILL_DELETED_IN_BOSTA}) or suspected deleted
     * ({@link PackSessionStore#WAYBILL_SUSPECTED_IN_BOSTA}) in Bosta — never packed; else null. A self-pickup order
     * doesn't ship on a waybill and is never refused here. Reads BostaDeletionService's ONE definitions; the pickable
     * gate itself is untouched.
     */
    private String waybillInBosta(UUID orderId, UUID tenantId) {
        List<Map<String, Object>> leg = jdbc.queryForList(
            "SELECT s.provider::text AS provider, " +
            "       " + com.traceability.integrations.bosta.BostaDeletionService.deletedSql("s") + " AS deleted, " +
            "       " + com.traceability.integrations.bosta.BostaDeletionService.suspectedOrDeletedSql("s") + " AS suspected " +
            // shipments only: a self-pickup order never has a forward leg (prod 2026-12-01: 0 with a Bosta one),
            // so "no Bosta forward leg → null" already leaves it alone
            "FROM shipments s " +
            "WHERE s.order_id = ? AND s.tenant_id = ? AND s.shipment_leg = 'forward' " +
            "ORDER BY s.created_at DESC, s.id DESC LIMIT 1",
            orderId, tenantId);
        if (leg.isEmpty() || !"bosta".equals(leg.get(0).get("provider"))) return null;
        if (Boolean.TRUE.equals(leg.get(0).get("deleted"))) return PackSessionStore.WAYBILL_DELETED_IN_BOSTA;
        if (Boolean.TRUE.equals(leg.get(0).get("suspected"))) return PackSessionStore.WAYBILL_SUSPECTED_IN_BOSTA;
        return null;
    }

    /**
     * P4a: every by-order write first proves the order is a warehouse order (warehouse_orders —
     * never a portal pre-connect order, V163; a Shopify-native exchange shadow order is one, S3a V216). scan / unscan / complete / unpack reach the order
     * through order_items and allocations, so without this a portal order's lines could be picked.
     * A missing or portal order answers 404, like every other by-order endpoint.
     */
    private void requireMerchantOrder(UUID orderId, UUID tenantId) {
        Boolean found = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM warehouse_orders WHERE id = ? AND tenant_id = ?)",
            Boolean.class, orderId, tenantId);
        if (!Boolean.TRUE.equals(found)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }
    }

    /**
     * Public "physically with Bosta" gate — the SAME predicate and SQL as
     * {@link #hasEverShippedPastCreated}, exposed under a clearer name for callers
     * outside the pick-flow (cancelOrder(), holdOrder() below, and
     * OrderController.detail()'s physicallyWithCourier field). One query, no
     * second (SQL or client-side) derivation — every caller routes through this.
     */
    public boolean isPhysicallyWithCourier(UUID orderId, UUID tenantId) {
        return hasEverShippedPastCreated(orderId, tenantId);
    }

    static final String ALREADY_SHIPPED_MESSAGE = "This order's shipment has already left 'created' — pick/pack is no longer possible";

    /** A pick-flow refusal: the code scan() answers and its English message. */
    public record PickRefusal(String code, String messageEn) {}

    /**
     * Super admin A2b — read-only: what {@link #scan} / {@link #complete} would refuse this order with before looking at
     * any piece, or null. The SAME private guards, in the SAME order (ALREADY_SHIPPED, waybill deleted / suspected in
     * Bosta, a Lookup exchange's replacement, a held / ended Shopify-exchange shadow) — no copied rule. Writes nothing.
     * Caller's tenant context and transaction.
     */
    public PickRefusal pickRefusal(UUID orderId, UUID tenantId) {
        if (hasEverShippedPastCreated(orderId, tenantId)) {
            return new PickRefusal("ALREADY_SHIPPED", ALREADY_SHIPPED_MESSAGE);
        }
        String inBosta = waybillInBosta(orderId, tenantId);
        if (inBosta != null) {
            WaybillInBostaException e = WaybillInBostaException.of(inBosta);
            return new PickRefusal(e.errorCode(), e.messageEn());
        }
        if (isUnpickableLookupReplacement(orderId, tenantId)) return new PickRefusal("NOT_PICKABLE", NOT_PICKABLE_MESSAGE);
        ShopifyShadowOrders.PickState shadow = ShopifyShadowOrders.pickState(jdbc, tenantId, orderId);
        if (shadow == ShopifyShadowOrders.PickState.HELD) return new PickRefusal("HELD_FOR_RELEASE", HELD_FOR_RELEASE_MESSAGE);
        if (shadow == ShopifyShadowOrders.PickState.ENDED) return new PickRefusal("NOT_PICKABLE", SHADOW_ENDED_MESSAGE);
        return null;
    }

    private void requirePickableStatus(UUID orderId, UUID tenantId) {
        List<String> rows = jdbc.queryForList(
            "SELECT status FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            String.class, orderId, tenantId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        String s = rows.get(0);
        if (!"new".equals(s) && !"ready_to_pick".equals(s)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order status '" + s + "' cannot be picked");
        }
    }

    private boolean isOrderFullyScanned(UUID orderId, UUID tenantId) {
        Integer remaining = jdbc.queryForObject(
            "SELECT COUNT(*) FROM order_items oi " +
            "WHERE oi.order_id = ? AND oi.tenant_id = ? " +
            "  AND oi.quantity > COALESCE((" +
            "      SELECT COUNT(*) FROM allocations a " +
            "      WHERE a.order_item_id = oi.id AND a.status IN ('active','packed')" +
            "  ), 0)",
            Integer.class, orderId, tenantId);
        return remaining != null && remaining == 0;
    }

    private List<Map<String, Object>> getItemsWithAllocations(UUID orderId, UUID tenantId) {
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT oi.id, oi.variant_id, v.sku, v.title AS variant_title, " +
            "       p.title AS product_title, oi.quantity, " +
            // Pack-line image: V69 products.image_url (Shopify CDN URL, one per product,
            // nullable). Quoted alias keeps the camelCase key. No Shopify call at pack time.
            "       p.image_url AS \"imageUrl\", " +
            "       COALESCE((" +
            "           SELECT COUNT(*) FROM allocations a " +
            "           WHERE a.order_item_id = oi.id AND a.status IN ('active','packed')" +
            "       ), 0) AS allocated " +
            "FROM order_items oi " +
            "JOIN variants v ON v.id = oi.variant_id " +
            "JOIN products p ON p.id = v.product_id " +
            "WHERE oi.order_id = ? AND oi.tenant_id = ? " +
            "ORDER BY oi.id",
            orderId, tenantId);

        for (Map<String, Object> item : items) {
            UUID itemId = (UUID) item.get("id");
            List<Map<String, Object>> pieces = jdbc.queryForList(
                "SELECT a.piece_id, a.status AS allocation_status, " +
                "       p.barcode, p.status AS piece_status " +
                "FROM allocations a " +
                "JOIN pieces p ON p.id = a.piece_id " +
                "WHERE a.order_item_id = ? AND a.status IN ('active','packed') " +
                "ORDER BY a.allocated_at",
                itemId);
            item.put("allocatedPieces", pieces);
        }
        return items;
    }

    // ── Shopify line-item edit (FR-3.6) ──────────────────────────────────────

    // Sentinel: system/webhook-originated transitions use null actor (same as cancelOrder path).
    // actor_user_id = null in piece_events means no human is responsible.
    private static final UUID SHOPIFY_WEBHOOK_ACTOR = null;

    // The only order_status values FulfillService itself ever actually writes past pick
    // start — see completePack()/ShipmentLinkService. 'with_courier'/'returning'/terminal
    // values are NOT included here on purpose: nothing in this codebase ever sets
    // orders.status to any of those either (it caps out at 'awaiting_pickup' and a
    // shipment's own internal_state carries all further progress) — including them would
    // be exactly the same "matching a value that never occurs" mistake this fix removes.
    // An order that's genuinely terminal (delivered/returned/lost/cancelled) always has
    // zero active allocations by the time it gets there (cancellation releases them;
    // delivery never leaves them 'active') — see hasActiveAllocation() below, which
    // handles that case correctly without needing its own explicit branch.
    private static final Set<String> PAST_PACKING_STATUSES = Set.of(
        "packed", "self_pickup_pending", "awaiting_pickup");

    /**
     * Handles the allocation and exception-signalling side of a Shopify line-item edit.
     * Called by ShopifyWebhookProcessorJob before the order-row upsert so the pre-edit
     * order_items are still intact for the release queries.
     *
     * Routing (does NOT use the raw order_status "picking" value — orders.status is never
     * actually set to 'picking' anywhere in this codebase, confirmed by a full-repo write-
     * site grep; the previous version's {@code "picking".equals(orderStatus)} branch and
     * its pre-pick early-return were both permanently unreachable/over-broad as a result —
     * see the FR-3.6 diagnosis):
     *   - past packing (packed/self_pickup_pending/awaiting_pickup, PAST_PACKING_STATUSES):
     *     don't touch allocations, raise the exception. These ARE reliably written.
     *   - otherwise, keyed on whether picking has actually started — an EXISTS check
     *     against allocations.status='active' (the same ground truth getQueue()'s
     *     scanned_units and VariantStockService's committed() derivation already use, and
     *     the only signal that's synchronous with the real scan/unscan/pack actions):
     *       - active allocation exists → release for removed/reduced lines, raise exception.
     *       - none exist → true no-op (genuinely untouched order, or already-terminal one).
     *
     * @param orderId     order whose line items changed
     * @param orderStatus current order_status string (pre-edit)
     * @param diffJson    JSON representation of the diff for the exception description
     * @param removedExternalIds  external_ids of lines removed from Shopify payload
     * @param releaseCountByExternalId  external_id → how many active allocations to release (reduced qty)
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void handleShopifyLineItemEdit(
            UUID orderId,
            String orderStatus,
            String diffJson,
            List<String> removedExternalIds,
            Map<String, Integer> releaseCountByExternalId) {

        UUID tenantId = TenantContext.require();

        if (PAST_PACKING_STATUSES.contains(orderStatus)) {
            setEditConflictSignal(orderId, tenantId, diffJson);
            return;
        }

        if (!hasActiveAllocation(orderId, tenantId)) {
            return; // nothing scanned yet (or already terminal) — no allocation changes, no exception
        }

        // Release active allocations for fully removed lines
        for (String extId : removedExternalIds) {
            releaseActiveAllocsForItem(orderId, tenantId, extId, Integer.MAX_VALUE);
        }
        // Release excess allocations for reduced-qty lines
        for (Map.Entry<String, Integer> e : releaseCountByExternalId.entrySet()) {
            releaseActiveAllocsForItem(orderId, tenantId, e.getKey(), e.getValue());
        }
        setEditConflictSignal(orderId, tenantId, diffJson);
    }

    // Same active-allocation ground truth as getQueue()'s scanned_units / VariantStockService's
    // committed() derivation — an order is "being picked right now" iff at least one of its
    // order_items has an active (scanned-but-not-yet-packed) allocation, never a status string.
    private boolean hasActiveAllocation(UUID orderId, UUID tenantId) {
        Boolean exists = jdbc.queryForObject(
            "SELECT EXISTS ( " +
            "    SELECT 1 FROM allocations a " +
            "    JOIN order_items oi ON oi.id = a.order_item_id " +
            "    WHERE oi.order_id = ? AND oi.tenant_id = ? AND a.status = 'active' " +
            ")",
            Boolean.class, orderId, tenantId);
        return Boolean.TRUE.equals(exists);
    }

    private void releaseActiveAllocsForItem(UUID orderId, UUID tenantId,
                                             String externalId, int maxRelease) {
        List<Map<String, Object>> allocs = jdbc.queryForList(
            "SELECT a.id, a.piece_id " +
            "FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE oi.order_id = ? AND oi.tenant_id = ? AND oi.external_id = ? " +
            "  AND a.status = 'active' " +
            "ORDER BY a.id " +
            "LIMIT ?",
            orderId, tenantId, externalId, maxRelease);

        for (Map<String, Object> alloc : allocs) {
            String pieceId = (String) alloc.get("piece_id");
            UUID   allocId = (UUID)   alloc.get("id");
            try {
                ledger.transition(pieceId, PieceStatus.RESERVED, PieceStatus.AVAILABLE,
                    "unreserved", SHOPIFY_WEBHOOK_ACTOR,
                    new TransitionContext(orderId, null, null, null, null));
            } catch (StateConflictException | IllegalTransitionException ex) {
                // piece already moved (concurrent unscan / earlier release) — skip
            }
            jdbc.update("UPDATE allocations SET status = 'released' WHERE id = ?", allocId);
        }
    }

    /**
     * Stamps the edit-conflict signal on the order (idempotent via COALESCE on timestamp).
     * diff_json is overwritten on each call so the latest diff is always present.
     */
    public void setEditConflictSignal(UUID orderId, UUID tenantId, String diffJson) {
        jdbc.update(
            "UPDATE merchant_orders " +
            "SET shopify_edit_conflict_at   = COALESCE(shopify_edit_conflict_at, now()), " +
            "    shopify_edit_conflict_diff  = ?::jsonb " +
            "WHERE id = ? AND tenant_id = ?",
            diffJson, orderId, tenantId);
    }

    // ── Result types ──────────────────────────────────────────────────────────

    public record GatherListResponse(
            Instant          generatedAt,
            int              orderCount,
            List<GatherRow>  rows) {}

    /** needed = remaining-to-gather (order_item quantity minus active+packed allocations
     *  already scanned for it), not the raw order quantity — see getGatherList() javadoc.
     *  displayName = ProductDisplayName.compose(product, variant) — "product - variant" (the
     *  piece label prints the same two parts on separate rows); name/sku are kept as the raw
     *  variant fields alongside it. */
    public record GatherRow(
            UUID         variantId,
            String       name,
            String       sku,
            String       displayName,
            int          needed,
            int          availableCount,
            boolean      shortage,
            List<String> orderNumbers) {}

    public record CancelResult(
            String status,
            String message,
            int    remainingPacked) {}

    /** Unpack-order S3: what unpackOrder did. status is 'new' (is_self_pickup unchanged), or 'cancelled' for a cancelled order. */
    public record UnpackOrderResult(UUID orderId, String orderNumber, int pieces, String previousStatus,
                                    String status, boolean selfPickup) {}

    public record UnpackResult(
            boolean cancelled,
            int     remainingPacked) {}

    static final String UNTAGGED_SCAN_MESSAGE =
        "This piece has no barcode yet (untagged) — it gets one when a label is stuck on and scanned";

    /** Kashier S7b — a plan-held piece scanned at pick. */
    public static final String PLAN_HELD_EN = "Held by your plan — upgrade to sell it";
    public static final String PLAN_HELD_AR = "محجوزة بسبب باقتك — قم بالترقية لبيعها";
    static final String RETURNED_NEEDS_INSPECTION_EN =
        "This piece came back from the courier — run it through Scan returns first";
    static final String RETURNED_NEEDS_INSPECTION_AR =
        "هذه القطعة رجعت من شركة الشحن — مرّرها على مسح المرتجعات أولاً";

    /**
     * {@code messageAr}: set only on the flexible-labeling refusals whose text the server words (a label for
     * another product, a voided label, no untagged piece left) — the screens then show message / messageAr as
     * sent. Null (and left out of the JSON) everywhere else, so every other response is unchanged.
     */
    public record ScanResult(
            boolean  success,
            String   code,
            String   message,
            String   pieceId,
            String   barcode,
            UUID     variantId,
            UUID     orderItemId,
            int      allocatedCount,
            int      requiredQuantity,
            boolean  allComplete,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String   messageAr) {

        static ScanResult success(String pieceId, String barcode, UUID variantId,
                                  UUID orderItemId, int allocated, int required,
                                  boolean allComplete) {
            return new ScanResult(true, "SCANNED", null, pieceId, barcode,
                variantId, orderItemId, allocated, required, allComplete, null);
        }

        static ScanResult rejected(String code, String message) {
            return new ScanResult(false, code, message, null, null, null, null, 0, 0, false, null);
        }

        static ScanResult rejectedLocalized(String code, String messageEn, String messageAr) {
            return new ScanResult(false, code, messageEn, null, null, null, null, 0, 0, false, messageAr);
        }
    }
}
