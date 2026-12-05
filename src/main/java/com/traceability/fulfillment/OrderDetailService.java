package com.traceability.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.fulfillment.OrderController.AllocatedPiece;
import com.traceability.fulfillment.OrderController.AttemptEntry;
import com.traceability.fulfillment.OrderController.DeliveryHistoryEntry;
import com.traceability.fulfillment.OrderController.OrderCourier;
import com.traceability.fulfillment.OrderController.OrderDetail;
import com.traceability.fulfillment.OrderController.OrderItem;
import com.traceability.fulfillment.OrderController.ReturnedUnit;
import com.traceability.fulfillment.OrderController.ShipmentDetail;
import com.traceability.fulfillment.OrderController.TimelineItem;
import com.traceability.inventory.FulfillService;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * Decision 17 (super admin A2b, 2026-12-05) — the order drawer's detail and merged timeline, moved verbatim out of
 * {@link OrderController} (which delegates; its {@code @PreAuthorize} stays there). ONE derivation of an order's
 * detail: the merchant drawer and the super admin order view both read it — never a second copy.
 * Callers run it with the tenant set (TenantContext); every read is under that tenant's RLS.
 */
@org.springframework.stereotype.Service
public class OrderDetailService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final FulfillService fulfillService;
    private int badgeOverdueDays = 3;
    private int badgeLinkGraceMinutes = 60;

    public OrderDetailService(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager txm,
                              FulfillService fulfillService) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tx = new TransactionTemplate(txm);
        this.fulfillService = fulfillService;
    }

    /**
     * Which relation the drawer reads the ORDER ROW from (super admin A2b, approved 2026-12-05). Every other read
     * (lines, pieces, legs, history, derivations) is shared and unchanged.
     * <ul>
     *   <li>{@code MERCHANT} — {@code warehouse_orders} (every order but portal pre-connect rows). Every merchant
     *       caller passes it — {@link OrderController} only ever calls the one-argument forms.</li>
     *   <li>{@code ADMIN_ALL_KINDS} — the {@code orders} table: every order kind, portal pre-connect and
     *       Shopify-exchange shadow rows included. Super admin only, read-only, by an id from hatch #18 or a link in
     *       an admin view, under the record's own tenant (RLS). Referenced only from {@code com.traceability.admin}
     *       ({@code AdminAllKindsScopeGuardTest}).</li>
     * </ul>
     */
    public enum Scope { MERCHANT, ADMIN_ALL_KINDS }

    /**
     * The ONE member naming the {@code orders} table here (OrdersTableAccessGuardTest MUST_INCLUDE, "super admin,
     * read-only, by id from hatch #18, every order kind"). header / cancelPending / shippingBadgeFrom /
     * timelineHeader are the MERCHANT queries with {@code warehouse_orders} → {@code orders} — nothing else differs
     * (OrderDetailAdminScopeTest records both scopes' SQL and compares). {@code facts}: the admin view's extra
     * order facts (kind, redaction, which customer fields exist, the reveal values) — read only by
     * {@link #adminOrderFacts}.
     */
    private String adminOrderSql(String which) {
        return switch (which) {
            case "header" -> """
                SELECT o.id, o.number, o.customer_name, o.customer_phone,
                       o.address, o.payment_method, o.cod_amount,
                       o.status, o.on_hold, o.hold_reason,
                       o.placed_at, o.created_at, o.bosta_link_status, o.not_traced_at,
                       o.external_id, st.shop_domain,
                       (e.id IS NOT NULL) AS is_exchange
                FROM orders o
                LEFT JOIN exchanges e ON e.outbound_order_id = o.id AND e.tenant_id = o.tenant_id
                LEFT JOIN stores st ON st.id = o.store_id
                WHERE o.id = ?
                  AND o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                """;
            case "cancelPending" -> "SELECT " + OrderStatusDeriver.cancelPendingSql("o") + " FROM orders o WHERE o.id = ?";
            case "shippingBadgeFrom" -> "FROM orders o WHERE o.id = ? AND o.tenant_id = ?";
            case "timelineHeader" -> """
                SELECT o.placed_at, o.created_at, (e.id IS NOT NULL) AS is_exchange
                FROM orders o
                LEFT JOIN exchanges e ON e.outbound_order_id = o.id AND e.tenant_id = o.tenant_id
                WHERE o.id = ?
                  AND o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                """;
            case "facts" -> """
                SELECT o.number, o.external_id, o.origin, o.pii_redacted_at, o.customer_name, o.customer_phone,
                       COALESCE(o.address::text, o.shopify_address::text) AS address_text
                FROM orders o
                WHERE o.id = ? AND o.tenant_id = ?
                """;
            default -> throw new IllegalArgumentException(which);
        };
    }

    /** The admin order view's facts about the row itself — keys: external_id, origin, pii_redacted_at, customer_name,
     *  customer_phone, address_text, number; null when the order isn't this tenant's. ADMIN_ALL_KINDS only. */
    public Map<String, Object> adminOrderFacts(UUID orderId, Scope scope) {
        if (scope != Scope.ADMIN_ALL_KINDS) throw new IllegalArgumentException("admin only");
        List<Map<String, Object>> rows = jdbc.queryForList(adminOrderSql("facts"), orderId, TenantContext.require());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** As a Spring bean (the admin order view): the same badge settings as OrderController. */
    @org.springframework.beans.factory.annotation.Autowired
    public void configureShippingBadge(
            @org.springframework.beans.factory.annotation.Value("${orders.shipping-badge.overdue-days:3}") int overdueDays,
            @org.springframework.beans.factory.annotation.Value("${orders.shipping-badge.link-grace-minutes:60}") int graceMinutes) {
        setShippingBadgeConfig(overdueDays, graceMinutes);
    }

    void setShippingBadgeConfig(int overdueDays, int graceMinutes) {
        this.badgeOverdueDays = overdueDays;
        this.badgeLinkGraceMinutes = graceMinutes;
    }

    /** Whether "awaiting Bosta booking" can apply at all: the tenant ships with Bosta (or a simulated courier). */
    boolean tenantShipsWithBosta(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM courier_accounts WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active') " +
            "    OR EXISTS (SELECT 1 FROM tenant_courier_simulation WHERE tenant_id = ?)",
            Boolean.class, tenantId, tenantId));
    }

    /** V248 — of {@code ids}, the orders that are a defect replacement's replacement order (ReplacementRule). */
    Set<String> replacementOrders(List<String> ids) {
        if (ids.isEmpty()) return Set.of();
        UUID tenantId = TenantContext.require();
        String[] arr = ids.toArray(new String[0]);
        return new HashSet<>(jdbc.queryForList(
            "SELECT order_id::text FROM (" + com.traceability.portal.ReplacementRule.REPLACEMENT_ORDERS_SQL + ") r",
            String.class, tenantId, arr, tenantId, arr));
    }

    public OrderController.OrderDetail detail(UUID orderId) {
        return detail(orderId, Scope.MERCHANT);
    }

    /** The drawer's detail; {@code scope} picks only which relation the order row is read from (see {@link Scope}). */
    public OrderController.OrderDetail detail(UUID orderId, Scope scope) {
        return tx.execute(txs -> {

            // Fetch order row — explicit tenant filter is defense-in-depth on top of RLS.
            OrderDetail order = jdbc.query(
                scope == Scope.MERCHANT ? """
                SELECT o.id, o.number, o.customer_name, o.customer_phone,
                       o.address, o.payment_method, o.cod_amount,
                       o.status, o.on_hold, o.hold_reason,
                       o.placed_at, o.created_at, o.bosta_link_status, o.not_traced_at,
                       o.external_id, st.shop_domain,
                       (e.id IS NOT NULL) AS is_exchange
                FROM warehouse_orders o
                LEFT JOIN exchanges e ON e.outbound_order_id = o.id AND e.tenant_id = o.tenant_id
                LEFT JOIN stores st ON st.id = o.store_id
                WHERE o.id = ?
                  AND o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                """ : adminOrderSql("header"),
                rs -> {
                    if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
                    Object addr = null;
                    String addrJson = rs.getString("address");
                    if (addrJson != null) {
                        try { addr = mapper.readValue(addrJson, Object.class); } catch (Exception e) { addr = addrJson; }
                    }
                    return new OrderDetail(
                        rs.getObject("id", UUID.class).toString(),
                        rs.getString("number"),
                        rs.getString("customer_name"),
                        rs.getString("customer_phone"),
                        addr,
                        rs.getString("payment_method"),
                        rs.getBigDecimal("cod_amount"),
                        rs.getString("status"),
                        rs.getBoolean("on_hold"),
                        rs.getString("hold_reason"),
                        rs.getTimestamp("placed_at") != null ? rs.getTimestamp("placed_at").toInstant() : null,
                        rs.getTimestamp("created_at").toInstant(),
                        null, null,  // items + shipments filled below
                        rs.getString("bosta_link_status"),
                        rs.getTimestamp("not_traced_at") != null ? rs.getTimestamp("not_traced_at").toInstant() : null,
                        rs.getBoolean("is_exchange"),
                        null,  // derivedStatus filled below
                        buildShopifyOrderUrl(rs.getString("shop_domain"), rs.getString("external_id")),
                        false,  // physicallyWithCourier filled below
                        null,   // shippingBadge filled below
                        null    // shopifyReturns filled below
                    );
                }, orderId);

            // Fetch order items + variants + product titles
            List<OrderItem> items = fetchItems(orderId);

            // Fetch all shipments (both legs) with raw for attempt history.
            // ORDER BY: forward before return, newest first within each leg.
            List<ShipmentDetail> shipments = jdbc.query(
                """
                SELECT sh.id, sh.tracking_number, sh.provider,
                       sh.internal_state, sh.shipment_leg::text AS shipment_leg,
                       CASE WHEN sh.provider = 'generic' THEN COALESCE(sh.carrier_name, '') END AS generic_carrier,
                       CASE WHEN sh.provider = 'generic' THEN
                           (SELECT t.shipment_status FROM order_fulfillment_tracking t
                             WHERE t.tenant_id = sh.tenant_id AND t.order_id = sh.order_id
                               AND t.shopify_fulfillment_id = sh.shopify_fulfillment_id
                             ORDER BY t.last_seen_at DESC NULLS LAST LIMIT 1) END AS shopify_shipment_status,
                       sh.number_of_attempts,
                       -- Canonical attempt count, leg-aware: ndr_codes.category matches
                       -- shipment_leg's own value ('forward'/'return' are identical
                       -- strings on both sides) — no CASE needed. severity='normal'
                       -- excludes the return leg's 26-30 codes (courier-side evidence of
                       -- loss/tamper, not attempts; harmless no-op on the forward leg,
                       -- whose codes are all 'normal' already). LEFT JOIN — exception_code
                       -- has no FK to ndr_codes; fail-open on "code present but unmapped"
                       -- (still counts, so an unrecognized code is never silently dropped
                       -- and undercounted), fail-closed on "no code at all" (states
                       -- 101/102/103 typically carry none — not an attempt).
                       (SELECT COUNT(*) FROM shipment_status_history h2
                        LEFT JOIN ndr_codes n ON n.code = h2.exception_code
                        WHERE h2.shipment_id = sh.id AND h2.internal_state = 'exception'
                          AND h2.exception_code IS NOT NULL
                          AND (n.category = sh.shipment_leg::text OR n.category IS NULL)
                          AND (n.severity = 'normal' OR n.severity IS NULL)
                       ) AS failed_delivery_attempts,
                       sh.awb_url, sh.exception_code, sh.exception_reason,
                       sh.is_delayed, sh.sla_breached, sh.scheduled_at,
                       sh.courier_name, sh.courier_phone, sh.last_failure_reason,
                       sh.raw::text AS raw_json
                FROM shipments sh
                WHERE order_id = ?
                ORDER BY shipment_leg ASC, created_at DESC
                """,
                (rs, i) -> {
                    UUID shipmentId = rs.getObject("id", UUID.class);

                    // Extract per-attempt history from raw.
                    List<AttemptEntry> attempts = List.of();
                    String rawJson = rs.getString("raw_json");
                    if (rawJson != null) {
                        try {
                            JsonNode raw = mapper.readTree(rawJson);
                            JsonNode attArr = raw.path("attempts");
                            if (attArr.isArray()) {
                                List<AttemptEntry> list = new ArrayList<>();
                                for (JsonNode a : attArr) {
                                    String succeededAt = a.path("succeededAt").asText(null);
                                    boolean succeeded = (succeededAt != null && !succeededAt.isBlank())
                                        || a.path("state").asInt(-1) == 3;
                                    JsonNode aStar = a.path("star");
                                    String aCourierName  = nullIfBlank(aStar.path("name").asText(null));
                                    String aCourierPhone = nullIfBlank(aStar.path("phone").asText(null));
                                    String reason = nullIfBlank(a.path("exception").path("reason").asText(null));
                                    list.add(new AttemptEntry(
                                        a.path("attemptDate").asText(null),
                                        a.path("type").asText(null),
                                        succeeded, aCourierName, aCourierPhone, reason));
                                }
                                attempts = List.copyOf(list);
                            }
                        } catch (Exception ignored) {}
                    }

                    // Fetch delivery history for this specific shipment leg.
                    List<DeliveryHistoryEntry> history = jdbc.query(
                        """
                        SELECT internal_state, provider_state, exception_code,
                               exception_reason, occurred_at
                        FROM shipment_status_history
                        WHERE shipment_id = ?
                        ORDER BY occurred_at ASC
                        """,
                        (hrs, j) -> new DeliveryHistoryEntry(
                            hrs.getString("internal_state"),
                            hrs.getObject("provider_state", Integer.class),
                            hrs.getObject("exception_code", Integer.class),
                            hrs.getString("exception_reason"),
                            hrs.getTimestamp("occurred_at").toInstant()
                        ), shipmentId);

                    Instant scheduledAt = rs.getTimestamp("scheduled_at") != null
                        ? rs.getTimestamp("scheduled_at").toInstant() : null;

                    String internalState = rs.getString("internal_state");

                    return new ShipmentDetail(
                        shipmentId.toString(),
                        rs.getString("tracking_number"),
                        rs.getString("provider"),
                        internalState,
                        rs.getString("shipment_leg"),
                        rs.getInt("number_of_attempts"),
                        rs.getInt("failed_delivery_attempts"),
                        rs.getString("awb_url"),
                        rs.getObject("exception_code", Integer.class),
                        rs.getString("exception_reason"),
                        rs.getObject("is_delayed", Boolean.class),
                        rs.getObject("sla_breached", Boolean.class),
                        scheduledAt,
                        rs.getString("courier_name"),
                        rs.getString("courier_phone"),
                        rs.getString("last_failure_reason"),
                        attempts,
                        history,
                        OrderStatusDeriver.deriveLegStatus(internalState, rs.getString("provider")),
                        rs.getString("generic_carrier"),
                        rs.getString("shopify_shipment_status"));
                }, orderId);

            // Latest forward-leg shipment status inputs — deliberately a standalone query,
            // NOT shipments.get(0) (that list is ordered by created_at DESC per LEG, i.e.
            // forward vs return, not "latest overall" within a leg the way this needs).
            // Mirrors list()'s LATERAL exactly — same ORDER BY created_at DESC, id DESC —
            // so the two paths can never derive a different DerivedOrderStatus for the same
            // order (see OrderStatusListDetailParityTest). UUIDv4 is not time-ordered —
            // order by created_at, never id. The max_progress_rank CASE must stay in sync
            // with OrderStatusDeriver.PROGRESS_RANK — same caveat as the LATERAL in list().
            Map<String, Object> fwd = jdbc.query(
                """
                SELECT internal_state, number_of_attempts,
                       exception_code, is_delayed, sla_breached, provider::text AS provider,
                       -- Canonical attempt count — see the funnel()/summary()/list()
                       -- LATERALs' identical comment (LEFT JOIN, fail-open on unmapped
                       -- codes, fail-closed on no code). Kept in sync manually across all four.
                       (SELECT COUNT(*) FROM shipment_status_history h2
                        LEFT JOIN ndr_codes n ON n.code = h2.exception_code
                        WHERE h2.shipment_id = sh.id AND h2.internal_state = 'exception'
                          AND h2.exception_code IS NOT NULL
                          AND (n.category = 'forward' OR n.category IS NULL)
                       ) AS failed_delivery_attempts,
                       COALESCE(
                           (SELECT MAX(CASE h.internal_state
                                       WHEN 'created'      THEN 1
                                       WHEN 'with_courier'  THEN 2
                                       WHEN 'returning'     THEN 3
                                       WHEN 'exception'     THEN 0
                                   END)
                            FROM shipment_status_history h
                            WHERE h.shipment_id = sh.id),
                           CASE sh.internal_state
                               WHEN 'created'      THEN 1
                               WHEN 'with_courier'  THEN 2
                               WHEN 'returning'     THEN 3
                               WHEN 'exception'     THEN 0
                           END
                       ) AS max_progress_rank
                FROM shipments sh
                WHERE order_id = ?
                  AND tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                  AND shipment_leg = 'forward'
                  AND provider_deleted_at IS NULL   -- OrderStatusDeriver.LIVE_FORWARD_LEG_SQL
                ORDER BY created_at DESC, id DESC
                LIMIT 1
                """,
                rs -> {
                    if (!rs.next()) return null;
                    Map<String, Object> m = new HashMap<>();
                    m.put("internal_state", rs.getString("internal_state"));
                    m.put("failed_delivery_attempts", rs.getInt("failed_delivery_attempts"));
                    m.put("number_of_attempts", rs.getInt("number_of_attempts"));
                    m.put("exception_code", rs.getObject("exception_code", Integer.class));
                    m.put("is_delayed", rs.getObject("is_delayed", Boolean.class));
                    m.put("sla_breached", rs.getObject("sla_breached", Boolean.class));
                    m.put("max_progress_rank", rs.getObject("max_progress_rank", Integer.class));
                    m.put("provider", rs.getString("provider"));
                    return m;
                }, orderId);

            boolean cancelPending = Boolean.TRUE.equals(jdbc.queryForObject(
                scope == Scope.MERCHANT
                    ? "SELECT " + OrderStatusDeriver.cancelPendingSql("o") + " FROM warehouse_orders o WHERE o.id = ?"
                    : adminOrderSql("cancelPending"),
                Boolean.class, orderId));
            OrderStatusDeriver.DerivedOrderStatus derived = OrderStatusDeriver.derive(
                OrderStatusDeriver.statusForDerive(order.status(), cancelPending),
                fwd != null ? (String) fwd.get("internal_state") : null,
                fwd != null ? (Integer) fwd.get("max_progress_rank") : null,
                fwd != null ? (Integer) fwd.get("number_of_attempts") : 0,
                fwd != null ? (Integer) fwd.get("failed_delivery_attempts") : 0,
                fwd != null ? (Integer) fwd.get("exception_code") : null,
                fwd != null ? (Boolean) fwd.get("is_delayed") : null,
                fwd != null ? (Boolean) fwd.get("sla_breached") : null,
                order.notTracedAt() != null,
                fwd != null ? (String) fwd.get("provider") : null);

            // Same predicate FulfillService.cancelOrder()/holdOrder() enforce — one query,
            // no second derivation (see FulfillService.isPhysicallyWithCourier()).
            boolean physicallyWithCourier =
                fulfillService.isPhysicallyWithCourier(orderId, TenantContext.require());

            return new OrderDetail(
                order.id(), order.number(), order.customerName(), order.customerPhone(),
                order.address(), order.paymentMethod(), order.codAmount(),
                order.status(), order.onHold(), order.holdReason(),
                order.placedAt(), order.createdAt(),
                items, shipments, order.bostaLinkStatus(), order.notTracedAt(),
                order.isExchange(), derived, order.shopifyOrderUrl(), physicallyWithCourier,
                shippingBadge(orderId, scope),
                new com.traceability.returncases.ShopifyReturnsView(jdbc).cardsForOrder(orderId),
                com.traceability.inventory.ShippedOutsideTraced.offer(jdbc, TenantContext.require(), orderId),
                courier(orderId),
                replacementOrders(List.of(orderId.toString())).isEmpty() ? null : Boolean.TRUE,
                repackNeeded(orderId));
        });
    }

    /** ClickUp 123ru7v2cc2: the change when the order needs a repack (RepackNeeded — the one rule), else null. */
    private com.traceability.inventory.RepackNeeded.Change repackNeeded(UUID orderId) {
        UUID tenantId = TenantContext.require();
        if (!com.traceability.inventory.RepackNeeded.needsRepack(jdbc, tenantId, orderId)) return null;
        return com.traceability.inventory.RepackNeeded.changes(jdbc, tenantId, List.of(orderId)).get(orderId);
    }

    /** 2026-11-09: the drawer's courier block — see {@link OrderCourier}; null (omitted) for a Bosta order. */
    private OrderCourier courier(UUID orderId) {
        UUID tenantId = TenantContext.require();
        Map<String, Object> fwd = jdbc.query(
            "SELECT sh.provider::text AS provider, sh.carrier_name FROM shipments sh " +
            "WHERE sh.order_id = ? AND sh.tenant_id = ? AND sh.shipment_leg = 'forward' " +
            "ORDER BY sh.created_at DESC, sh.id DESC LIMIT 1",
            rs -> rs.next() ? Map.<String, Object>of("provider", rs.getString(1),
                "name", rs.getString(2) == null ? "" : rs.getString(2)) : null, orderId, tenantId);
        if (fwd != null) {
            if ("bosta".equals(fwd.get("provider"))) return null;
            String name = (String) fwd.get("name");
            return new OrderCourier((String) fwd.get("provider"), name.isBlank() ? null : name);
        }
        return tenantShipsWithBosta(tenantId) ? null : new OrderCourier(null, null);
    }

    /** V139: the detail page's shipping badge — same inputs and derivation as the list. */
    private OrderShippingBadge shippingBadge(UUID orderId, Scope scope) {
        UUID tenantId = TenantContext.require();
        boolean shipsWithBosta = tenantShipsWithBosta(tenantId);
        return jdbc.query(
            "SELECT o.status, o.is_self_pickup, o.shipping_carrier_class, o.shipping_carrier_name, o.placed_at, " +
            "       (SELECT sh.internal_state FROM shipments sh WHERE sh.order_id = o.id AND sh.tenant_id = o.tenant_id " +
            "          AND sh.shipment_leg = 'forward' AND sh.provider_deleted_at IS NULL ORDER BY sh.created_at DESC, sh.id DESC LIMIT 1) AS forward_state, " +
            "       (SELECT sh.provider::text FROM shipments sh WHERE sh.order_id = o.id AND sh.tenant_id = o.tenant_id " +
            "          AND sh.shipment_leg = 'forward' AND sh.provider_deleted_at IS NULL ORDER BY sh.created_at DESC, sh.id DESC LIMIT 1) AS forward_provider, " +
            "       (SELECT sh.carrier_name FROM shipments sh WHERE sh.order_id = o.id AND sh.tenant_id = o.tenant_id " +
            "          AND sh.shipment_leg = 'forward' AND sh.provider_deleted_at IS NULL ORDER BY sh.created_at DESC, sh.id DESC LIMIT 1) AS forward_carrier_name, " +
            "       " + OrderShippingBadge.bostaLinkProblemSql(badgeLinkGraceMinutes) + " AS bosta_link_problem " +
            (scope == Scope.MERCHANT ? "FROM warehouse_orders o WHERE o.id = ? AND o.tenant_id = ?" : adminOrderSql("shippingBadgeFrom")),
            rs -> rs.next() ? OrderShippingBadge.derive(rs.getString("status"), rs.getBoolean("is_self_pickup"),
                rs.getString("forward_state"), rs.getString("shipping_carrier_class"), rs.getString("shipping_carrier_name"),
                rs.getBoolean("bosta_link_problem"),
                rs.getTimestamp("placed_at") != null ? rs.getTimestamp("placed_at").toInstant() : null,
                Instant.now(), badgeOverdueDays, shipsWithBosta,
                rs.getString("forward_provider"), rs.getString("forward_carrier_name")) : null,
            orderId, tenantId);
    }

    // ── merged trace timeline — GET /orders/{id}/timeline (Orders rebuild pass (b)) ────
    //
    // Union across real recorded sources only — order creation, piece_events (pick/pack),
    // shipments (AWB linkage, relabeled onto the earliest real shipment_status_history row
    // when one exists — see step 4 below), shipment_status_history (courier waypoints +
    // attempt failures). No source is synthesized. "Inventory reserved" is NOT one of these
    // sources — committed inventory is derived on every read from order_items/order.status
    // (see CatalogController), never a stored event; there is no discrete timestamp to
    // show honestly, so it is omitted rather than approximated. A "Packed" row only
    // appears when a real piece_events 'pack' row exists for this order —
    // packedConfirmed (OrderStatusDeriver) can be true via the shipment-rank branch alone
    // (Mode-B early-webhook-match) with no pack event ever recorded; this endpoint shows
    // less in that case rather than fabricating a time.
    //
    // kind is presentational only, computed AFTER the union+sort: every
    // shipment_status_history 'exception' row is 'fail'; the LAST row in final (phase,
    // occurred_at) order (if not already 'fail') becomes 'now'; everything else 'done'.
    // This never competes with OrderStatusDeriver — both read the same underlying rows, so
    // the drawer's Current-state card (derivedStatus) and this endpoint's 'now' row agree
    // by construction, not by cross-checking each other.
    /**
     * {@code source}: G3 — where a generic (non-Bosta courier) leg's state came from (pickup_scan,
     * inferred_handover, shopify, manual, return_scan — V173). Absent from the JSON for every Bosta row.
     */
    public List<OrderController.TimelineItem> timeline(UUID orderId) {
        return timeline(orderId, Scope.MERCHANT);
    }

    /** The merged timeline; {@code scope} as in {@link #detail(UUID, Scope)}. */
    public List<OrderController.TimelineItem> timeline(UUID orderId, Scope scope) {
        // tx.execute() (TransactionTemplate), not @Transactional — same reason as
        // detail(): this method issues many sequential jdbc calls that must share ONE
        // bound connection for TenantAwareConnection's SET LOCAL app.current_tenant to
        // stay in effect across all of them (SET LOCAL only persists for the life of an
        // open transaction). @Transactional-via-AOP-proxy would also work in the real
        // Spring-managed bean, but tx.execute() is the robust, already-established choice
        // for a multi-statement read in this file.
        return tx.execute(txs -> {
            // is_exchange via the SAME join list()/detail() already use — not an
            // external_id string-prefix check.
            Map<String, Object> order = jdbc.query(
                scope == Scope.MERCHANT ? """
                SELECT o.placed_at, o.created_at, (e.id IS NOT NULL) AS is_exchange
                FROM warehouse_orders o
                LEFT JOIN exchanges e ON e.outbound_order_id = o.id AND e.tenant_id = o.tenant_id
                WHERE o.id = ?
                  AND o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                """ : adminOrderSql("timelineHeader"),
                rs -> {
                    if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
                    Map<String, Object> m = new HashMap<>();
                    Timestamp placedAt = rs.getTimestamp("placed_at");
                    Timestamp createdAt = rs.getTimestamp("created_at");
                    m.put("placed_at", (placedAt != null ? placedAt : createdAt).toInstant());
                    m.put("is_exchange", rs.getBoolean("is_exchange"));
                    return m;
                }, orderId);

            List<TimelineItem> items = new ArrayList<>();

            // 1. Order created — omitted for exchanges (synthetic Model-A order created in
            // the SAME map()-time transaction as its forward shipment — ExchangeService.
            // map() — no real customer-facing placement moment exists; the timeline starts
            // at the Bosta leg instead, added below).
            if (!(Boolean) order.get("is_exchange")) {
                items.add(new TimelineItem(
                    (Instant) order.get("placed_at"), "order_created", null, null, null, "done"));
            }

            // 2. Picked — collapsed by DISTINCT actor (handoffs preserve custody as
            // separate rows), each timestamped at that actor's FIRST scan. Resolved off
            // piece_events directly, never allocations (the getSessionPieces staleness class).
            jdbc.query(
                """
                SELECT pe.actor_user_id, MIN(pe.occurred_at) AS first_scan_at, u.name AS actor_name
                FROM piece_events pe
                LEFT JOIN users u ON u.id = pe.actor_user_id
                WHERE pe.order_id = ? AND pe.event_type = 'scan' AND pe.to_status = 'reserved'
                GROUP BY pe.actor_user_id, u.name
                ORDER BY first_scan_at ASC
                """,
                (rs, i) -> items.add(new TimelineItem(
                    rs.getTimestamp("first_scan_at").toInstant(), "picked_up",
                    rs.getString("actor_name"), null, null, "done")),
                orderId);

            // 3. Packed — a single real event in practice (one FulfillService.complete()
            // call packs every reserved piece for the order in one transaction, one actor);
            // omitted entirely if absent, never inferred from packedConfirmed.
            jdbc.query(
                """
                SELECT pe.occurred_at, u.name AS actor_name
                FROM piece_events pe
                LEFT JOIN users u ON u.id = pe.actor_user_id
                WHERE pe.order_id = ? AND pe.event_type = 'pack'
                ORDER BY pe.occurred_at ASC
                LIMIT 1
                """,
                rs -> {
                    if (rs.next()) {
                        items.add(new TimelineItem(rs.getTimestamp("occurred_at").toInstant(),
                            "packed", rs.getString("actor_name"), null, null, "done"));
                    }
                    return null;
                }, orderId);

            // 4. AWB linked + courier waypoints — union across EVERY shipment on this order
            // (both legs, and every re-ship attempt), not just the latest forward shipment
            // list()/detail() use for status display. A re-shipped order genuinely was
            // handed to Bosta twice; showing both is the complete truth, not a bug.
            //
            // AWB-linked timestamp/detail: prefer the EARLIEST real shipment_status_history
            // row for this shipment (whatever its state) over the synthetic
            // shipments.created_at — a real Bosta row at (near-)the same instant as our own
            // ingestion time otherwise renders twice (e.g. "Handed to Bosta" + "Label
            // created" both at 12:21:29 AM for Mode-B orders). Falls back to
            // shipments.created_at ONLY when the shipment has zero status rows yet (just
            // linked, no Bosta webhook received) — the AWB is still a true fact to show, not
            // hide, until a real row exists to carry it instead. Once any real row exists,
            // created_at is never consulted again.
            //
            // Consecutive-collapse (2b): fold a run of shipment_status_history rows sharing
            // the same (internal_state, exception_code) key down to its first occurrence — a
            // repeated webhook re-polling the same state, not a real transition.
            // CONSECUTIVE ONLY: a with_courier -> exception -> with_courier sequence keeps
            // BOTH with_courier rows since they aren't adjacent in the run — the second one
            // is a genuine re-attempt, not a re-poll. Mirrors groupHistory()'s existing
            // frontend precedent (OrderDetail.tsx) exactly, including that same-code
            // exceptions fold like any other repeated state; different codes never merge.
            List<Map<String, Object>> shipmentRows = jdbc.queryForList(
                "SELECT id, created_at, tracking_number, shipment_leg::text AS shipment_leg, " +
                "       (provider = 'generic') AS generic " +
                "FROM shipments WHERE order_id = ? ORDER BY created_at ASC, id ASC",
                orderId);
            for (Map<String, Object> s : shipmentRows) {
                UUID shipmentId = (UUID) s.get("id");
                boolean isReturn = "return".equals(s.get("shipment_leg"));
                String tracking = (String) s.get("tracking_number");

                List<Map<String, Object>> historyRows = jdbc.queryForList(
                    """
                    SELECT h.internal_state, h.occurred_at, h.exception_code, h.exception_reason,
                           n.category AS ndr_category, h.source
                    FROM shipment_status_history h
                    LEFT JOIN ndr_codes n ON n.code = h.exception_code
                    WHERE h.shipment_id = ?
                    ORDER BY h.occurred_at ASC, h.id ASC
                    """, shipmentId);

                // G3: a generic leg has no courier label-creation row — its first history row is a real handover
                // (pickup_scan / inferred_handover), never folded into the AWB-linked marker, which keeps the
                // moment Traced learned the waybill (the shipment row's created_at).
                boolean generic = Boolean.TRUE.equals(s.get("generic"));
                Instant awbAt = historyRows.isEmpty() || generic
                    ? ((Timestamp) s.get("created_at")).toInstant()
                    : ((Timestamp) historyRows.get(0).get("occurred_at")).toInstant();
                items.add(new TimelineItem(
                    // 2026-11-09: a generic (non-Bosta courier) leg says "Waybill linked", never "Bosta AWB Linked".
                    awbAt, generic ? (isReturn ? "return_waybill_linked" : "waybill_linked")
                                   : (isReturn ? "return_awb_linked" : "awb_linked"),
                    null, null, tracking, "done"));

                // The earliest history row is subsumed into the AWB-linked marker above
                // UNLESS it's itself a real failure — an exception must never be silently
                // absorbed into a bland "done" marker, even at the cost of two rows at the
                // same instant (a genuine AWB-exists fact and a genuine first-contact
                // failure are two different truths, not a duplicate).
                boolean firstIsException = !historyRows.isEmpty()
                    && "exception".equals(historyRows.get(0).get("internal_state"));
                int startIdx = (!historyRows.isEmpty() && !firstIsException && !generic) ? 1 : 0;

                // Run-key seeded from the subsumed row (when there is one) so an immediate
                // repeat of that same state right after linking still folds away; null when
                // the loop itself will emit row 0 (nothing to seed from yet).
                String lastRunKey = startIdx == 1
                    ? runKey((String) historyRows.get(0).get("internal_state"),
                             (Integer) historyRows.get(0).get("exception_code"))
                    : null;

                // "Back at Bosta hub" tracking (forward leg only) — a 'created' row is only
                // ever the AWB-Linked/label-creation moment on its FIRST appearance (already
                // handled above). Any LATER 'created' row on this same shipment means the
                // parcel physically bounced back to Bosta after already being with the
                // courier at least once — relabel that event, don't call it "Label created"
                // again. reachedWithCourier is set from the raw internal_state of every row
                // this shipment ever had, INCLUDING the subsumed row-0 (which still proves
                // physical custody even though its own TimelineItem became the awb_linked
                // marker, not a shipment_state_with_courier row) and including rows that 2b
                // is about to collapse away as re-poll duplicates (the custody fact is real
                // regardless of whether a distinct row renders for it).
                boolean reachedWithCourier = !historyRows.isEmpty()
                    && "with_courier".equals(historyRows.get(0).get("internal_state"));

                for (int i = startIdx; i < historyRows.size(); i++) {
                    Map<String, Object> row = historyRows.get(i);
                    String state = (String) row.get("internal_state");
                    Integer exceptionCode = (Integer) row.get("exception_code");
                    String key = runKey(state, exceptionCode);
                    boolean isRepoll = key.equals(lastRunKey);
                    lastRunKey = key;
                    if ("with_courier".equals(state)) reachedWithCourier = true;
                    if (isRepoll) {
                        continue; // consecutive re-poll of the same state — not a new event
                    }

                    boolean isException = "exception".equals(state);
                    // Same fail-open/fail-closed rule as the canonical count above: a
                    // present-but-unmapped code still counts as an attempt failure (never
                    // silently relabel a real problem as a generic waypoint); no code at
                    // all (states 101/102/103) does not.
                    String ndrCategory = (String) row.get("ndr_category");
                    boolean isAttemptFailure = isException && !isReturn && exceptionCode != null
                        && (ndrCategory == null || "forward".equals(ndrCategory));
                    String eventKey;
                    if (isAttemptFailure) {
                        eventKey = "delivery_attempt_failed";
                    } else if (!isReturn && "created".equals(state) && reachedWithCourier) {
                        // Reset back to 'created' AFTER already reaching the courier at least
                        // once — a real bounce-back, not the original label-creation moment.
                        // No fabricated hub location beyond the label text itself.
                        eventKey = "back_at_bosta_hub";
                    } else {
                        eventKey = (isReturn ? "return_shipment_state_" : "shipment_state_") + state;
                    }
                    items.add(new TimelineItem(
                        ((Timestamp) row.get("occurred_at")).toInstant(), eventKey, null, null,
                        isException ? (String) row.get("exception_reason") : null,
                        isException ? "fail" : "done", (String) row.get("source")));
                }
            }

            // 4b. Shopify waybill changes (V200 / V202) — each decision Traced recorded: followed ('done', old → new)
            // or not followed ('fail', with its reason). Formatting-only changes and blanked numbers aren't shown.
            jdbc.query(
                """
                SELECT c.created_at, c.outcome, c.reason, c.old_tracking_number, c.new_tracking_number
                FROM shipment_tracking_changes c
                WHERE c.order_id = ? AND c.kind <> 'cosmetic' AND c.outcome IN ('applied', 'refused')
                  AND c.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                ORDER BY c.created_at ASC, c.id ASC
                """,
                (rs, i) -> {
                    boolean applied = "applied".equals(rs.getString("outcome"));
                    items.add(new TimelineItem(rs.getTimestamp("created_at").toInstant(),
                        applied ? "waybill_changed_in_shopify" : "waybill_change_not_followed", null, null,
                        rs.getString("old_tracking_number") + " → " + rs.getString("new_tracking_number"),
                        applied ? "done" : "fail", null, applied ? null : rs.getString("reason")));
                    return null;
                }, orderId);

            // 5. Phase-primary, occurred_at-within-phase (2c) — order created always first;
            // return-leg events always last (occurred_at ASC within that group); every
            // OTHER forward-side event (picked_up, packed, awb_linked,
            // delivery_attempt_failed, shipment_state_*) sorted purely by occurred_at ASC,
            // no warehouse-vs-courier sub-rank. warehouse-before-courier is NOT a real
            // invariant — in Mode B the AWB is linked before physical pick/pack, so forcing
            // awb_linked after picked_up/packed fabricated a sequence that never happened
            // (live order #2212096474: real AWB-link time was right after order_created,
            // days before pick/pack, but the old 3-way phaseRank still rendered it last).
            // return-after-forward IS a real invariant (a return leg cannot start before
            // the forward leg it's returning), so that's the only phase boundary kept.
            // List.sort is a STABLE sort (TimSort) — ties on (phaseRank, occurredAt) keep
            // insertion order, the deterministic secondary tiebreak, never id as a time
            // proxy. This must NOT regroup a real with_courier -> exception -> with_courier
            // interleaving: all three are forward-phase (rank 1), so the comparator falls
            // through to occurredAt and preserves their real order exactly — 2b's
            // per-shipment collapse already ran before this global merge, so both
            // with_courier rows are already the correct, distinct rows by the time this
            // sort sees them.
            items.sort(Comparator.comparingInt((TimelineItem i) -> phaseRank(i.eventKey()))
                .thenComparing(TimelineItem::occurredAt));

            // 6. kind: fail rows stay fail; the chronologically-last row becomes 'now'
            // unless it's already 'fail' (a delivery_failed order's last row IS the
            // failure — the mockup shows this exact case staying 'fail', not flipping to 'now').
            if (!items.isEmpty()) {
                int lastIdx = items.size() - 1;
                TimelineItem last = items.get(lastIdx);
                if (!"fail".equals(last.kind())) {
                    items.set(lastIdx, new TimelineItem(
                        last.occurredAt(), last.eventKey(), last.actorName(),
                        last.locationName(), last.detail(), "now", last.source(), last.reasonKey()));
                }
            }

            return items;
        });
    }

    // Consecutive-collapse fold key (2b) — mirrors groupHistory()'s frontend precedent
    // (OrderDetail.tsx) exactly: exception rows key on (state + code) so two different NDR
    // codes never merge into one row; every other state keys on itself.
    private static String runKey(String state, Integer exceptionCode) {
        return "exception".equals(state)
            ? "exception:" + (exceptionCode == null ? "null" : exceptionCode)
            : state;
    }

    // Phase ordering (2c) — only two real boundaries: order_created is always first, and a
    // return leg can never start before the forward leg it's returning, so return-leg
    // events are always last. Everything else (picked_up, packed, awb_linked,
    // delivery_attempt_failed, shipment_state_*) is ONE undivided forward-phase bucket,
    // ordered purely by occurred_at — warehouse-before-courier is not a real invariant (in
    // Mode B the AWB links before pick/pack) and must not be enforced as one. Prefix-matched
    // rather than an exhaustive per-state enum so any future shipment_internal_state value
    // is classified automatically by which eventKey-building branch produced it.
    private static int phaseRank(String eventKey) {
        if ("order_created".equals(eventKey)) return 0;
        if ("return_awb_linked".equals(eventKey) || "return_waybill_linked".equals(eventKey)
            || eventKey.startsWith("return_shipment_state_")) return 2;
        return 1; // picked_up, packed, awb_linked, delivery_attempt_failed, back_at_bosta_hub, shipment_state_*
    }

    private static String nullIfBlank(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    // Orders-rebuild pass (a) — pure URL transform on already-stored data, same pattern as
    // the frontend's shopifyThumbUrl(). external_id is always stored in GID form
    // ("gid://shopify/Order/123", both the GraphQL import path and the REST-payload path use
    // admin_graphql_api_id — see ShopifySyncService) — take the trailing numeric segment.
    // Null on anything unparseable rather than emitting a dead link.
    private static String buildShopifyOrderUrl(String shopDomain, String externalId) {
        if (shopDomain == null || externalId == null) return null;
        String numericId = externalId.substring(externalId.lastIndexOf('/') + 1);
        if (numericId.isEmpty() || !numericId.chars().allMatch(Character::isDigit)) return null;
        return "https://" + shopDomain + "/admin/orders/" + numericId;
    }

    private List<OrderItem> fetchItems(UUID orderId) {
        // Fetch items — tenant filter on oi is defense-in-depth.
        List<Map<String, Object>> rows = jdbc.queryForList(
            """
            SELECT oi.id AS item_id, oi.variant_id, oi.quantity,
                   v.title AS variant_title, v.sku,
                   p.title AS product_title, p.image_url,
                   -- Shopify order edits: a line that arrived after the order left Traced custody is stored
                   -- at 0 (OrderLineFreeze) while Shopify still counts it — never in the parcel.
                   (oi.quantity = 0 AND COALESCE(oi.current_qty, 0) > 0) AS added_after_shipping
            FROM order_items oi
            JOIN variants v  ON v.id = oi.variant_id
            JOIN products p  ON p.id = v.product_id
            WHERE oi.order_id = ?
              AND oi.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
            ORDER BY oi.id
            """, orderId);

        // Every line's pieces in one read, grouped by line.
        Map<UUID, List<AllocatedPiece>> piecesByItem = new HashMap<>();
        jdbc.query(OrderController.ORDER_PIECES_SQL, (org.springframework.jdbc.core.RowCallbackHandler) rs ->
            piecesByItem.computeIfAbsent(rs.getObject("order_item_id", UUID.class), k -> new ArrayList<>())
                .add(new AllocatedPiece(
                    rs.getString("piece_id"),
                    rs.getString("barcode"),
                    rs.getString("status"),
                    rs.getString("return_state"),
                    rs.getString("short_code"))),
            orderId);

        // Untracked units of each line that came back (OrderReturnState.UNITS_SQL), graded at arrival.
        Map<UUID, List<ReturnedUnit>> unitsByItem = new HashMap<>();
        jdbc.query(OrderReturnState.UNITS_SQL + " WHERE u.order_id = ? ORDER BY u.order_item_id, u.unit_no",
            (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                unitsByItem.computeIfAbsent(rs.getObject("order_item_id", UUID.class), k -> new ArrayList<>())
                    .add(new ReturnedUnit(rs.getInt("unit_no"), rs.getString("grade"))),
            orderId);

        // Shopify-native returns S2: lines that are a Shopify exchange line → the return's name.
        Map<UUID, String> exchangeFor = new com.traceability.returncases.ShopifyReturnsView(jdbc).exchangeLineReturnNames(orderId);

        List<OrderItem> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            UUID itemId = (UUID) row.get("item_id");
            List<AllocatedPiece> pieces = piecesByItem.getOrDefault(itemId, List.of());

            items.add(new OrderItem(
                itemId.toString(),
                (String) row.get("product_title"),
                (String) row.get("variant_title"),
                (String) row.get("sku"),
                ((Number) row.get("quantity")).intValue(),
                (String) row.get("image_url"),
                pieces,
                Boolean.TRUE.equals(row.get("added_after_shipping")),
                unitsByItem.getOrDefault(itemId, List.of()),
                exchangeFor.get(itemId)
            ));
        }
        return items;
    }
}
