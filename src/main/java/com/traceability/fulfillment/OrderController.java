package com.traceability.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.identity.CustomUserDetails;
import com.traceability.inventory.ExceptionService;
import com.traceability.inventory.FulfillService;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final OrderNotesService notesService;
    private final FulfillService fulfillService;
    /** Orders "Needs attention" source. Null only when a test builds the controller without it (5-arg
     *  constructor): needsAttention is then null and rows carry no attention reasons. */
    private final com.traceability.inventory.ExceptionService exceptionService;
    private int badgeOverdueDays = 3;
    private int badgeLinkGraceMinutes = 60;

    @org.springframework.beans.factory.annotation.Autowired
    public void setShippingBadgeConfig(
            @org.springframework.beans.factory.annotation.Value("${orders.shipping-badge.overdue-days:3}") int overdueDays,
            @org.springframework.beans.factory.annotation.Value("${orders.shipping-badge.link-grace-minutes:60}") int graceMinutes) {
        this.badgeOverdueDays = overdueDays;
        this.badgeLinkGraceMinutes = graceMinutes;
    }

    /** Whether "awaiting Bosta booking" can apply at all: the tenant ships with Bosta (or a simulated courier). */
    private boolean tenantShipsWithBosta(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM courier_accounts WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active') " +
            "    OR EXISTS (SELECT 1 FROM tenant_courier_simulation WHERE tenant_id = ?)",
            Boolean.class, tenantId, tenantId));
    }

    public OrderController(JdbcTemplate jdbc, ObjectMapper mapper,
                           PlatformTransactionManager txm, OrderNotesService notesService,
                           FulfillService fulfillService) {
        this(jdbc, mapper, txm, notesService, fulfillService, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OrderController(JdbcTemplate jdbc, ObjectMapper mapper,
                           PlatformTransactionManager txm, OrderNotesService notesService,
                           FulfillService fulfillService,
                           com.traceability.inventory.ExceptionService exceptionService) {
        this.jdbc   = jdbc;
        this.mapper = mapper;
        this.tx     = new TransactionTemplate(txm);
        this.notesService = notesService;
        this.fulfillService = fulfillService;
        this.exceptionService = exceptionService;
    }

    /**
     * The order's latest live forward leg — the row selection every Orders tab shares (the summary's tab
     * counts and the list's deliveryState filter): alias {@code sh}, used inside a LATERAL aliased {@code s}.
     * UUIDv4 is not time-ordered — order by created_at, never id.
     */
    public static final String LATEST_FORWARD_LEG_SQL = """
            FROM shipments sh
            WHERE order_id = o.id AND tenant_id = o.tenant_id
              AND shipment_leg = 'forward'
              AND provider_deleted_at IS NULL   -- OrderStatusDeriver.LIVE_FORWARD_LEG_SQL
            ORDER BY created_at DESC, id DESC
            LIMIT 1
        """;

    /** The In transit / Delivered / Returns tab predicate: the latest live forward leg's raw state. One
     *  definition — the summary counts and the list filter both append it, so count == list. */
    static final String DELIVERY_STATE_FILTER_SQL = " AND s.internal_state = ?::shipment_internal_state";

    /** The orders list's sort. placed_at first, then import time; id only as the last tie-break so offset
     *  pages never overlap or skip a row. */
    static final String LIST_ORDER_SQL = " ORDER BY o.placed_at DESC NULLS LAST, o.created_at DESC, o.id DESC ";

    /** Orders "Needs attention" filter — the id set from ONE ExceptionService.openAttentionOrderIds() call. */
    static final String ATTENTION_FILTER_SQL = " AND o.id = ANY(?::uuid[])";

    // ── response records ─────────────────────────────────────────────────────

    public record OrderSummary(
        String id, String number, String customerName, String customerPhone,
        String status, boolean onHold, BigDecimal codAmount,
        Instant placedAt, String trackingNumber,
        String deliveryState, String exceptionReason, String bostaLinkStatus,
        int failedDeliveryAttempts, Boolean isDelayed, Boolean slaBreached,
        Instant notTracedAt, boolean isExchange,
        OrderStatusDeriver.DerivedOrderStatus derivedStatus,
        // V139 (2026-10-05): derived shipping badge — see OrderShippingBadge. Null = no badge.
        OrderShippingBadge shippingBadge,
        // Orders "Needs attention" (2026-10-30): the order's open alert types (distinct, sorted), from
        // ExceptionService.openAttentionOrderIds(). Empty = no open alert.
        List<String> attentionReasons,
        // Orders tabs & filters (2026-10-30): what came back and its grades (OrderReturnState) — absent when nothing
        // did; the highest-priority Needs attention reason group (ExceptionService.REASON_GROUP) — absent with no alert.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) ReturnStateSummary returnState,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) AttentionGroup attentionGroup,
        // V248: the replacement order of a defect replacement (the same item again) — true only then, absent otherwise
        // (every other row is byte-identical); the list's "Replacement" badge in place of "Exchange".
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean isReplacement,
        // 2026-11-28: Shopify's cancel time, ONLY on a row in the Cancelled tab through
        // OrderListFilters.CANCELLED_IN_SHOPIFY_SQL (status not cancelled — its badge still reads the leg); absent
        // otherwise, so every other row is byte-identical. The list's "Cancelled in Shopify" chip.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Instant shopifyCancelledAt) {

        public OrderSummary(String id, String number, String customerName, String customerPhone,
                            String status, boolean onHold, BigDecimal codAmount,
                            Instant placedAt, String trackingNumber,
                            String deliveryState, String exceptionReason, String bostaLinkStatus,
                            int failedDeliveryAttempts, Boolean isDelayed, Boolean slaBreached,
                            Instant notTracedAt, boolean isExchange,
                            OrderStatusDeriver.DerivedOrderStatus derivedStatus, OrderShippingBadge shippingBadge,
                            List<String> attentionReasons, ReturnStateSummary returnState, AttentionGroup attentionGroup,
                            Boolean isReplacement) {
            this(id, number, customerName, customerPhone, status, onHold, codAmount, placedAt, trackingNumber,
                deliveryState, exceptionReason, bostaLinkStatus, failedDeliveryAttempts, isDelayed, slaBreached,
                notTracedAt, isExchange, derivedStatus, shippingBadge, attentionReasons, returnState, attentionGroup,
                isReplacement, null);
        }

        public OrderSummary(String id, String number, String customerName, String customerPhone,
                            String status, boolean onHold, BigDecimal codAmount,
                            Instant placedAt, String trackingNumber,
                            String deliveryState, String exceptionReason, String bostaLinkStatus,
                            int failedDeliveryAttempts, Boolean isDelayed, Boolean slaBreached,
                            Instant notTracedAt, boolean isExchange,
                            OrderStatusDeriver.DerivedOrderStatus derivedStatus, OrderShippingBadge shippingBadge,
                            List<String> attentionReasons, ReturnStateSummary returnState, AttentionGroup attentionGroup) {
            this(id, number, customerName, customerPhone, status, onHold, codAmount, placedAt, trackingNumber,
                deliveryState, exceptionReason, bostaLinkStatus, failedDeliveryAttempts, isDelayed, slaBreached,
                notTracedAt, isExchange, derivedStatus, shippingBadge, attentionReasons, returnState, attentionGroup, null, null);
        }

        OrderSummary withReturnState(ReturnStateSummary r) {
            return new OrderSummary(id, number, customerName, customerPhone, status, onHold, codAmount, placedAt,
                trackingNumber, deliveryState, exceptionReason, bostaLinkStatus, failedDeliveryAttempts, isDelayed,
                slaBreached, notTracedAt, isExchange, derivedStatus, shippingBadge, attentionReasons, r, attentionGroup,
                isReplacement, shopifyCancelledAt);
        }

        OrderSummary withReplacement(boolean replacement) {
            return new OrderSummary(id, number, customerName, customerPhone, status, onHold, codAmount, placedAt,
                trackingNumber, deliveryState, exceptionReason, bostaLinkStatus, failedDeliveryAttempts, isDelayed,
                slaBreached, notTracedAt, isExchange, derivedStatus, shippingBadge, attentionReasons, returnState,
                attentionGroup, replacement ? Boolean.TRUE : null, shopifyCancelledAt);
        }
    }

    /** state pending (a returned piece awaits inspection) | inspected; grades: restocked / damaged / backToGood /
     *  sellable → count, non-zero only. */
    public record ReturnStateSummary(String state, Map<String, Integer> grades) {}

    /** The row's Needs attention reason: the highest-priority group, the alert type shown, and how many more. */
    public record AttentionGroup(String group, String reason, int extra) {}

    /** Tab counts under the active filters (search ignored). attention / reasonCounts are null when the alert check
     *  was skipped (GET /orders/counts?attention=false). */
    public record OrderTabCounts(int all, Integer attention, int toShip, int inTransit, int delivered, int returned,
                                 int cancelled, Map<String, Integer> reasonCounts) {}

    public record OrderPage(List<OrderSummary> items, int page, int size, long total,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) OrderTabCounts counts) {
        public OrderPage(List<OrderSummary> items, int page, int size, long total) { this(items, page, size, total, null); }
    }

    // Returned pieces (2026-10-30): returnState is pending_inspection | restocked | damaged | back_to_good for a
    // piece of THIS order that came back (OrderReturnState); absent (not null) for every other piece. shortCode is
    // the piece's printed short code when it has one.
    public record AllocatedPiece(String pieceId, String barcode, String status,
                                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String returnState,
                                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String shortCode) {}

    /** An untracked unit of this line that came back, graded at arrival: sellable | damaged. */
    public record ReturnedUnit(int unitNo, String grade) {}

    public record OrderItem(
        String id, String productTitle, String variantTitle,
        String sku, int quantity, String imageUrl, List<AllocatedPiece> allocatedPieces,
        boolean addedAfterShipping,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        List<ReturnedUnit> returnedUnits,
        // Shopify-native returns S2: the line is a Shopify exchange line (linked in S1) — the return's name, e.g.
        // "#1006-R1". Absent for every other line.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String exchangeFor) {}

    public record AttemptEntry(
        String attemptDate, String type, boolean succeeded,
        String courierName, String courierPhone, String failureReason) {}

    public record DeliveryHistoryEntry(
        String state, Integer providerState,
        Integer exceptionCode, String exceptionReason,
        Instant occurredAt) {}

    public record ShipmentDetail(
        String id, String trackingNumber, String provider,
        String internalState, String shipmentLeg,
        int numberOfAttempts, int failedDeliveryAttempts,
        String awbUrl, Integer exceptionCode, String exceptionReason,
        Boolean isDelayed, Boolean slaBreached,
        Instant scheduledAt, String courierName, String courierPhone,
        String lastFailureReason,
        List<AttemptEntry> attempts,
        List<DeliveryHistoryEntry> deliveryHistory,
        // A3.1 — leg-scoped badge from this shipment's OWN internal_state only (no
        // order-level precedence). The frontend renders it for the return leg ONLY; the
        // forward leg's status lives solely in the order header (deriveOrderStatus).
        OrderStatusDeriver.LegStatus legStatus,
        // G3 — generic (non-Bosta courier) legs only, absent from the JSON for Bosta: the carrier, and the
        // latest Shopify fulfillment shipment_status (in_transit, out_for_delivery, attempted_delivery, failure,
        // delivered…) — shown on the order; only 'delivered' ever moves anything (GenericLegTransitions).
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String carrierName,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String shopifyShipmentStatus) {}

    public record OrderDetail(
        String id, String number, String customerName, String customerPhone,
        Object address, String paymentMethod, BigDecimal codAmount,
        String status, boolean onHold, String holdReason,
        Instant placedAt, Instant createdAt,
        List<OrderItem> items, List<ShipmentDetail> shipments,
        String bostaLinkStatus, Instant notTracedAt, boolean isExchange,
        OrderStatusDeriver.DerivedOrderStatus derivedStatus,
        // Orders-rebuild pass (a), drawer "View in Shopify" — DTO-only add, no new persistence.
        // Pre-built from stores.shop_domain + orders.external_id (Shopify GID form, e.g.
        // "gid://shopify/Order/123"); null whenever either input is missing/unparseable, in
        // which case the frontend omits the button rather than rendering a dead link.
        String shopifyOrderUrl,
        // "Physically with Bosta" gate — same predicate FulfillService.cancelOrder()/
        // holdOrder() enforce server-side (FulfillService.isPhysicallyWithCourier(),
        // history-based). Server still returns 409 on a forced call; this field only lets
        // the drawer disable Hold/Cancel proactively without a second (client-side)
        // derivation of the same query.
        boolean physicallyWithCourier,
        // V139 (2026-10-05): derived shipping badge — see OrderShippingBadge. Null = no badge.
        OrderShippingBadge shippingBadge,
        // Shopify-native returns S2 (read-only): the order's Shopify returns (ShopifyReturnsView cards). Absent when
        // the order has none — the detail of such an order is byte-identical to before S2.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        List<Map<String, Object>> shopifyReturns,
        // 2026-11-07: {pieces, target} when "Shipped outside Traced" applies now (ShippedOutsideTraced.offer); absent
        // otherwise — every other order's detail is byte-identical.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Map<String, Object> shippedOutsideTraced,
        // 2026-11-09: whose courier this order is with — the drawer's courier wording (never "Bosta" for a
        // non-Bosta order). See {@link OrderCourier}. Absent for a Bosta order — its detail is byte-identical to
        // before, and the drawer reads "absent" as Bosta.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        OrderCourier courier,
        // V248: the replacement order of a defect replacement — true only then, absent otherwise (byte-identical).
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean isReplacement,
        // ClickUp 123ru7v2cc2: the box no longer matches the order (RepackNeeded) — the change, for the drawer's
        // "unpack and repack" banner. Absent otherwise (byte-identical).
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        com.traceability.inventory.RepackNeeded.Change repackNeeded) {

        /** Before ClickUp 123ru7v2cc2 — no repack block. */
        public OrderDetail(String id, String number, String customerName, String customerPhone,
                           Object address, String paymentMethod, BigDecimal codAmount,
                           String status, boolean onHold, String holdReason,
                           Instant placedAt, Instant createdAt,
                           List<OrderItem> items, List<ShipmentDetail> shipments,
                           String bostaLinkStatus, Instant notTracedAt, boolean isExchange,
                           OrderStatusDeriver.DerivedOrderStatus derivedStatus, String shopifyOrderUrl,
                           boolean physicallyWithCourier, OrderShippingBadge shippingBadge,
                           List<Map<String, Object>> shopifyReturns, Map<String, Object> shippedOutsideTraced,
                           OrderCourier courier, Boolean isReplacement) {
            this(id, number, customerName, customerPhone, address, paymentMethod, codAmount, status, onHold, holdReason,
                placedAt, createdAt, items, shipments, bostaLinkStatus, notTracedAt, isExchange, derivedStatus,
                shopifyOrderUrl, physicallyWithCourier, shippingBadge, shopifyReturns, shippedOutsideTraced, courier,
                isReplacement, null);
        }

        /** Before V248 — no replacement flag. */
        public OrderDetail(String id, String number, String customerName, String customerPhone,
                           Object address, String paymentMethod, BigDecimal codAmount,
                           String status, boolean onHold, String holdReason,
                           Instant placedAt, Instant createdAt,
                           List<OrderItem> items, List<ShipmentDetail> shipments,
                           String bostaLinkStatus, Instant notTracedAt, boolean isExchange,
                           OrderStatusDeriver.DerivedOrderStatus derivedStatus, String shopifyOrderUrl,
                           boolean physicallyWithCourier, OrderShippingBadge shippingBadge,
                           List<Map<String, Object>> shopifyReturns, Map<String, Object> shippedOutsideTraced,
                           OrderCourier courier) {
            this(id, number, customerName, customerPhone, address, paymentMethod, codAmount, status, onHold, holdReason,
                placedAt, createdAt, items, shipments, bostaLinkStatus, notTracedAt, isExchange, derivedStatus,
                shopifyOrderUrl, physicallyWithCourier, shippingBadge, shopifyReturns, shippedOutsideTraced, courier, null);
        }

        /** Before 2026-11-09 — no courier block. */
        public OrderDetail(String id, String number, String customerName, String customerPhone,
                           Object address, String paymentMethod, BigDecimal codAmount,
                           String status, boolean onHold, String holdReason,
                           Instant placedAt, Instant createdAt,
                           List<OrderItem> items, List<ShipmentDetail> shipments,
                           String bostaLinkStatus, Instant notTracedAt, boolean isExchange,
                           OrderStatusDeriver.DerivedOrderStatus derivedStatus, String shopifyOrderUrl,
                           boolean physicallyWithCourier, OrderShippingBadge shippingBadge,
                           List<Map<String, Object>> shopifyReturns, Map<String, Object> shippedOutsideTraced) {
            this(id, number, customerName, customerPhone, address, paymentMethod, codAmount, status, onHold, holdReason,
                placedAt, createdAt, items, shipments, bostaLinkStatus, notTracedAt, isExchange, derivedStatus,
                shopifyOrderUrl, physicallyWithCourier, shippingBadge, shopifyReturns, shippedOutsideTraced, null);
        }

        /** Before 2026-11-07 — no "Shipped outside Traced" offer. */
        public OrderDetail(String id, String number, String customerName, String customerPhone,
                           Object address, String paymentMethod, BigDecimal codAmount,
                           String status, boolean onHold, String holdReason,
                           Instant placedAt, Instant createdAt,
                           List<OrderItem> items, List<ShipmentDetail> shipments,
                           String bostaLinkStatus, Instant notTracedAt, boolean isExchange,
                           OrderStatusDeriver.DerivedOrderStatus derivedStatus, String shopifyOrderUrl,
                           boolean physicallyWithCourier, OrderShippingBadge shippingBadge,
                           List<Map<String, Object>> shopifyReturns) {
            this(id, number, customerName, customerPhone, address, paymentMethod, codAmount, status, onHold, holdReason,
                placedAt, createdAt, items, shipments, bostaLinkStatus, notTracedAt, isExchange, derivedStatus,
                shopifyOrderUrl, physicallyWithCourier, shippingBadge, shopifyReturns, null, null);
        }
    }

    /**
     * 2026-11-09 — the courier an order is with, for the drawer's wording. {@code kind}: the provider of the
     * order's NEWEST forward shipment ('bosta' | 'generic', same ordering as
     * {@code GenericShipments.newestForwardIsGenericSql}); with no forward shipment, 'bosta' when the tenant ships
     * with Bosta (active account or simulated courier), else null (no courier yet — neutral wording).
     * {@code name}: that shipment's carrier name (generic legs only), else null. A Bosta order gets no block at
     * all (null → omitted): the drawer keeps its Bosta wording and the Bosta payload is unchanged.
     */
    public record OrderCourier(String kind, String name) {}

    // ── fulfillment funnel — today (Overview dashboard) ─────────────────────

    public record FunnelCounts(int newCount, int picking, int packed, int courier, int delivered,
                               int shippedElsewhere) {}

    /**
     * FR-Overview §1.3 — bucket counts of TODAY's orders by their derived status.
     * Reuses the exact raw-row shape list()'s LATERAL join already selects, then calls
     * OrderStatusDeriver.derive() per row in Java — the SAME single source of truth
     * used by list()/detail(), never a second derivation. No client-side re-derivation
     * anywhere; this endpoint exists precisely so the frontend never has to.
     *
     * Bucket mapping (5 mockup buckets ← primaryKey):
     *   New       — status.new, status.confirmed, status.ready_to_pick
     *   Picking   — status.picking
     *   Packed    — status.packed
     *   Courier   — status.awaiting_courier, status.in_transit, status.label_created
     *   Delivered — status.delivered
     *
     * status.label_created / status.awaiting_courier (a shipment record exists, AWB linked)
     * sit in Courier ONLY when OrderStatusDeriver.packedConfirmed is true — i.e. Traced's own
     * order.status independently confirms packing happened, or the shipment has progressed
     * far enough (courier physically holding it, or a non-cancelled terminal state) that
     * packing is physically unavoidable. A shipment record existing is NOT, by itself, proof
     * of packing — Mode-B webhook auto-match (ShipmentLinkService.tryMatchDelivery(),
     * unguarded) can create that shipment row while the order is still pre-pack. When
     * packedConfirmed is false, the order routes to New or Picking instead, by its own raw
     * order.status — never counted as Courier while packing hasn't actually happened. See
     * PROGRESS.md "Orders — status-split fix" for the full diagnosis (this comment previously
     * asserted "past packing, AWB linked" unconditionally — that premise was disproven).
     *
     * Any other terminal/exception primaryKey (returning, returned, lost, cancelled,
     * delivery_failed, needs_attention, terminated) falls outside all 5 buckets and is
     * not counted — the funnel is a forward-pipeline view, not the full order lifecycle.
     *
     * "Today" = o.placed_at::date = CURRENT_DATE, same server/session-date boundary
     * dailyCounts() already uses (no tenant-timezone threading exists anywhere in this
     * codebase today — not introduced here).
     */
    @GetMapping("/funnel")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    @Transactional(readOnly = true)
    public FunnelCounts funnel() {
        record StatusRow(String orderStatus, OrderStatusDeriver.DerivedOrderStatus derived, boolean shippedElsewhere) {}

        List<StatusRow> rows = jdbc.query("""
            SELECT o.status,
                   """ + OrderStatusDeriver.cancelPendingSql("o") + """
                    AS cancel_pending, o.not_traced_at, o.shipping_carrier_class,
                   s.internal_state            AS delivery_state,
                   COALESCE(s.failed_delivery_attempts, 0) AS failed_delivery_attempts,
                   COALESCE(s.number_of_attempts, 0)       AS number_of_attempts,
                   s.exception_code, s.is_delayed, s.sla_breached,
                   s.max_progress_rank
            FROM merchant_orders o
            LEFT JOIN LATERAL (
                SELECT internal_state, number_of_attempts,
                       exception_code, is_delayed, sla_breached,
                       -- Orders-rebuild pass (b): canonical attempt count, not the
                       -- shipments.failed_delivery_attempts stored counter (which the
                       -- pass-(a) subline and this bucket must now agree with by
                       -- construction — see the /orders/{id}/timeline read). exception is
                       -- NOT 1:1 with a delivery attempt (Bosta states 47/101/102/103 all
                       -- collapse into internal_state='exception' — damage-found/
                       -- investigation/hub-limbo are not attempts); ndr_codes.category=
                       -- 'forward' scopes to the actual §8.4 delivery-attempt NDR codes only.
                       -- LEFT JOIN (not INNER) — exception_code has no FK to ndr_codes, so an
                       -- unrecognized/future code would silently vanish from an INNER JOIN,
                       -- undercounting a real attempt. Fail-open on "code present but
                       -- unmapped" (still counts — better to over-flag than hide a genuine
                       -- delivery problem); fail-closed on "no code at all" (states
                       -- 101/102/103 typically carry none — not an attempt, see above).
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
                WHERE order_id = o.id AND tenant_id = o.tenant_id
                  AND shipment_leg = 'forward'
                  AND provider_deleted_at IS NULL   -- OrderStatusDeriver.LIVE_FORWARD_LEG_SQL
                ORDER BY created_at DESC, id DESC
                LIMIT 1
            ) s ON true
            WHERE o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
              AND o.placed_at::date = CURRENT_DATE
            """,
            (rs, i) -> {
                String orderStatus = rs.getString("status");
                Timestamp notTracedAt = rs.getTimestamp("not_traced_at");
                var derived = OrderStatusDeriver.derive(
                    OrderStatusDeriver.statusForDerive(orderStatus, rs.getBoolean("cancel_pending")),
                    rs.getString("delivery_state"),
                    rs.getObject("max_progress_rank", Integer.class),
                    rs.getInt("number_of_attempts"),
                    rs.getInt("failed_delivery_attempts"),
                    rs.getObject("exception_code", Integer.class),
                    rs.getObject("is_delayed", Boolean.class),
                    rs.getObject("sla_breached", Boolean.class),
                    notTracedAt != null);
                return new StatusRow(orderStatus, derived,
                    OrderShippingBadge.isShippedElsewhere(rs.getString("shipping_carrier_class"), rs.getString("delivery_state")));
            });

        int newCount = 0, picking = 0, packed = 0, courier = 0, delivered = 0, shippedElsewhere = 0;
        for (StatusRow row : rows) {
            String primaryKey = row.derived().primaryKey();
            // V139: shipped with another carrier and still pre-pack in Traced → not "New" (or "Picking");
            // counted on its own as "Shipped elsewhere".
            if (row.shippedElsewhere() && OrderStatusDeriver.isPrePack(row.orderStatus(), row.derived())) {
                shippedElsewhere++;
                continue;
            }
            boolean isCourierAwbState =
                "status.awaiting_courier".equals(primaryKey) || "status.label_created".equals(primaryKey);
            if (isCourierAwbState && !row.derived().packedConfirmed()) {
                // A shipment record exists but packing hasn't actually happened yet (the
                // Mode-B early-webhook-match case) — route by the order's own raw status,
                // same as an order with no shipment at all would be, not into Courier.
                if ("picking".equals(row.orderStatus())) picking++; else newCount++;
                continue;
            }
            switch (primaryKey) {
                case "status.new", "status.confirmed", "status.ready_to_pick" -> newCount++;
                case "status.picking" -> picking++;
                case "status.packed" -> packed++;
                case "status.awaiting_courier", "status.in_transit", "status.label_created" -> courier++;
                case "status.delivered" -> delivered++;
                default -> { /* outside the forward-pipeline funnel — not counted */ }
            }
        }
        return new FunnelCounts(newCount, picking, packed, courier, delivered, shippedElsewhere);
    }

    // ── orders summary — all-time, 5-tile calm row (Orders list) ────────────

    public record OrderSummaryCounts(long total, int processing, int withCourier, int delivered, int returned,
                                     // Orders "Needs attention": distinct merchant orders with ≥ 1 open alert
                                     // (ExceptionService.openAttentionOrderIds) — not the alert count.
                                     Integer needsAttention) {}

    /**
     * GET /orders/summary — reuses the exact raw-row shape funnel()/list() already select,
     * calling OrderStatusDeriver.derive() per row in Java — the SAME single source of truth,
     * never a second derivation. Unlike funnel() (today-scoped), this covers ALL of the
     * tenant's orders — the "how's my order book doing overall" row cut from the original
     * Orders redesign for lack of an honest data source (see PROGRESS.md "Orders screen restyle").
     *
     * Bucket mapping mirrors funnel()'s grouping exactly (kept in sync manually — if funnel()'s
     * buckets ever change, this must change with it):
     *   Processing   — status.new, status.confirmed, status.ready_to_pick, status.picking, status.packed,
     *                  AND status.awaiting_courier/status.label_created when packedConfirmed is false
     *                  (a shipment record exists but packing hasn't actually happened yet — see below)
     *   With courier — status.awaiting_courier, status.in_transit, status.label_created, ONLY when
     *                  OrderStatusDeriver.packedConfirmed is true
     *   Delivered    — 2026-10-30: the latest live forward leg's raw internal_state = 'delivered'
     *                  (tabCount, the list filter's own predicate) — no longer status.delivered
     *   Returned     — likewise raw internal_state = 'returned' (terminal); 'returning' stays uncounted
     *   Needs attention — distinct merchant orders with ≥ 1 open alert (ExceptionService.openAttentionOrderIds)
     *
     * A shipment record existing (label_created/awaiting_courier) is NOT, by itself, proof
     * packing happened — Mode-B webhook auto-match (ShipmentLinkService.tryMatchDelivery(),
     * unguarded) can create that shipment row while the order is still pre-pack. Counting it as
     * "With courier" would overstate how many orders have actually left the warehouse. See
     * PROGRESS.md "Orders — status-split fix" for the full diagnosis.
     *
     * The four breakdown buckets intentionally do not sum to `total` — cancelled, lost, terminated,
     * needs_attention, delivery_failed, self_pickup_pending, and returning are uncounted by design,
     * exactly like funnel() already leaves several primaryKeys outside its 5 buckets. Not a bug.
     *
     * Scale note: unlike funnel(), this has no date filter — every order the tenant has ever placed
     * gets pulled into Java for per-row derivation. Fine at pilot volume; would need a materialized/
     * cached count if order volume grows into the tens of thousands. Not pre-optimized here.
     */
    @GetMapping("/summary")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public OrderSummaryCounts summary() {
        // tx.execute(), not @Transactional — this method now runs two sequential queries
        // that must share ONE bound connection for TenantAwareConnection's SET LOCAL
        // app.current_tenant to stay in effect across both (SET LOCAL only persists for
        // the life of an open transaction) — same reasoning as detail()/timeline().
        return tx.execute(txs -> {
            List<OrderStatusDeriver.DerivedOrderStatus> rows = jdbc.query("""
                SELECT o.status,
                       """ + OrderStatusDeriver.cancelPendingSql("o") + """
                        AS cancel_pending, o.not_traced_at,
                       s.internal_state            AS delivery_state,
                       COALESCE(s.failed_delivery_attempts, 0) AS failed_delivery_attempts,
                       COALESCE(s.number_of_attempts, 0)       AS number_of_attempts,
                       s.exception_code, s.is_delayed, s.sla_breached,
                       s.max_progress_rank,
                       s.provider AS forward_provider
                FROM merchant_orders o
                LEFT JOIN LATERAL (
                    SELECT internal_state, number_of_attempts, provider::text AS provider,
                           exception_code, is_delayed, sla_breached,
                           -- Orders-rebuild pass (b): canonical attempt count, not the
                           -- shipments.failed_delivery_attempts stored counter (which the
                           -- pass-(a) subline and this bucket must now agree with by
                           -- construction — see the /orders/{id}/timeline read). exception is
                           -- NOT 1:1 with a delivery attempt (Bosta states 47/101/102/103 all
                           -- collapse into internal_state='exception' — damage-found/
                           -- investigation/hub-limbo are not attempts); ndr_codes.category=
                           -- 'forward' scopes to the actual §8.4 delivery-attempt NDR codes only.
                           -- LEFT JOIN (not INNER) — see funnel()'s identical comment: an
                           -- unrecognized code must not silently vanish and undercount.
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
                """ + LATEST_FORWARD_LEG_SQL + """
                ) s ON true
                WHERE o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                """,
                (rs, i) -> {
                    Timestamp notTracedAt = rs.getTimestamp("not_traced_at");
                    return OrderStatusDeriver.derive(
                        OrderStatusDeriver.statusForDerive(rs.getString("status"), rs.getBoolean("cancel_pending")),
                        rs.getString("delivery_state"),
                        rs.getObject("max_progress_rank", Integer.class),
                        rs.getInt("number_of_attempts"),
                        rs.getInt("failed_delivery_attempts"),
                        rs.getObject("exception_code", Integer.class),
                        rs.getObject("is_delayed", Boolean.class),
                        rs.getObject("sla_breached", Boolean.class),
                        notTracedAt != null,
                        rs.getString("forward_provider"));
                });

            int processing = 0;
            for (OrderStatusDeriver.DerivedOrderStatus derived : rows) {
                String primaryKey = derived.primaryKey();
                boolean isCourierAwbState =
                    "status.awaiting_courier".equals(primaryKey) || "status.label_created".equals(primaryKey);
                if (isCourierAwbState && !derived.packedConfirmed()) {
                    // A shipment record exists but packing hasn't actually happened yet — Processing
                    // is already one merged bucket, so no need to distinguish which raw pre-pack
                    // status it's really at (unlike funnel()'s finer-grained New/Picking split).
                    processing++;
                    continue;
                }
                switch (primaryKey) {
                    case "status.new", "status.confirmed", "status.ready_to_pick",
                         "status.picking", "status.packed" -> processing++;
                    // withCourier / delivered / returned are NOT counted here — see below. They are
                    // the tabs' raw shipment-state counts, not derived.primaryKey().
                    default -> { /* cancelled/lost/terminated/needs_attention/delivery_failed/
                                    self_pickup_pending/returning/tab buckets — see below */ }
                }
            }

            // Tab counts — In transit (Orders-rebuild pass (b)), Delivered and Returns (2026-10-30): each is the
            // literal raw state of the order's latest live forward leg, the SAME predicate list()'s deliveryState
            // filter appends (LATEST_FORWARD_LEG_SQL + DELIVERY_STATE_FILTER_SQL), so a tab's count and its
            // click-through list agree by construction. NOT derived.primaryKey(): that differs for a cancelled
            // order whose leg was delivered / returned (status.cancelled) and for a self-pickup order delivered
            // with no shipment (status.delivered). Overview's funnel stays a stricter today-only snapshot.
            int withCourier = tabCount("with_courier");
            int delivered   = tabCount("delivered");
            int returned    = tabCount("returned");

            // Needs attention: distinct merchant orders with ≥ 1 open alert — the same set list(attention=true)
            // filters on (ExceptionService.openAttentionOrderIds). Not the bell's alert count.
            Integer needsAttention = exceptionService == null ? null : exceptionService.openAttentionOrderIds().size();

            return new OrderSummaryCounts(rows.size(), processing, withCourier, delivered, returned, needsAttention);
        });
    }

    /** One Orders tab's count — the predicate list() filters on for deliveryState=state. Caller's transaction. */
    private int tabCount(String state) {
        Long n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM merchant_orders o "
            + "LEFT JOIN LATERAL (SELECT internal_state " + LATEST_FORWARD_LEG_SQL + ") s ON true "
            + "WHERE o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid"
            + DELIVERY_STATE_FILTER_SQL,
            Long.class, state);
        return n == null ? 0 : (int) (long) n;
    }

    // ── daily order counts (dashboard chart) ────────────────────────────────

    public record DayCount(String date, int count) {}

    @GetMapping("/daily-counts")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    @Transactional(readOnly = true)
    public List<DayCount> dailyCounts(@RequestParam(defaultValue = "30") int days) {
        days = Math.max(7, Math.min(days, 90));
        String from = LocalDate.now().minusDays(days - 1).toString();
        return jdbc.query("""
                WITH gs AS (
                    SELECT generate_series(?::date, CURRENT_DATE, '1 day'::interval)::date AS day
                ),
                oc AS (
                    SELECT DATE(placed_at) AS day, COUNT(*)::int AS cnt
                    FROM merchant_orders
                    WHERE tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                      AND placed_at >= ?::date
                    GROUP BY DATE(placed_at)
                )
                SELECT gs.day::text AS date, COALESCE(oc.cnt, 0) AS count
                FROM gs LEFT JOIN oc ON oc.day = gs.day
                ORDER BY gs.day
                """,
                (rs, row) -> new DayCount(rs.getString("date"), rs.getInt("count")),
                from, from);
    }

    // ── list ─────────────────────────────────────────────────────────────────

    /** The list without the G3 carrier filter (every caller before G3). */
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public OrderPage list(String status, String deliveryState, String q, String tracking, int page, int size) {
        return list(status, deliveryState, q, tracking, page, size, null, false);
    }

    /** The list without the tabs & filters (every caller before 2026-10-30). */
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public OrderPage list(String status, String deliveryState, String q, String tracking, int page, int size,
                          String carrier, boolean attention) {
        return list(status, deliveryState, q, tracking, page, size, carrier, attention,
            null, null, null, null, null, null, null, false);
    }

    /**
     * Orders tabs & filters (2026-10-30): {@code tab} (OrderListFilters.TABS), {@code traced}, {@code returns},
     * {@code courier}, {@code payment}, {@code days} (7 | 30 | 90 | all; default 30 once {@code tab} is given — a
     * caller without {@code tab} keeps the all-time list), {@code reason} (a reason group, tab=attention only).
     * days is ignored while searching (q / tracking) and on tab=attention. {@code withCounts=true} adds the tab
     * counts under the same filters (search ignored), from the SAME alert check. status / deliveryState / carrier /
     * attention keep working unchanged.
     */
    @GetMapping
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public OrderPage list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String deliveryState,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String tracking,
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String carrier,
            @RequestParam(defaultValue = "false") boolean attention,
            @RequestParam(required = false) String tab,
            @RequestParam(required = false) String traced,
            @RequestParam(required = false) String returns,
            @RequestParam(required = false) String courier,
            @RequestParam(required = false) String payment,
            @RequestParam(required = false) String days,
            @RequestParam(required = false) String reason,
            @RequestParam(defaultValue = "false") boolean withCounts) {

        size = Math.min(size, 100);
        final String tabKey    = OrderListFilters.tab(tab);
        final String reasonKey = OrderListFilters.reason(reason);
        if (reasonKey != null && !"attention".equals(tabKey)) {
            throw OrderListFilters.bad("reason is only for tab=attention");
        }
        final OrderListFilters.Filters filters =
            OrderListFilters.Filters.parse(traced, returns, courier, payment, days, tabKey != null ? 30 : null);
        final boolean searching = (q != null && !q.isBlank()) || (tracking != null && !tracking.isBlank());
        final boolean applyDays = !searching && !"attention".equals(tabKey);

        // Orders "Needs attention" (2026-10-30): ONE openAttentionOrderIds() call per request — its id set is
        // the attention=true filter of both the COUNT and the page below, and its alert types are each row's
        // attentionReasons. Computed before either query so the two can never see different sets.
        final Map<UUID, List<String>> attentionByOrder =
            exceptionService == null ? Map.of() : tx.execute(txs -> exceptionService.openAttentionOrderIds());
        int offset = page * size;

        // Build dynamic WHERE clauses.
        // Explicit tenant filter is defense-in-depth on top of RLS — also ensures
        // correct scoping when connecting as BYPASSRLS roles (e.g. in tests).
        List<Object> params = new ArrayList<>();
        StringBuilder where = new StringBuilder(
            "WHERE o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid");

        if (status != null && !status.isBlank()) {
            where.append(" AND o.status = ?::order_status");
            params.add(status);
        }
        // Orders-rebuild pass (a) fix — o.status alone cannot express "in transit" /
        // "delivered" / "returned" for the courier pipeline: the app never writes
        // orders.status to 'with_courier' or 'returned' (confirmed by grep — only
        // ShipmentLinkService writes 'awaiting_pickup' and FulfillService writes
        // 'delivered'/'cancelled', the latter gated to self-pickup handover only). The
        // real delivery signal lives solely in the shipment's own internal_state, already
        // selected via the LATERAL `s` alias below — filter on that instead of the raw
        // order pipeline column. Reuses the existing join, no new backend derivation.
        if (deliveryState != null && !deliveryState.isBlank()) {
            where.append(DELIVERY_STATE_FILTER_SQL);   // the summary's tab counts append the same predicate
            params.add(deliveryState);
        }
        if (attention) {
            if (exceptionService == null) throw new IllegalStateException("attention filter needs ExceptionService");
            where.append(ATTENTION_FILTER_SQL);
            params.add(attentionByOrder.keySet().toArray(new UUID[0]));
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (o.number ILIKE ? OR o.customer_name ILIKE ? OR o.customer_phone ILIKE ?)");
            String like = "%" + q.trim() + "%";
            params.add(like); params.add(like); params.add(like);
        }
        if (tracking != null && !tracking.isBlank()) {
            where.append(" AND s.tracking_number ILIKE ?");
            params.add("%" + tracking.trim() + "%");
        }
        // Non-Bosta couriers G3: "With <carrier>" — generic orders of one carrier (case / space-insensitive;
        // "" = a generic leg naming no carrier). Combined with deliveryState=with_courier for Mark delivered.
        if (carrier != null) {
            where.append(" AND s.provider = 'generic' AND lower(btrim(coalesce(s.carrier_name, ''))) = lower(btrim(?))");
            params.add(carrier);
        }
        // Tabs & filters (OrderListFilters / OrderReturnState) — the counts append the same predicates.
        if (tabKey != null && OrderListFilters.SHIPPING_TABS.containsKey(tabKey)) {
            where.append(" AND ").append(OrderListFilters.SHIPPING_TABS.get(tabKey));
        }
        if ("attention".equals(tabKey)) {
            if (exceptionService == null) throw new IllegalStateException("attention tab needs ExceptionService");
            where.append(ATTENTION_FILTER_SQL);
            params.add(reasonKey == null
                ? attentionByOrder.keySet().toArray(new UUID[0])
                : idsInGroup(attentionByOrder, reasonKey));
        }
        filters.appendNonDate(where, params);
        java.sql.Timestamp cutoff = filters.cutoff();
        if (applyDays && cutoff != null) {
            where.append(" AND o.placed_at >= ?");
            params.add(cutoff);
        }

        // LATERAL picks the latest forward shipment per order (by created_at, id DESC as
        // tiebreak) so re-shipped orders (terminated + new active) don't produce duplicate
        // rows or inflate COUNT(*).
        // UUIDv4 is not time-ordered — order by created_at, never id.
        //
        // max_progress_rank mirrors OrderStatusDeriver.PROGRESS_RANK/maxProgressRank() —
        // keep the two in sync manually; OrderStatusListDetailParityTest asserts they agree.
        // COALESCE falls back to the shipment's own current internal_state when history is
        // empty (pre-V40 shipments have zero shipment_status_history rows — see that
        // migration's backfill note — so history-only MAX would silently misrank them).
        String baseJoin = """
            FROM merchant_orders o
            LEFT JOIN LATERAL (
                SELECT id, tracking_number, internal_state, exception_reason,
                       provider::text AS provider, carrier_name,
                       is_delayed, sla_breached,
                       number_of_attempts, exception_code,
                       -- Canonical attempt count — see the funnel()/summary() LATERALs'
                       -- identical comment (LEFT JOIN, fail-open on unmapped codes, fail-
                       -- closed on no code). Kept in sync manually across the three.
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
            """ + LATEST_FORWARD_LEG_SQL + """
            ) s ON true
            LEFT JOIN exchanges e ON e.outbound_order_id = o.id
            """ + where;

        long total = tx.execute(txs -> jdbc.queryForObject(
            "SELECT COUNT(*) " + baseJoin, Long.class, params.toArray()));

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add(offset);

        final Instant badgeNow = Instant.now();
        final boolean shipsWithBosta = Boolean.TRUE.equals(
            tx.execute(txs -> tenantShipsWithBosta(TenantContext.require())));

        List<OrderSummary> items = tx.execute(txs -> jdbc.query(
            """
            SELECT o.id, o.number, o.customer_name, o.customer_phone,
                   o.status,
                   """ + OrderStatusDeriver.cancelPendingSql("o") + """
                    AS cancel_pending, o.on_hold, o.cod_amount, o.placed_at,
                   s.tracking_number,
                   s.internal_state            AS delivery_state,
                   s.exception_reason          AS exception_reason,
                   o.bosta_link_status,
                   COALESCE(s.failed_delivery_attempts, 0) AS failed_delivery_attempts,
                   COALESCE(s.number_of_attempts, 0) AS number_of_attempts,
                   s.exception_code,
                   s.max_progress_rank,
                   s.is_delayed,
                   s.sla_breached,
                   o.not_traced_at,
                   (e.id IS NOT NULL) AS is_exchange,
                   o.is_self_pickup, o.shipping_carrier_class, o.shipping_carrier_name,
                   s.provider AS forward_provider, s.carrier_name AS forward_carrier_name,
                   """ + OrderShippingBadge.bostaLinkProblemSql(badgeLinkGraceMinutes) + """
                   AS bosta_link_problem,
                   CASE WHEN """ + OrderListFilters.CANCELLED_IN_SHOPIFY_SQL + """
                        THEN analytics_ts(o.raw ->> 'cancelled_at') END AS shopify_cancelled_at
            """ + baseJoin + LIST_ORDER_SQL + """
             LIMIT ? OFFSET ?
            """,
            (rs, i) -> {
                Instant notTracedAt = rs.getTimestamp("not_traced_at") != null
                    ? rs.getTimestamp("not_traced_at").toInstant() : null;
                var derived = OrderStatusDeriver.derive(
                    OrderStatusDeriver.statusForDerive(rs.getString("status"), rs.getBoolean("cancel_pending")),
                    rs.getString("delivery_state"),
                    rs.getObject("max_progress_rank", Integer.class),
                    rs.getInt("number_of_attempts"),
                    rs.getInt("failed_delivery_attempts"),
                    rs.getObject("exception_code", Integer.class),
                    rs.getObject("is_delayed", Boolean.class),
                    rs.getObject("sla_breached", Boolean.class),
                    notTracedAt != null,
                    rs.getString("forward_provider"));
                return new OrderSummary(
                    rs.getObject("id", UUID.class).toString(),
                    rs.getString("number"),
                    rs.getString("customer_name"),
                    rs.getString("customer_phone"),
                    rs.getString("status"),
                    rs.getBoolean("on_hold"),
                    rs.getBigDecimal("cod_amount"),
                    rs.getTimestamp("placed_at") != null ? rs.getTimestamp("placed_at").toInstant() : null,
                    rs.getString("tracking_number"),
                    rs.getString("delivery_state"),
                    rs.getString("exception_reason"),
                    rs.getString("bosta_link_status"),
                    rs.getInt("failed_delivery_attempts"),
                    rs.getObject("is_delayed", Boolean.class),
                    rs.getObject("sla_breached", Boolean.class),
                    notTracedAt,
                    rs.getBoolean("is_exchange"),
                    derived,
                    OrderShippingBadge.derive(rs.getString("status"), rs.getBoolean("is_self_pickup"),
                        rs.getString("delivery_state"), rs.getString("shipping_carrier_class"),
                        rs.getString("shipping_carrier_name"), rs.getBoolean("bosta_link_problem"),
                        rs.getTimestamp("placed_at") != null ? rs.getTimestamp("placed_at").toInstant() : null,
                        badgeNow, badgeOverdueDays, shipsWithBosta,
                        rs.getString("forward_provider"), rs.getString("forward_carrier_name")),
                    attentionByOrder.getOrDefault(rs.getObject("id", UUID.class), List.of()),
                    null,
                    attentionGroup(attentionByOrder.get(rs.getObject("id", UUID.class))),
                    null,
                    rs.getTimestamp("shopify_cancelled_at") != null ? rs.getTimestamp("shopify_cancelled_at").toInstant() : null
                );
            },
            pageParams.toArray()));

        // Return state per row — one batched read for the page (OrderReturnState.ORDER_SUMMARY_SQL).
        Map<String, ReturnStateSummary> returnStates = tx.execute(txs -> returnStates(items));
        // V248: which rows are a defect replacement's order — one batched read for the page (ReplacementRule).
        Set<String> replacementOrders = tx.execute(txs -> replacementOrders(items.stream().map(OrderSummary::id).toList()));
        List<OrderSummary> rows = items.stream().map(i -> i.withReturnState(returnStates.get(i.id())))
            .map(i -> replacementOrders.contains(i.id()) ? i.withReplacement(true) : i).toList();

        OrderTabCounts counts = withCounts
            ? tx.execute(txs -> tabCounts(filters, exceptionService == null ? null : attentionByOrder))
            : null;
        return new OrderPage(rows, page, size, total, counts);
    }

    /**
     * Tab counts under the filters (search ignored) — the same predicates list() appends. Needs attention ignores
     * days (as its list does); reasonCounts = distinct orders per reason group under the same filters. Skips the
     * alert check entirely with {@code attention=false} (attention / reasonCounts null).
     */
    @GetMapping("/counts")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public OrderTabCounts counts(
            @RequestParam(required = false) String traced,
            @RequestParam(required = false) String returns,
            @RequestParam(required = false) String courier,
            @RequestParam(required = false) String payment,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "true") boolean attention) {
        OrderListFilters.Filters filters = OrderListFilters.Filters.parse(traced, returns, courier, payment, days, 30);
        return tx.execute(txs -> tabCounts(filters,
            attention && exceptionService != null ? exceptionService.openAttentionOrderIds() : null));
    }

    /** The counts query. {@code attentionByOrder} null = no alert check (attention / reasonCounts null). */
    private OrderTabCounts tabCounts(OrderListFilters.Filters filters, Map<UUID, List<String>> attentionByOrder) {
        List<Object> selectParams = new ArrayList<>();
        StringBuilder select = new StringBuilder("SELECT COUNT(*) FILTER (WHERE in_days) AS all_n");
        for (String t : OrderListFilters.SHIPPING_TABS.keySet()) {
            select.append(", COUNT(*) FILTER (WHERE in_days AND tab = '").append(t).append("') AS \"").append(t).append('"');
        }
        if (attentionByOrder != null) {
            select.append(", COUNT(*) FILTER (WHERE id = ANY(?::uuid[])) AS attention_n");
            selectParams.add(attentionByOrder.keySet().toArray(new UUID[0]));
            for (String g : ExceptionService.REASON_GROUPS) {
                select.append(", COUNT(*) FILTER (WHERE id = ANY(?::uuid[])) AS \"r_").append(g).append('"');
                selectParams.add(idsInGroup(attentionByOrder, g));
            }
        }
        StringBuilder tabCase = new StringBuilder("CASE");
        OrderListFilters.SHIPPING_TABS.forEach((t, pred) ->
            tabCase.append(" WHEN ").append(pred).append(" THEN '").append(t).append('\''));
        tabCase.append(" END");

        java.sql.Timestamp cutoff = filters.cutoff();
        List<Object> innerParams = new ArrayList<>();
        innerParams.add(cutoff);
        innerParams.add(cutoff);
        StringBuilder where = new StringBuilder(
            " WHERE o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        filters.appendNonDate(where, innerParams);

        String sql = select + " FROM (SELECT o.id, (?::timestamptz IS NULL OR o.placed_at >= ?::timestamptz) AS in_days, "
            + tabCase + " AS tab FROM merchant_orders o " + OrderListFilters.LEG_LATERAL + where + ") x";
        List<Object> all = new ArrayList<>(selectParams);
        all.addAll(innerParams);
        return jdbc.query(sql, rs -> {
            rs.next();
            Map<String, Integer> reasons = null;
            if (attentionByOrder != null) {
                reasons = new LinkedHashMap<>();
                for (String g : ExceptionService.REASON_GROUPS) reasons.put(g, rs.getInt("r_" + g));
            }
            return new OrderTabCounts(rs.getInt("all_n"),
                attentionByOrder == null ? null : rs.getInt("attention_n"),
                rs.getInt("toShip"), rs.getInt("inTransit"), rs.getInt("delivered"), rs.getInt("returned"),
                rs.getInt("cancelled"), reasons);
        }, all.toArray());
    }

    /** The attention orders with at least one alert type in reason group {@code group}. */
    private static UUID[] idsInGroup(Map<UUID, List<String>> attentionByOrder, String group) {
        return attentionByOrder.entrySet().stream()
            .filter(e -> e.getValue().stream().anyMatch(t -> group.equals(ExceptionService.reasonGroupOf(t))))
            .map(Map.Entry::getKey).toArray(UUID[]::new);
    }

    /** The row's reason: the first alert type of its highest-priority group; extra = the order's other types. */
    private static AttentionGroup attentionGroup(List<String> types) {
        if (types == null || types.isEmpty()) return null;
        for (String g : ExceptionService.REASON_GROUPS) {
            for (String t : types) {
                if (g.equals(ExceptionService.reasonGroupOf(t))) return new AttentionGroup(g, t, types.size() - 1);
            }
        }
        return null;
    }

    /** V248 — of {@code ids}, the orders that are a defect replacement's replacement order (ReplacementRule). */
    private Set<String> replacementOrders(List<String> ids) {
        if (ids.isEmpty()) return Set.of();
        UUID tenantId = TenantContext.require();
        String[] arr = ids.toArray(new String[0]);
        return new HashSet<>(jdbc.queryForList(
            "SELECT order_id::text FROM (" + com.traceability.portal.ReplacementRule.REPLACEMENT_ORDERS_SQL + ") r",
            String.class, tenantId, arr, tenantId, arr));
    }

    /** OrderReturnState.ORDER_SUMMARY_SQL for the page's orders → id → summary (absent when nothing came back). */
    private Map<String, ReturnStateSummary> returnStates(List<OrderSummary> items) {
        if (items.isEmpty()) return Map.of();
        UUID[] ids = items.stream().map(i -> UUID.fromString(i.id())).toArray(UUID[]::new);
        Map<String, ReturnStateSummary> out = new HashMap<>();
        jdbc.query(OrderReturnState.ORDER_SUMMARY_SQL, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            Map<String, Integer> grades = new LinkedHashMap<>();
            for (String[] g : new String[][] {{"restocked", "restocked"}, {"damaged", "damaged"},
                                              {"backToGood", "back_to_good"}, {"sellable", "sellable"}}) {
                int n = rs.getInt(g[1]);
                if (n > 0) grades.put(g[0], n);
            }
            int pending = rs.getInt("pending");
            if (pending == 0 && grades.isEmpty()) return;
            out.put(rs.getObject("order_id", UUID.class).toString(),
                new ReturnStateSummary(pending > 0 ? "pending" : "inspected", grades));
        }, ids, ids);
        return out;
    }

    // ── detail ────────────────────────────────────────────────────────────────

    @GetMapping("/{orderId}")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public OrderDetail detail(@PathVariable UUID orderId) {
        return tx.execute(txs -> {

            // Fetch order row — explicit tenant filter is defense-in-depth on top of RLS.
            OrderDetail order = jdbc.query(
                """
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
                """,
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
                "SELECT " + OrderStatusDeriver.cancelPendingSql("o") + " FROM warehouse_orders o WHERE o.id = ?",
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
                shippingBadge(orderId),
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
    private OrderShippingBadge shippingBadge(UUID orderId) {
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
            "FROM warehouse_orders o WHERE o.id = ? AND o.tenant_id = ?",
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
    public record TimelineItem(
        Instant occurredAt, String eventKey, String actorName,
        String locationName, String detail, String kind,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String source,
        // V200/V202: why Traced didn't follow a Shopify waybill change (waybill_change_not_followed only) — the
        // frontend renders orders.timeline.reason.<key> (EN + AR). Absent from the JSON on every other row.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String reasonKey) {
        public TimelineItem(Instant occurredAt, String eventKey, String actorName,
                            String locationName, String detail, String kind) {
            this(occurredAt, eventKey, actorName, locationName, detail, kind, null, null);
        }
        public TimelineItem(Instant occurredAt, String eventKey, String actorName,
                            String locationName, String detail, String kind, String source) {
            this(occurredAt, eventKey, actorName, locationName, detail, kind, source, null);
        }
    }

    @GetMapping("/{orderId}/timeline")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public List<TimelineItem> timeline(@PathVariable UUID orderId) {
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
                """
                SELECT o.placed_at, o.created_at, (e.id IS NOT NULL) AS is_exchange
                FROM warehouse_orders o
                LEFT JOIN exchanges e ON e.outbound_order_id = o.id AND e.tenant_id = o.tenant_id
                WHERE o.id = ?
                  AND o.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
                """,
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

    // ── Notes (drawer Notes tab) ─────────────────────────────────────────────

    public record OrderNoteResponse(String id, String body, String authorName, Instant createdAt) {}
    public record CreateNoteRequest(String body) {}

    @GetMapping("/{orderId}/notes")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public List<OrderNoteResponse> listNotes(@PathVariable UUID orderId) {
        return notesService.list(orderId).stream()
            .map(n -> new OrderNoteResponse(n.id(), n.body(), n.authorName(), n.createdAt()))
            .toList();
    }

    private com.traceability.inventory.ShippedOutsideTraced shippedOutsideTraced;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShippedOutsideTraced(com.traceability.inventory.ShippedOutsideTraced s) { this.shippedOutsideTraced = s; }

    /**
     * 2026-11-07 — "Shipped outside Traced": moves the order's pieces still held in Traced out of custody
     * (ShippedOutsideTraced; existing ledger edges, audited, no Shopify write). 404 not this tenant's (or not a
     * merchant) order; 409 nothing to move. Owner / manager.
     */
    @PostMapping("/{orderId}/shipped-outside-traced")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public com.traceability.inventory.ShippedOutsideTraced.Result shippedOutsideTraced(
            @PathVariable UUID orderId, @AuthenticationPrincipal CustomUserDetails principal) {
        return shippedOutsideTraced.apply(orderId, principal.userId());
    }

    private com.traceability.inventory.UntrackedArrivalUndoService untrackedArrivals;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUntrackedArrivals(com.traceability.inventory.UntrackedArrivalUndoService s) { this.untrackedArrivals = s; }

    /**
     * Bug 2 (approved 2026-11-16) — the order's live untracked unit arrivals (Scan returns marks), each with why it
     * can't be undone here (undoBlocked: received | session_open | null). Owner / manager; 404 not a merchant order.
     */
    @GetMapping("/{orderId}/untracked-arrivals")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public List<Map<String, Object>> untrackedArrivals(@PathVariable UUID orderId) {
        return untrackedArrivals.arrivals(orderId);
    }

    /**
     * Bug 2 — "Undo arrival" for one unit marked in a Scan returns session that has closed: the mark is undone (audited),
     * the parcel's handled stamp cleared when it was its last. 409 when a Receiving line used it or its session is open;
     * 404 not a live mark of this order. No stock, no Shopify. Owner / manager.
     */
    @PostMapping("/{orderId}/untracked-arrivals/{intakeId}/undo")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public org.springframework.http.ResponseEntity<Void> undoUntrackedArrival(@PathVariable UUID orderId, @PathVariable UUID intakeId,
                                                     @AuthenticationPrincipal CustomUserDetails principal) {
        untrackedArrivals.undo(orderId, intakeId, principal.userId());
        return org.springframework.http.ResponseEntity.noContent().build();
    }

    @PostMapping("/{orderId}/notes")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public OrderNoteResponse addNote(@PathVariable UUID orderId,
                                     @RequestBody CreateNoteRequest req,
                                     @AuthenticationPrincipal CustomUserDetails principal) {
        OrderNotesService.OrderNote note = notesService.add(orderId, req.body(), principal.userId());
        return new OrderNoteResponse(note.id(), note.body(), note.authorName(), note.createdAt());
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

    /**
     * The order's pieces, every line at once (binds the order id). A piece is listed while its allocation is live
     * (active / packed) — and, once it came back, also after restock released that allocation (a released
     * allocation whose piece has a return_received event for THIS order). return_state is the shared
     * {@link OrderReturnState} definition (the list rows and the Returns filter read the same one). A released
     * allocation without a return state — unscanned, unreserved, cancelled — is not listed. One row per piece: a
     * live allocation wins over a released one, then the newest.
     */
    static final String ORDER_PIECES_SQL = """
        SELECT order_item_id, piece_id, barcode, short_code, status, return_state
        FROM (
            SELECT DISTINCT ON (pc.id)
                   a.order_item_id, pc.id AS piece_id, pc.barcode, pc.short_code, pc.status::text AS status,
                   (a.status IN ('active', 'packed')) AS live,
                   rs.state AS return_state
            FROM order_items oi
            JOIN allocations a ON a.order_item_id = oi.id
            JOIN pieces pc     ON pc.id = a.piece_id
        """ + OrderReturnState.pieceStateLateral("rs", "pc.id", "pc.status", "oi.order_id") + """
            WHERE oi.order_id = ?
              AND oi.tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid
              AND (a.status IN ('active', 'packed') OR rs.rr_id IS NOT NULL)
            ORDER BY pc.id, (a.status IN ('active', 'packed')) DESC, a.allocated_at DESC
        ) x
        WHERE live OR return_state IS NOT NULL
        ORDER BY piece_id
        """;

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
        jdbc.query(ORDER_PIECES_SQL, (org.springframework.jdbc.core.RowCallbackHandler) rs ->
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
