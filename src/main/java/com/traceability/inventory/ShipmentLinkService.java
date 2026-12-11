package com.traceability.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.integrations.bosta.BostaDelivery;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaStateMapper;
import com.traceability.fulfillment.OrderStatusDeriver;
import com.traceability.portal.ReturnRequestLifecycle;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.*;

/**
 * Mode-B fulfillment linking: AWB-scan at pack, delivery auto-matching, manual link.
 *
 * Three entry points:
 *   linkByAwbScan()    — packer scans the plugin-printed AWB at pack time
 *   tryMatchDelivery() — called by BostaWebhookJob before recordUnlinked(); tries
 *                        businessReference then phone+COD fallback
 *   manualLink()       — operator manually links an unlinked_bosta_deliveries row to an order
 *
 * Swapped-AWB rejection: if a tracking_number already belongs to a DIFFERENT order,
 * linkByAwbScan() throws 409 with the conflicting order number. This catches label-mix
 * at the pack station before handoff.
 *
 * Idempotency: all write paths check for existing rows and skip gracefully.
 * transitionPackedPieces() catches StateConflictException(actual==AWAITING_PICKUP)
 * and skips — safe to call twice.
 */
@Service
public class ShipmentLinkService {

    private static final Logger log = LoggerFactory.getLogger(ShipmentLinkService.class);

    // Reason codes written to unlinked_bosta_deliveries.match_reason (V19).
    public static final String REASON_NO_MATCH        = "NO_MATCH";
    public static final String REASON_AMBIGUOUS_MULTI = "AMBIGUOUS_MULTI";
    public static final String REASON_COD_ONLY        = "COD_ONLY_AMBIGUOUS";
    /** V169 (non-Bosta couriers G1): the order's generic forward leg is past 'created' — Bosta not linked. */
    public static final String REASON_GENERIC_CONFLICT = "GENERIC_CONFLICT";
    /**
     * 2026-11-05 (BROEK BRK-47264-EG): the delivery's order WAS found, but it already has a live Bosta forward leg
     * (a different waybill, not terminated / cancelled) — the V104 one-live-forward-leg rule, so nothing was linked.
     * Was NO_MATCH before. The webhook job then enqueues ActiveForwardLegCheckJob (one not-found check of the old
     * leg); BostaRelink re-tries such rows from their stored raw once the old leg ends.
     */
    public static final String REASON_ACTIVE_FORWARD_LEG = "ACTIVE_FORWARD_LEG";

    /**
     * A DEAD forward Bosta leg (alias the shipment row): still 'created', but confirmed deleted in Bosta — kept open by
     * BostaDeletionService only because the parcel was packed on it (KEPT_PIECES_OUT). The ONE definition
     * (BostaRelink's active_forward_leg rule and {@link #createOrFindShipment} use it). Review fix 2026-12-11, BROEK
     * BRK-48413-EG: such a leg no longer refuses a re-booked waybill once the order holds nothing on it.
     */
    public static String deadForwardLegSql(String alias) {
        return "(" + alias + ".provider = 'bosta' AND " + alias + ".shipment_leg = 'forward' AND "
             + alias + ".internal_state = 'created' AND " + alias + ".provider_deleted_at IS NOT NULL)";
    }

    /**
     * True when nothing of the order rides on a forward waybill any more: no packed allocation, no allocated piece
     * awaiting pickup / with the courier / delivered, no forward leg in an open pickup session. Only then may a dead
     * leg ({@link #deadForwardLegSql}) be closed for a new waybill.
     */
    static boolean orderFreeOfForwardWaybill(JdbcTemplate jdbc, UUID tenantId, UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT NOT EXISTS (SELECT 1 FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id " +
            "    JOIN pieces p ON p.id = a.piece_id " +
            "  WHERE oi.order_id = ? AND a.tenant_id = ? AND a.status <> 'released' " +
            "    AND (a.status = 'packed' OR p.status IN ('awaiting_pickup', 'with_courier', 'delivered'))) " +
            "AND NOT EXISTS (SELECT 1 FROM pickup_shipments ps JOIN pickups pu ON pu.id = ps.pickup_id AND pu.tenant_id = ps.tenant_id " +
            "    JOIN shipments s ON s.id = ps.shipment_id AND s.tenant_id = ps.tenant_id " +
            "  WHERE s.order_id = ? AND s.tenant_id = ? AND s.shipment_leg = 'forward' AND pu.session_status = 'open')",
            Boolean.class, orderId, tenantId, orderId, tenantId));
    }

    /** The V104 partial unique index behind {@link #REASON_ACTIVE_FORWARD_LEG}. */
    static final String ACTIVE_FORWARD_INDEX = "ux_active_forward_shipment_per_order";

    /**
     * V169: thrown by createOrFindShipment when the order's generic forward leg is past 'created'
     * (GenericShipments.yieldToBosta → BLOCKED). Nothing was written; the caller must not link.
     */
    static class GenericLegBlocksBostaException extends RuntimeException {
        GenericLegBlocksBostaException(UUID orderId) {
            super("Order " + orderId + " is already shipped with another carrier");
        }
    }

    /**
     * 2026-11-05: thrown by createOrFindShipment BEFORE any write when the order already has a live Bosta forward
     * leg with another waybill (the V104 index would refuse the INSERT). Nothing was written; the caller must not
     * link. Checked up front so the caller's transaction is never aborted by the unique-index error.
     */
    static class ActiveForwardLegException extends RuntimeException {
        ActiveForwardLegException(UUID orderId) {
            super("Order " + orderId + " already has a live Bosta forward leg");
        }
    }

    /**
     * Bosta delivery types (raw.type.code) the order-side path — manualLink() and
     * BostaOrderReconcileJob — may turn into an order's FORWARD leg: 10 SEND, and 20 RETURN
     * TO ORIGIN (a SEND that Bosta re-labels on its way back, same tracking number; 113 of
     * the prod forward legs on 2026-09-30). Everything else is refused there: 25 CRP stays on
     * tryMatchDelivery's return-leg path, 30 EXCHANGE is never linked here, and a row with no
     * stored type is refused. The delivery-side path (tryMatchDelivery) is not gated by this.
     */
    public static final Set<Integer> FORWARD_LINKABLE_TYPE_CODES = Set.of(10, 20);

    /** SQL form of {@link #FORWARD_LINKABLE_TYPE_CODES} over an unlinked_bosta_deliveries alias. */
    public static String forwardLinkableTypeSql(String alias) {
        return "(" + alias + ".raw -> 'type' ->> 'code') IN (" +
            FORWARD_LINKABLE_TYPE_CODES.stream().sorted().map(c -> "'" + c + "'")
                .collect(java.util.stream.Collectors.joining(",")) + ")";
    }

    static boolean isForwardLinkable(JsonNode raw) {
        if (raw == null) return false;
        JsonNode code = raw.path("type").path("code");
        return code.canConvertToInt() && FORWARD_LINKABLE_TYPE_CODES.contains(code.asInt());
    }

    private final JdbcTemplate         jdbc;
    private final InventoryLedger      ledger;
    private final BostaStateMapper     stateMapper;
    private final BostaGateway         bostaGateway;
    private final EncryptionService    encryptionService;
    private final BlocklistService     blocklist;
    private final ObjectMapper         mapper;
    private final NotTracedTagger      notTracedTagger;
    private final ExchangeMatchService exchangeMatchService;

    public ShipmentLinkService(JdbcTemplate jdbc,
                                InventoryLedger ledger,
                                BostaStateMapper stateMapper,
                                BostaGateway bostaGateway,
                                EncryptionService encryptionService,
                                BlocklistService blocklist,
                                ObjectMapper mapper,
                                NotTracedTagger notTracedTagger,
                                ExchangeMatchService exchangeMatchService) {
        this.jdbc                 = jdbc;
        this.ledger               = ledger;
        this.stateMapper          = stateMapper;
        this.bostaGateway         = bostaGateway;
        this.encryptionService    = encryptionService;
        this.blocklist            = blocklist;
        this.mapper               = mapper;
        this.notTracedTagger      = notTracedTagger;
        this.exchangeMatchService = exchangeMatchService;
        this.requests             = new ReturnRequestLifecycle(jdbc);
    }

    /** Step 4d-1: return-request linking, on this service's own JdbcTemplate. */
    private final ReturnRequestLifecycle requests;

    /** G2 (V171): keeps the pack-time Bosta-over-generic conflict past the 409's rollback. Setter-injected so
     *  hand-built instances (tests) keep their constructor; null there → nothing recorded. */
    private GenericConflictRecorder conflictRecorder;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setConflictRecorder(GenericConflictRecorder conflictRecorder) {
        this.conflictRecorder = conflictRecorder;
    }

    /**
     * Result returned by tryMatchDelivery().
     * orderId != null → successfully linked.
     * orderId == null → unlinkedReason carries the match_reason for unlinked_bosta_deliveries.
     */
    public record LinkResult(UUID orderId, String unlinkedReason) {}

    // ---- private record for strong-key matching result ----------------------

    /**
     * Carries the result of the strong-key (businessReference / shopifyOrderId) lookup.
     * Three states:
     *   found(id)    — exactly one order matched; id is non-null.
     *   ambiguous()  — >1 order matched the same key (shouldn't happen; flag for manual resolution).
     *   notFound()   — no match; fall through to phone+COD.
     */
    private record StrongMatch(UUID orderId, boolean isAmbiguous) {
        static StrongMatch found(UUID id) { return new StrongMatch(id, false); }
        static StrongMatch ambiguous()    { return new StrongMatch(null, true); }
        static StrongMatch notFound()     { return new StrongMatch(null, false); }
    }

    // ── AWB scan at pack (FR-9.6) ─────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> linkByAwbScan(UUID orderId, String rawScan, UUID actorUserId) {
        return linkByAwbScan(orderId, rawScan, actorUserId, null);
    }

    /**
     * Same as {@link #linkByAwbScan(UUID, String, UUID)}, plus {@code eventMetadataJson} written
     * as the metadata of each piece's 'tracking_linked' event (Pick &amp; Pack S3: the pack session
     * id). The 3-argument form passes null — exactly what it wrote before this overload existed.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> linkByAwbScan(UUID orderId, String rawScan, UUID actorUserId,
                                             String eventMetadataJson) {
        UUID tenantId = TenantContext.require();

        // 1. Verify order exists and is in a linkable state (unchanged gate) — the
        // packer must have finished picking/packing before an AWB can be linked.
        String[] orderInfo = jdbc.query(
            "SELECT status, number FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? new String[]{rs.getString("status"), rs.getString("number")} : null,
            orderId, tenantId);
        if (orderInfo == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }
        String orderStatus = orderInfo[0];
        String orderNumber = orderInfo[1];
        if (!"packed".equals(orderStatus) && !"awaiting_pickup".equals(orderStatus)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order must be in 'packed' state to link an AWB (current: " + orderStatus + ")");
        }

        return linkTrackingNumberToOrder(orderId, orderNumber, rawScan, tenantId, actorUserId, eventMetadataJson, true);
    }

    /**
     * FR-EXCHANGE — map-time forward-shipment creation. Package-private (no new HTTP
     * surface): called only by ExchangeService.map(), never by a controller. Mirror-image
     * gate to linkByAwbScan()'s — an exchange order is unpicked ('new'/'ready_to_pick')
     * at map time, the opposite lifecycle point from a normal AWB scan.
     *
     * Shares 100% of the creation/link logic below via linkTrackingNumberToOrder() — no
     * duplication, and the swapped-AWB guard + forward-only INSERT are exactly the code
     * linkByAwbScan() already uses, untouched. completeLink()'s tail (piece transitions,
     * order→awaiting_pickup) is a structural no-op at map-time: zero allocations exist
     * yet (nothing's been picked, so transitionPackedPieces()'s query returns an empty
     * list), and the order-status UPDATE's own `WHERE status='packed'` guard doesn't
     * match 'new'/'ready_to_pick', so the order never advances past its unpicked state —
     * this doesn't need special-casing, it falls out of the existing WHERE clauses.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, Object> linkAtMapTime(UUID orderId, String trackingNumber, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        String[] orderInfo = jdbc.query(
            "SELECT status, number FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? new String[]{rs.getString("status"), rs.getString("number")} : null,
            orderId, tenantId);
        if (orderInfo == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }
        String orderStatus = orderInfo[0];
        String orderNumber = orderInfo[1];
        if (!"new".equals(orderStatus) && !"ready_to_pick".equals(orderStatus)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order must be unpicked ('new'/'ready_to_pick') to auto-link at map-time (current: " + orderStatus + ")");
        }

        return linkTrackingNumberToOrder(orderId, orderNumber, trackingNumber, tenantId, actorUserId, null, false);
    }

    /**
     * S3d — a Shopify-native exchange's courier leg on its SHADOW order (ShopifyShadowOrders.shadowForReturnReference /
     * shadowForLineItems decided which). Same body as {@link #linkAtMapTime}; the shadow keeps S3b's 'confirmed'
     * (never written backward), so the gate here is the shadow's live statuses plus 'packed' (Traced packed it before
     * the waybill arrived — the normal AWB link then moves it on). Shadow orders only.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> linkShadowLeg(UUID shadowOrderId, String trackingNumber, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        String[] orderInfo = jdbc.query(
            "SELECT status, number FROM warehouse_orders WHERE id = ? AND tenant_id = ? " +
            "  AND external_id LIKE '" + ShopifyShadowOrders.PREFIX + "%'",
            rs -> rs.next() ? new String[]{rs.getString("status"), rs.getString("number")} : null,
            shadowOrderId, tenantId);
        if (orderInfo == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Exchange order not found");
        }
        if (!List.of("confirmed", "new", "ready_to_pick", "packed").contains(orderInfo[0])) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This exchange can't take a waybill now (current: " + orderInfo[0] + ")");
        }
        return linkTrackingNumberToOrder(shadowOrderId, orderInfo[1], trackingNumber, tenantId, actorUserId, null, false);
    }

    /**
     * Shared body of linkByAwbScan() and linkAtMapTime(): normalize, Mode-B verify,
     * swapped-AWB check, forward-only INSERT, then completeLink()'s tail. Extracted
     * verbatim — callers differ only in which order-status gate they check before
     * reaching here.
     */
    private Map<String, Object> linkTrackingNumberToOrder(UUID orderId, String orderNumber, String rawScan,
                                                            UUID tenantId, UUID actorUserId,
                                                            String eventMetadataJson, boolean packerScan) {
        // G2: the order ships with another courier (a live generic forward leg; switched-on tenants only) —
        // verify the scan against it by the generic key. Anything this doesn't answer falls through to the
        // Bosta path below, unchanged.
        if (packerScan) {
            Map<String, Object> generic = verifyGenericScan(orderId, orderNumber, rawScan, tenantId, actorUserId,
                eventMetadataJson);
            if (generic != null) return generic;
        }

        // Normalize the raw scan — single source of truth, used everywhere below.
        String trackingNumber = TrackingNumberNormalizer.normalize(rawScan);
        if (trackingNumber == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Unreadable AWB scan: " + rawScan);
        }

        // 1b. Deleted-in-Bosta slice 4: a waybill confirmed deleted in Bosta is never linked again — not to its
        //     own order (the closed leg stays closed), not to another one. The order needs a NEW waybill.
        //     S1 (123ru7v34j5): a PACKER's link (queue-mode link step, waybill-session complete) also refuses a waybill
        //     only suspected deleted (one "Delivery not found"); mapping an exchange (linkAtMapTime) isn't packing and
        //     keeps the confirmed-only rule. Same query, the predicate picked by packerScan.
        String refusedInBostaSql = packerScan
            ? com.traceability.integrations.bosta.BostaDeletionService.suspectedOrDeletedSql("s")
            : com.traceability.integrations.bosta.BostaDeletionService.deletedSql("s");
        Map<String, Object> inBosta = jdbc.queryForMap(
            "SELECT COALESCE(bool_or(" + com.traceability.integrations.bosta.BostaDeletionService.deletedSql("s") + "), false) AS deleted, " +
            "       COALESCE(bool_or(" + refusedInBostaSql + "), false) AS refused " +
            "FROM shipments s WHERE s.tenant_id = ? AND s.tracking_number = ? AND s.provider = 'bosta'",
            tenantId, trackingNumber);
        if (Boolean.TRUE.equals(inBosta.get("deleted"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Waybill " + trackingNumber + " was deleted in Bosta — it can't be linked. Book a new waybill for this order.");
        }
        if (Boolean.TRUE.equals(inBosta.get("refused"))) {
            throw WaybillInBostaException.suspected();
        }

        // 2. Mode B verify path — must run BEFORE the swapped check and INSERT.
        //    V43 made shipments two-active (forward + return); filter shipment_leg='forward'
        //    explicitly so a return-pickup leg cannot produce a false AWB_MISMATCH.
        Object[] existingFwd = jdbc.query(
            "SELECT id::text, tracking_number FROM shipments " +
            "WHERE order_id = ? AND tenant_id = ? " +
            "  AND shipment_leg = 'forward' AND provider = 'bosta' " +
            "  AND internal_state NOT IN ('terminated', 'cancelled') " +
            "LIMIT 1",
            rs -> rs.next()
                ? new Object[]{rs.getString("id"), rs.getString("tracking_number")}
                : null,
            orderId, tenantId);

        if (existingFwd != null) {
            String existingTracking = (String) existingFwd[1];
            if (trackingNumber.equals(existingTracking)) {
                // VERIFIED: scan matches the ingested forward shipment — no INSERT.
                UUID shipmentId = UUID.fromString((String) existingFwd[0]);
                return completeLink(orderId, orderNumber, shipmentId, trackingNumber, tenantId, actorUserId, rawScan,
                    eventMetadataJson);
            }
            // AWB_MISMATCH: the scan is a valid tracking number but it isn't this order's.
            // Throw immediately — no INSERT is reachable from this branch.
            throw new AwbMismatchException(trackingNumber, existingTracking);
        }

        // 2b. (2026-11-17) No forward leg yet, so this scan would CREATE one: a packer's scan of a Bosta exchange
        //     waybill whose replacement isn't mapped yet (an exchanges row with no outbound_order_id) is refused —
        //     it belongs to no packed order; linking it would make this order the exchange's forward leg and the
        //     exchange would never reach mapping. Packer scans only (ExchangeService.commit's own linkAtMapTime runs
        //     before it stores outbound_order_id); a scan that verifies an existing leg (waybill mode) never gets here.
        if (packerScan && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM exchanges WHERE tenant_id = ? AND tracking_number = ? " +
                "  AND outbound_order_id IS NULL)",
                Boolean.class, tenantId, trackingNumber))) {
            throw new ExchangeNotMappedException();
        }

        // 3. No existing forward shipment — fall through to original swapped-AWB check.
        //    Both the check and the INSERT receive the normalized value so a formatting
        //    difference can never again trigger ux_active_forward_shipment_per_order (V104).
        UUID shipmentId = handleSwappedAwbCheck(trackingNumber, tenantId, orderId, orderNumber);

        // 4. Create shipment if not already present
        boolean isNewShipment = false;
        if (shipmentId == null) {
            // V169 Bosta wins: a still-cancellable generic leg is cancelled first; past 'created' → refuse.
            if (com.traceability.courier.GenericShipments.yieldToBosta(jdbc, tenantId, orderId)
                    == com.traceability.courier.GenericShipments.BostaLink.BLOCKED) {
                // G2: keep the conflict (HIGH generic_bosta_conflict) — this 409 rolls the transaction back.
                if (packerScan && conflictRecorder != null) {
                    conflictRecorder.recordAfterRollback(orderId, trackingNumber, rawScan, actorUserId);
                }
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Order is already shipped with another carrier — Traced won't link a Bosta AWB to it");
            }
            try {
                shipmentId = UUID.randomUUID();
                jdbc.update(
                    "INSERT INTO shipments " +
                    "(id, tenant_id, order_id, provider, tracking_number, internal_state) " +
                    "VALUES (?, ?, ?, 'bosta', ?, 'created')",
                    shipmentId, tenantId, orderId, trackingNumber);
                isNewShipment = true;
            } catch (DuplicateKeyException e) {
                // ux_active_forward_shipment_per_order (V104): should now be unreachable via scan.
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Order already has an active shipment — resolve it before linking a new AWB");
            }
        }

        // FR-4.6 prerequisite: fetch Bosta _id for future cancel capability — AFTER this transaction
        // commits, in ProviderDeliveryIdJob (2026-10-04, B1): no Bosta call (limiter wait + HTTP) while
        // this transaction holds its DB connection. The link never depends on it; a failure sets the flag
        // for the exception detector. Only for newly created shipments.
        if (isNewShipment) {
            scheduleProviderDeliveryIdFetch(shipmentId, trackingNumber, tenantId);
        }

        return completeLink(orderId, orderNumber, shipmentId, trackingNumber, tenantId, actorUserId, rawScan,
            eventMetadataJson);
    }

    /**
     * G2 — the AWB link step for an order whose live forward leg is GENERIC (another courier), switched-on
     * tenants only. Returns null when it has nothing to say (tenant off, no generic leg, or the scan is a
     * Bosta AWB on a tenant with a Bosta account) — the caller then runs its Bosta path unchanged, whose
     * Bosta-wins refusal records the pack-time conflict.
     * <ul>
     *   <li>the scan's generic key (WaybillScanKeys) is the leg's own → linked (same tail as Bosta, minus
     *       Bosta's unlinked-delivery cleanup), unless the scan is ALSO one of this tenant's Bosta waybills
     *       → 409 AMBIGUOUS, never guess;</li>
     *   <li>anything else → AWB_MISMATCH against the leg's tracking number — except a Bosta AWB (digits that
     *       aren't another order's generic waybill) on a tenant with an active Bosta account, which goes to the
     *       Bosta path.</li>
     * </ul>
     */
    private Map<String, Object> verifyGenericScan(UUID orderId, String orderNumber, String rawScan, UUID tenantId,
                                                  UUID actorUserId, String eventMetadataJson) {
        if (!WaybillScanKeys.enabled(jdbc, tenantId)) return null;
        List<Map<String, Object>> legs = jdbc.queryForList(
            "SELECT id, tracking_number FROM shipments " +
            "WHERE order_id = ? AND tenant_id = ? AND provider = 'generic' AND shipment_leg = 'forward' " +
            "  AND internal_state NOT IN ('terminated', 'cancelled') " +
            "ORDER BY created_at DESC, id DESC LIMIT 1",
            orderId, tenantId);
        if (legs.isEmpty()) return null;
        UUID   legId  = (UUID) legs.get(0).get("id");
        String legTn  = (String) legs.get(0).get("tracking_number");

        WaybillScanKeys.Generic scan = WaybillScanKeys.lookupEnabled(jdbc, tenantId, rawScan);
        String bostaTn = TrackingNumberNormalizer.normalize(rawScan);
        boolean bostaWaybill = bostaTn != null && Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM shipments WHERE tracking_number = ? AND tenant_id = ? AND provider = 'bosta')",
            Boolean.class, bostaTn, tenantId));

        if (scan.matched() && scan.match().shipmentId().equals(legId)) {
            if (bostaWaybill) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, WaybillScanKeys.AMBIGUOUS_EN);
            }
            return completeGenericLink(orderId, orderNumber, legId, legTn, tenantId, actorUserId, rawScan,
                eventMetadataJson);
        }
        if (scan.kind() == WaybillScanKeys.Kind.LAYOUT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, WaybillScanKeys.LAYOUT_EN);
        }
        boolean otherOrdersGeneric = scan.matched();
        boolean tenantHasBosta = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM courier_accounts WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active')",
            Boolean.class, tenantId));
        if (bostaTn != null && !otherOrdersGeneric && tenantHasBosta) return null;   // a Bosta AWB: Bosta path

        throw new AwbMismatchException(scan.key() != null ? scan.key() : rawScan, legTn);
    }

    /** G2: the link tail for a verified generic waybill — completeLink's steps, without Bosta's unlinked cleanup. */
    private Map<String, Object> completeGenericLink(UUID orderId, String orderNumber, UUID shipmentId,
                                                    String trackingNumber, UUID tenantId, UUID actorUserId,
                                                    String rawScan, String eventMetadataJson) {
        int linked = transitionPackedPieces(orderId, shipmentId, tenantId, actorUserId, rawScan, eventMetadataJson);
        jdbc.update(
            "UPDATE warehouse_orders SET status = 'awaiting_pickup' " +
            "WHERE id = ? AND tenant_id = ? AND status = 'packed'",
            orderId, tenantId);
        clearReconcileFlag(orderId, tenantId);
        log.info("Order {} linked to its generic waybill ({} pieces)", orderNumber, linked);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("shipmentId",     shipmentId.toString());
        result.put("trackingNumber", trackingNumber);
        result.put("linkedPieces",   linked);
        result.put("orderStatus",    "awaiting_pickup");
        return result;
    }

    /** Shared tail of the link path: piece transitions, order advance, cleanup, response. */
    private Map<String, Object> completeLink(UUID orderId, String orderNumber, UUID shipmentId,
                                              String trackingNumber, UUID tenantId, UUID actorUserId,
                                              String rawScan, String eventMetadataJson) {
        int linked = transitionPackedPieces(orderId, shipmentId, tenantId, actorUserId, rawScan, eventMetadataJson);

        jdbc.update(
            "UPDATE warehouse_orders SET status = 'awaiting_pickup' " +
            "WHERE id = ? AND tenant_id = ? AND status = 'packed'",
            orderId, tenantId);

        clearReconcileFlag(orderId, tenantId, true);
        resolveUnlinked(tenantId, trackingNumber);

        log.info("Order {} AWB-linked to {} ({} pieces)", orderNumber, trackingNumber, linked);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("shipmentId",     shipmentId.toString());
        result.put("trackingNumber", trackingNumber);
        result.put("linkedPieces",   linked);
        result.put("orderStatus",    "awaiting_pickup");
        return result;
    }

    // ── Auto-match from webhook ───────────────────────────────────────────────

    /**
     * Tries to match a Bosta delivery to an order.
     * Called by BostaWebhookJob before recordUnlinked().
     * Returns a LinkResult: orderId != null means linked; null means flagged for unlinked
     * with the reason in unlinkedReason.
     *
     * Not annotated @Transactional — BostaWebhookJob runs its own TransactionTemplate
     * blocks; individual writes inside this method go through ledger.transition()
     * (which is @Transactional) and the direct jdbc.update() calls which each
     * auto-commit in the absence of an outer transaction.
     */
    public LinkResult tryMatchDelivery(UUID tenantId, String trackingNumber,
                                        BostaDelivery delivery, BostaStateMapper.MappedState mapped) {
        // Step 0 (P4b) — a customer-return pickup Traced booked for a request on a PORTAL pre-connect
        // order (V163) links to that request's order by the tracking number the booking stored. Never
        // by order reference: OrderReference skips internal:% ids, so the reference / phone+COD
        // matchers below could only miss it or guess. Return legs only — a portal order never gets
        // a forward leg.
        if (isCrpDelivery(delivery)) {
            UUID portalOrder = portalReturnLegOrder(tenantId, trackingNumber);
            if (portalOrder != null) {
                log.info("tryMatchDelivery: tracking={} is a Traced-booked return leg of portal order {}",
                    trackingNumber, portalOrder);
                return linkMatchedDelivery(tenantId, portalOrder, trackingNumber, delivery, mapped);
            }
        }

        // Step 0b (S3d) — a SEND a courier app booked for a Shopify-native exchange: its
        // businessReference names the Shopify Return ("…:#1010-R1"), whose live shadow order holds the replacement.
        // It is the SHADOW's courier leg — never a second forward leg on the original (OrderReference would resolve
        // the part before ':' to the original). Customer-return pickups keep linking to the original (the old item).
        // SEND (10) only — never a Return to Origin (20: a delivery coming BACK, no parcel to pack; prod's -R type 20
        // rows are exchanges Bosta turned around, on their existing shipment) and never a CRP (25, the old item).
        if (delivery != null && delivery.typeCode() == 10) {
            UUID shadow = ShopifyShadowOrders.shadowForReturnReference(jdbc, tenantId, delivery.businessReference());
            if (shadow != null) {
                log.info("tryMatchDelivery: tracking={} is the courier leg of Shopify exchange shadow {}", trackingNumber, shadow);
                return linkMatchedDelivery(tenantId, shadow, trackingNumber, delivery, mapped);
            }
        }

        // Step 1 — strong-key matching: businessReference (Shopify order number embedded
        // by the plugin) and shopifyInfo.orderId (numeric Shopify ID → gid: URI). These are
        // authoritative, unique identifiers. A single match here is definitive — phone+COD
        // is NEVER consulted. Ambiguity in phone+COD cannot veto a confident strong-key match.
        //
        // Guard: if >1 order somehow matches the same strong key (shouldn't happen for Shopify
        // order numbers), flag immediately for manual resolution rather than picking arbitrarily.
        StrongMatch strong = matchByBusinessReference(
            tenantId, delivery.businessReference(), delivery.shopifyOrderId());

        if (strong.isAmbiguous()) {
            log.warn("tryMatchDelivery: AMBIGUOUS strong-key match tracking={} ref='{}' — manual resolution required",
                trackingNumber, delivery.businessReference());
            return new LinkResult(null, REASON_AMBIGUOUS_MULTI);
        }

        UUID orderId = strong.orderId();

        // Step 2 — phone+COD fallback: ONLY if both strong-key paths produced no match.
        // Ambiguity within this strategy (AMBIGUOUS_MULTI) is independent of step 1 —
        // we are here because step 1 found nothing, so the guard applies only to this strategy.
        String unlinkedReason = null;
        if (orderId == null) {
            log.debug("tryMatchDelivery: tracking={} no strong-key match, trying phone+COD fallback", trackingNumber);
            MatchResult m = matchByPhoneAndCod(tenantId, delivery);
            orderId       = m.orderId();
            unlinkedReason = m.reason();
        }

        if (orderId == null) {
            log.info("tryMatchDelivery: tracking={} → unlinked ({}) ref='{}' shopifyId='{}'",
                trackingNumber, unlinkedReason, delivery.businessReference(), delivery.shopifyOrderId());
            return new LinkResult(null, unlinkedReason);
        }

        return linkMatchedDelivery(tenantId, orderId, trackingNumber, delivery, mapped);
    }

    /**
     * Fulfillment-driven linking (2026-10-02): link a fetched delivery to an order the caller
     * has ALREADY identified — Shopify's own fulfillment on that order carries this tracking
     * number and BostaFulfillmentLinkService has checked the delivery's businessReference /
     * shopifyInfo.orderId point at it. Same body as tryMatchDelivery()'s step 3 onward
     * ({@link #linkMatchedDelivery}), so the shipment, PII, blocklist check, unlinked-row
     * resolution and reconcile-flag clearing are exactly what a discovery link does. Called only
     * from BostaWebhookJob for a 'shopify_fulfillment' event carrying the order hint.
     */
    public LinkResult linkDeliveryToOrder(UUID tenantId, UUID orderId, String trackingNumber,
                                          BostaDelivery delivery, BostaStateMapper.MappedState mapped) {
        return linkDeliveryToOrder(tenantId, orderId, trackingNumber, delivery, mapped, null, null);
    }

    /**
     * V202 — the same, replacing {@code supersedes} (the order's live Bosta forward leg, a Shopify tracking edit
     * BostaFulfillmentLinkService already decided) in THIS transaction: re-checked under the order row lock — frozen
     * (OrderLineFreeze) or in an open pickup session → {@link SupersedeRefusedException} (the whole link rolls back,
     * the link job retries and records the refusal) — then the old leg is replaced with no history row
     * (BostaSupersede.replace), the new delivery linked exactly as any fulfillment link, the old leg pointed at the
     * new one and the decision recorded with the old waybill's relabel reasons. A link that doesn't happen rolls the
     * replacement back too. Null {@code supersedes} = the pre-V202 path, unchanged.
     */
    public LinkResult linkDeliveryToOrder(UUID tenantId, UUID orderId, String trackingNumber, BostaDelivery delivery,
                                          BostaStateMapper.MappedState mapped, UUID supersedes, String supersedeKind) {
        UUID found = jdbc.query("SELECT id FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, orderId, tenantId);
        if (found == null) return new LinkResult(null, REASON_NO_MATCH);
        if (supersedes == null) return linkMatchedDelivery(tenantId, orderId, trackingNumber, delivery, mapped);

        boolean frozen = com.traceability.courier.TrackingChanges.lockAndCheckFrozen(jdbc, tenantId, orderId);
        List<Map<String, Object>> old = jdbc.queryForList(
            "SELECT tracking_number FROM shipments WHERE id = ? AND tenant_id = ? AND order_id = ? AND provider = 'bosta' " +
            "  AND shipment_leg = 'forward' AND internal_state NOT IN ('terminated', 'cancelled') FOR UPDATE",
            supersedes, tenantId, orderId);
        if (old.isEmpty()) return linkMatchedDelivery(tenantId, orderId, trackingNumber, delivery, mapped);   // already gone
        if (frozen) throw new SupersedeRefusedException(com.traceability.courier.TrackingChanges.REASON_FROZEN);
        if (com.traceability.courier.TrackingChanges.inOpenPickupSession(jdbc, tenantId, supersedes)) {
            throw new SupersedeRefusedException(com.traceability.courier.TrackingChanges.REASON_PICKUP_SESSION);
        }
        String oldTn = (String) old.get(0).get("tracking_number");
        List<String> relabel = com.traceability.courier.TrackingChanges.relabelReasons(jdbc, tenantId, orderId, supersedes, oldTn);
        if (!com.traceability.integrations.bosta.BostaSupersede.replace(jdbc, tenantId, orderId, supersedes)) {
            throw new SupersedeRefusedException("not_replaceable");
        }
        LinkResult r = linkMatchedDelivery(tenantId, orderId, trackingNumber, delivery, mapped);
        if (r.orderId() == null) throw new SupersedeRefusedException("link_failed: " + r.unlinkedReason());
        UUID newLeg = jdbc.queryForObject(
            "SELECT id FROM shipments WHERE tenant_id = ? AND tracking_number = ? AND provider = 'bosta'",
            UUID.class, tenantId, trackingNumber);
        com.traceability.integrations.bosta.BostaSupersede.pointAt(jdbc, tenantId, supersedes, newLeg);
        Map<String, Object> fids = jdbc.queryForMap(
            "SELECT (SELECT shopify_fulfillment_id FROM order_fulfillment_tracking WHERE tenant_id = ? AND order_id = ? " +
            "          AND tracking_number = ?) AS old_fid, " +
            "       (SELECT shopify_fulfillment_id FROM order_fulfillment_tracking WHERE tenant_id = ? AND order_id = ? " +
            "          AND tracking_number = ?) AS new_fid", tenantId, orderId, oldTn, tenantId, orderId, trackingNumber);
        com.traceability.courier.TrackingChanges.record(jdbc, tenantId, orderId, supersedes, newLeg,
            supersedeKind != null ? supersedeKind : com.traceability.courier.TrackingChanges.KIND_EDIT, oldTn, trackingNumber,
            (String) fids.get("old_fid"), (String) fids.get("new_fid"), null, "applied", null, relabel);
        log.info("Tracking edit: order {} — Bosta leg {} replaced by {} ({}), relabel {}", orderId, oldTn, trackingNumber,
            supersedeKind, relabel);
        reopenAfterSupersede(tenantId, orderId, supersedes, trackingNumber, delivery);
        return r;
    }

    /**
     * D2 (approved 2026-11-16, BRK-47903-EG) — the replaced waybill was dead (deleted in Bosta / ended or waiting without
     * ever moving: OrderReopen.legDeadSql) and the parcel was taken apart (no piece held — OrderReopen's rule): with the
     * NEW waybill still at Bosta state &lt;= 10 the order goes back to Pick &amp; Pack ('new') so it is packed against it.
     * Past 10 the courier already has a parcel Traced never scanned: link + supersede only, no reopen — the HIGH
     * shipped_without_scan alert (ExceptionService.detectShippedWithoutScan) says so from the data. Never a stock change.
     */
    private void reopenAfterSupersede(UUID tenantId, UUID orderId, UUID oldLeg, String trackingNumber, BostaDelivery delivery) {
        if (delivery.stateCode() > 10) return;
        Boolean dead = jdbc.queryForObject(
            "SELECT " + OrderReopen.legDeadSql("s") + " FROM shipments s WHERE s.id = ? AND s.tenant_id = ?",
            Boolean.class, oldLeg, tenantId);
        if (!Boolean.TRUE.equals(dead)) return;
        OrderReopen.reopen(jdbc, tenantId, orderId, null, "tracking_supersede", trackingNumber);
    }

    /** V202 — a replacement that must not happen after all: thrown inside the link transaction so it rolls back. */
    public static final class SupersedeRefusedException extends RuntimeException {
        private final String reason;
        public SupersedeRefusedException(String reason) {
            super("tracking edit not applied: " + reason);
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    /** The portal pre-connect order whose return request booked this tracking number, or null. */
    private UUID portalReturnLegOrder(UUID tenantId, String trackingNumber) {
        List<UUID> ids = jdbc.queryForList(
            "SELECT rr.order_id FROM return_requests rr " +
            "JOIN orders o ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "WHERE rr.tenant_id = ? AND rr.bosta_tracking_number = ? AND o.origin = 'portal_pre_connect'",
            UUID.class, tenantId, trackingNumber);
        return ids.size() == 1 ? ids.get(0) : null;
    }

    /**
     * 2026-11-16 — a customer return pickup (25) Bosta created after the connect for an order placed before it: the
     * leg links to that order's pre-connect row, imported on demand by the caller (PreConnectParentImport — no
     * transaction may be open around that Shopify read, so it happens before this). Explicit, never by reference:
     * {@link com.traceability.integrations.bosta.OrderReference} keeps skipping internal:% orders for every other
     * path. The return leg then lists the parent's (untracked) lines as unit rows in Scan returns, like any courier
     * return no request holds. Accepted only for a CRP and only when the order IS a pre-connect row of this tenant;
     * otherwise null → the caller falls back to {@link #tryMatchDelivery}. Same caller transaction rules.
     */
    public LinkResult linkPreConnectReturnLeg(UUID tenantId, UUID parentOrderId, String trackingNumber,
                                              BostaDelivery delivery, BostaStateMapper.MappedState mapped) {
        if (parentOrderId == null || !isCrpDelivery(delivery)) return null;
        Boolean isParent = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM orders WHERE id = ? AND tenant_id = ? AND origin = 'portal_pre_connect')",
            Boolean.class, parentOrderId, tenantId);
        if (!Boolean.TRUE.equals(isParent)) return null;
        log.info("linkPreConnectReturnLeg: tracking={} is a return leg of pre-connect order {}", trackingNumber, parentOrderId);
        return linkMatchedDelivery(tenantId, parentOrderId, trackingNumber, delivery, mapped);
    }

    /** tryMatchDelivery()'s step 3 onward, shared with {@link #linkDeliveryToOrder}. */
    private LinkResult linkMatchedDelivery(UUID tenantId, UUID orderId, String trackingNumber,
                                           BostaDelivery delivery, BostaStateMapper.MappedState mapped) {
        // Step 3 — create/find shipment and link.
        // CRP (type.code=25) is a separate Bosta delivery (new tracking number) created
        // by the customer initiating a return. It gets shipment_leg='return' so it can
        // coexist with the forward shipment; since V104 an order may carry several return
        // legs (only the forward leg is one-active-per-order).
        UUID shipmentId;
        if (isCrpDelivery(delivery)) {
            try {
                shipmentId = createOrFindReturnShipment(
                    tenantId, orderId, trackingNumber, mapped.shipmentInternalState(), delivery);
            } catch (DuplicateKeyException e) {
                // Race: concurrent CRP webhook delivered twice. Winner already linked it.
                log.warn("CRP return-leg constraint prevented double-link for order {} tracking {}",
                         orderId, trackingNumber);
                return new LinkResult(null, REASON_NO_MATCH);
            }
        } else {
            try {
                shipmentId = createOrFindShipment(
                    tenantId, orderId, trackingNumber, mapped.shipmentInternalState(), delivery);
            } catch (GenericLegBlocksBostaException e) {
                // V169 Bosta wins — except over a generic leg past 'created': never guess, route to unlinked
                // (generic_bosta_conflict, HIGH).
                return new LinkResult(null, REASON_GENERIC_CONFLICT);
            } catch (ActiveForwardLegException e) {
                // 2026-11-05: the order was found but already has a live Bosta forward leg (another waybill).
                log.info("tryMatchDelivery: tracking={} order {} already has a live Bosta forward leg → {}",
                         trackingNumber, orderId, REASON_ACTIVE_FORWARD_LEG);
                return new LinkResult(null, REASON_ACTIVE_FORWARD_LEG);
            } catch (DuplicateKeyException e) {
                // ux_active_forward_shipment_per_order (V104) fired in a race (another link won between the
                // pre-check and the INSERT): the order has a live forward leg — ACTIVE_FORWARD_LEG. Any other
                // unique key (the global tracking number) stays NO_MATCH, as before.
                boolean activeLeg = String.valueOf(e.getMessage()).contains(ACTIVE_FORWARD_INDEX);
                log.warn("Unique constraint prevented double-link for order {} tracking {} ({})",
                         orderId, trackingNumber, activeLeg ? ACTIVE_FORWARD_INDEX : "other key");
                return new LinkResult(null, activeLeg ? REASON_ACTIVE_FORWARD_LEG : REASON_NO_MATCH);
            }
        }

        transitionPackedPieces(orderId, shipmentId, tenantId, null, null, null);

        // Advance order if it is currently packed
        jdbc.update(
            "UPDATE warehouse_orders SET status = 'awaiting_pickup' " +
            "WHERE id = ? AND tenant_id = ? AND status = 'packed'",
            orderId, tenantId);

        // Populate consignee PII from Bosta receiver data (fill-only-if-null).
        // GDPR guard: pii_redacted_at IS NULL check prevents re-populating redacted orders.
        populateConsigneePii(orderId, tenantId, delivery);

        // FR-7.8a deferred gate: re-check blocklist using Bosta receiver phone.
        // Pre-PCD orders have customer_phone=null at import — this is the first reliable phone.
        // Bosta v0 API places the recipient in "receiver", not "consignee".
        String bostaRawPhone = delivery.raw() != null
            ? delivery.raw().path("receiver").path("phone").asText(null) : null;
        blocklist.checkAndHoldIfBlocked(orderId, bostaRawPhone, tenantId);

        // FR-4.4: resolve the unlinked row that was written when a prior ingest attempt
        // failed to match this tracking number. Idempotent — no-op if no unlinked row exists.
        // Runs in the same tx.execute() block the caller (BostaWebhookJob) wraps around us,
        // so the resolve is atomic with createOrFindShipment(): either both commit or neither does.
        resolveUnlinked(tenantId, trackingNumber);

        log.info("Auto-matched delivery {} to order {}", trackingNumber, orderId);
        return new LinkResult(orderId, null);
    }

    // ── Manual link ───────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void manualLink(long unlinkedId, UUID orderId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        // P4a: only a merchant order can take a forward leg — never a portal pre-connect order
        // (warehouse_orders, V163). Without this the shipment INSERT below links to any order id.
        Boolean orderFound = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM warehouse_orders WHERE id = ? AND tenant_id = ?)",
            Boolean.class, orderId, tenantId);
        if (!Boolean.TRUE.equals(orderFound)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        }

        Object[] row = jdbc.query(
            // raw is fetched alongside state columns so populateConsigneePii can run
            // without an extra Bosta API call — the receiver payload is already stored.
            "SELECT tracking_number, bosta_state_code, bosta_order_type, raw::text " +
            "FROM unlinked_bosta_deliveries " +
            "WHERE id = ? AND tenant_id = ? AND resolved = false",
            rs -> rs.next() ? new Object[]{
                rs.getString("tracking_number"),
                rs.getInt("bosta_state_code"),
                rs.getString("bosta_order_type"),
                rs.getString("raw")} : null,
            unlinkedId, tenantId);

        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Unlinked delivery not found or already resolved");
        }

        String trackingNumber = (String) row[0];
        String rawJson = (String) row[3];

        // Type allow-list, checked before any write: only a SEND (or a SEND Bosta has
        // re-labelled RETURN TO ORIGIN) may become this order's forward leg.
        JsonNode rawNode = null;
        if (rawJson != null) {
            try { rawNode = mapper.readTree(rawJson); }
            catch (Exception e) { rawNode = null; }
        }
        if (!isForwardLinkable(rawNode)) {
            throw new UnlinkedDeliveryTypeException(trackingNumber);
        }

        BostaStateMapper.MappedState mapped = stateMapper.map((Integer) row[1], (String) row[2]);

        // Swapped-AWB check applies to manual link too
        handleSwappedAwbCheck(trackingNumber, tenantId, orderId, null);

        UUID shipmentId;
        try {
            shipmentId = createOrFindShipment(
                tenantId, orderId, trackingNumber, mapped.shipmentInternalState(), null);
        } catch (GenericLegBlocksBostaException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order is already shipped with another carrier — Traced won't link a Bosta delivery to it");
        } catch (ActiveForwardLegException | DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Order already has an active shipment — resolve it before manually linking");
        }

        transitionPackedPieces(orderId, shipmentId, tenantId, actorUserId, null, null);

        // Queue-gating-not-traced (build spec finding A): a shipment linked here can be
        // born already in a terminal state (mapped from the bosta_state_code stored on the
        // unlinked_bosta_deliveries row at discovery time) without ever passing through
        // BostaWebhookJob.process() — terminal shipments are never polled again, so without
        // this call the order would never be tagged going forward. Both callers of
        // manualLink() (operator manual-link, BostaOrderReconcileJob) are covered by this
        // one call site.
        notTracedTagger.maybeTagNotTraced(orderId, tenantId);

        jdbc.update(
            "UPDATE warehouse_orders SET status = 'awaiting_pickup' " +
            "WHERE id = ? AND tenant_id = ? AND status = 'packed'",
            orderId, tenantId);

        // Populate PII from the stored raw payload (receiver.fullName / receiver.phone /
        // dropOffAddress). Uses the same COALESCE-on-null logic as tryMatchDelivery's
        // populateConsigneePii() path — fill-only-if-null, GDPR guard included.
        try {
            populateConsigneePiiFromRaw(orderId, tenantId, rawNode);
        } catch (Exception e) {
            log.warn("manualLink: could not backfill PII from raw on order {}: {}", orderId, e.getMessage());
        }

        jdbc.update(
            "UPDATE unlinked_bosta_deliveries SET resolved = true WHERE id = ?",
            unlinkedId);
    }

    // ── List unlinked ─────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listUnlinked(int page, int size) {
        UUID tenantId = TenantContext.require();
        return jdbc.queryForList(
            "SELECT id, tracking_number, business_reference, bosta_state_code, " +
            "       bosta_order_type, match_reason, first_seen_at, last_seen_at " +
            "FROM unlinked_bosta_deliveries " +
            "WHERE tenant_id = ? AND resolved = false " +
            "ORDER BY first_seen_at DESC LIMIT ? OFFSET ?",
            tenantId, size, page * size);
    }

    /**
     * FR-EXCHANGE Step 4a-2 — cross-order CRP refund list (the "Exchanges & Refunds" tab's
     * second feed). No such list existed before this: ReturnController.pending() only ever
     * returned a hardcoded empty items list (a count-only tile for Overview). This is
     * genuinely new, not a repoint.
     *
     * order_id is always present for a CRP leg (unlike an exchange's matched_order_id,
     * which is nullable pre-match) — every shipments row with shipment_leg='return' is
     * created already tied to the order it belongs to. Ship-tab-first scope: unmatched
     * CRPs (deliveries with no resolvable order at all) never reach the shipments table in
     * the first place — they stay in unlinked_bosta_deliveries / the existing exceptions
     * surface, so no needs_confirmation-equivalent filtering is needed here.
     *
     * Lifecycle via OrderStatusDeriver.deriveLegStatus(internal_state) — the same primitive
     * OrderController.detail() already applies to every shipment row (forward or return);
     * reused here, not reimplemented, so there is exactly one leg-status derivation path.
     * Lifecycle only — piece-level disposition detail is fetched per-row when the tab opens
     * a single CRP leg, same split as the exchange feed's candidates-on-open pattern.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listCrpReturns(int page, int size) {
        UUID tenantId = TenantContext.require();
        return jdbc.query(
            "SELECT sh.id, sh.tracking_number, sh.internal_state, sh.order_id, sh.return_intake_completed_at, " +
            "       sh.return_intake_outcome, " +
            "       EXISTS (SELECT 1 FROM shipments s WHERE s.id = sh.id AND " + RETURN_TO_RECEIVE_OPEN_SQL + ") AS awaiting_receiving, " +
            "       o.number AS order_number, o.customer_name, o.customer_phone, sh.created_at, " +
            // Step 4-close Part 2 (gap #4) — disposition rollup, ADDITIVE to leg_status
            // below, never replacing it. Correlated form of the SAME predicate
            // resolveReturnLegIfComplete() uses ("pieces remaining at
            // return_pending_inspection for this order") — kept textually adjacent to
            // that method in this same class so the two can't silently drift; a plain
            // '?'-parameterized reuse isn't possible here since this one is correlated
            // per row (sh.order_id/sh.tenant_id) instead of invoked per-call.
            // Step 4d-2: a leg linked to a return request counts exactly its request's items
            // that arrived and still await a final disposition (item_status 'arrived' — the
            // scan attributed to them moved the piece to return_pending_inspection). A leg with
            // no request keeps the order-level count (every leg of that order reports it).
            "       pc.n AS pending_inspection_count, " +
            // The leg's inspection state — one SQL expression shared with the Returns & exchanges
            // case list (ReturnCaseRules.inspectionStateSql); see the comment in the row mapper.
            "       " + com.traceability.returncases.ReturnCaseRules.inspectionStateSql("sh", "pc.n") + " AS inspection_state, " +
            "       rq.reference AS request_reference, " +
            // G4b: a generic (non-Bosta courier) return leg names its carrier on the list
            "       CASE WHEN sh.provider = 'generic' THEN COALESCE(NULLIF(btrim(sh.carrier_name), ''), '') END AS generic_carrier " +
            "FROM shipments sh " +
            "JOIN orders o ON o.id = sh.order_id AND o.tenant_id = sh.tenant_id " +
            "LEFT JOIN return_requests rq ON rq.return_shipment_id = sh.id AND rq.tenant_id = sh.tenant_id " +
            "CROSS JOIN LATERAL (SELECT CASE WHEN rq.id IS NOT NULL THEN " +
            "         (SELECT COUNT(*) FROM return_request_items ri WHERE ri.request_id = rq.id " +
            "            AND ri.tenant_id = sh.tenant_id AND ri.item_status = 'arrived') " +
            "       ELSE (SELECT COUNT(*) FROM pieces p WHERE p.current_order_id = sh.order_id " +
            "          AND p.tenant_id = sh.tenant_id " +
            "          AND p.status = 'return_pending_inspection'::piece_status" +
            "       ) END AS n) pc " +
            "WHERE sh.tenant_id = ? AND sh.shipment_leg = 'return' " +
            "ORDER BY sh.created_at DESC, sh.id DESC LIMIT ? OFFSET ?",
            (rs, i) -> {
                String internalState = rs.getString("internal_state");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getObject("id", UUID.class).toString());
                row.put("tracking_number", rs.getString("tracking_number"));
                row.put("internal_state", internalState);
                row.put("order_id", rs.getObject("order_id", UUID.class).toString());
                row.put("order_number", rs.getString("order_number"));
                row.put("customer_name", rs.getString("customer_name"));
                row.put("customer_phone", rs.getString("customer_phone"));
                // Additive facet — deriveLegStatus's lifecycle badge is untouched/still the
                // single display-status path for the raw courier state. inspectionState is
                // a SEPARATE, piece-disposition-level facet layered on top of it, only
                // meaningful once the leg has reached 'returned' (arrived):
                //   pre-'returned'        → "in_transit" (courier hasn't delivered it back yet)
                //   'returned', pieces still at return_pending_inspection → "needs_inspection"
                //   'returned', none left at return_pending_inspection    → "resolved"
                //   V98 scan-as-truth: 'returned' with return_intake_completed_at NULL →
                //   "needs_inspection" regardless of piece counts — CRP courier states no
                //   longer move pieces, so zero pieces at return_pending_inspection before the
                //   intake scan means "not scanned yet", not "resolved".
                // Step 5: a parcel marked received from an order Traced never tracked is its
                // own state — received, but no pieces were inspected or restocked.
                // Step 6b: intake completed by the linked request's items (per-item Arrived) — received,
                // whatever Bosta says yet; still "needs_inspection" while a scanned piece awaits a decision.
                // Computed in SQL by ReturnCaseRules.inspectionStateSql (the single definition).
                row.put("inspection_state", rs.getString("inspection_state"));
                row.put("awaiting_receiving", rs.getBoolean("awaiting_receiving"));
                row.put("leg_status", OrderStatusDeriver.deriveLegStatus(internalState));
                row.put("request_reference", rs.getString("request_reference"));
                row.put("pending_inspection_count", rs.getInt("pending_inspection_count"));
                // G4b: only a generic return leg carries its carrier (the key is absent for Bosta legs)
                String genericCarrier = rs.getString("generic_carrier");
                if (genericCarrier != null) row.put("carrier", genericCarrier.isEmpty() ? null : genericCarrier);
                return row;
            },
            tenantId, size, page * size);
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Checks whether this tracking_number already belongs to a DIFFERENT order.
     * Returns the existing shipment UUID if it belongs to THIS order (idempotent path),
     * or null if no shipment exists yet.
     * Throws 409 if it belongs to a different order (swapped label).
     */
    private UUID handleSwappedAwbCheck(String trackingNumber, UUID tenantId,
                                        UUID orderId, String orderNumber) {
        return jdbc.query(
            "SELECT s.id, s.order_id, o.number AS other_number " +
            "FROM shipments s JOIN warehouse_orders o ON o.id = s.order_id " +
            "WHERE s.tracking_number = ? AND s.tenant_id = ? AND s.provider = 'bosta'",
            rs -> {
                if (!rs.next()) return null;
                UUID existingOrderId = rs.getObject("order_id", UUID.class);
                UUID existingShipId  = rs.getObject("id", UUID.class);
                if (existingOrderId.equals(orderId)) {
                    return existingShipId; // idempotent
                }
                String other = rs.getString("other_number");
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "AWB " + trackingNumber + " is already linked to order " +
                    (other != null ? other : existingOrderId) + " — possible swapped label");
            },
            trackingNumber, tenantId);
    }

    /**
     * Transitions all 'packed' pieces for an order to 'awaiting_pickup'
     * with event_type='tracking_linked' and the shipmentId in context.
     * Idempotent: pieces already at awaiting_pickup are skipped.
     *
     * @param rawScan the verbatim scanner output (e.g. "D-07-2944282510") written to
     *                piece_events.raw_scan as custody evidence; null for non-scan paths
     * @param eventMetadataJson piece_events.metadata for each event; null everywhere except the
     *                Pick &amp; Pack waybill-session link (its pack session id)
     */
    private int transitionPackedPieces(UUID orderId, UUID shipmentId,
                                        UUID tenantId, UUID actorUserId, String rawScan,
                                        String eventMetadataJson) {
        // Also filter by pieces.status = 'packed' so that idempotent re-scans (where
        // the allocation still says 'packed' but the piece is already at 'awaiting_pickup')
        // don't call ledger.transition unnecessarily. The StateConflictException catch
        // below remains for the concurrent-race case (another thread transitions the piece
        // between this SELECT and the UPDATE inside transition()), but calling transition()
        // for an already-advanced piece would mark the outer @Transactional as rollback-only
        // even though the catch block handles it.
        List<String> pieceIds = jdbc.queryForList(
            "SELECT a.piece_id FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id " +
            "JOIN pieces p ON p.id = a.piece_id " +
            "WHERE oi.order_id = ? AND a.tenant_id = ? " +
            "  AND a.status = 'packed' AND p.status = 'packed'::piece_status",
            String.class, orderId, tenantId);

        int count = 0;
        for (String pieceId : pieceIds) {
            try {
                ledger.transition(pieceId,
                    PieceStatus.PACKED, PieceStatus.AWAITING_PICKUP,
                    "tracking_linked", actorUserId,
                    new TransitionContext(orderId, shipmentId, null, orderId, eventMetadataJson)
                        .withRawScan(rawScan));
                count++;
            } catch (StateConflictException e) {
                if (e.getActual() == PieceStatus.AWAITING_PICKUP) {
                    log.debug("Piece {} already at awaiting_pickup — idempotent skip", pieceId);
                } else {
                    log.warn("Piece {} unexpected state {} during AWB link — skipping",
                        pieceId, e.getActual());
                }
            } catch (IllegalTransitionException e) {
                log.warn("Piece {} cannot transition to awaiting_pickup — skipping: {}",
                    pieceId, e.getMessage());
            }
        }
        return count;
    }

    private UUID createOrFindShipment(UUID tenantId, UUID orderId, String trackingNumber,
                                       String internalState, BostaDelivery delivery) {
        UUID existing = jdbc.query(
            "SELECT id FROM shipments WHERE tracking_number = ? AND tenant_id = ? AND provider = 'bosta'",
            rs -> rs.next() ? rs.getObject("id", UUID.class) : null,
            trackingNumber, tenantId);
        if (existing != null) {
            // Idempotent backfill: if a prior link stored raw but not provider_delivery_id, fill it now.
            if (delivery != null && delivery.raw() != null) {
                String bostaId = delivery.raw().path("_id").asText(null);
                if (bostaId != null && !bostaId.isBlank()) {
                    jdbc.update(
                        "UPDATE shipments SET provider_delivery_id = ? " +
                        "WHERE id = ? AND provider_delivery_id IS NULL",
                        bostaId, existing);
                }
            }
            clearReconcileFlag(orderId, tenantId, true);
            return existing;
        }

        // 2026-11-05: a live Bosta forward leg with another waybill → refuse before any write (V104 would refuse
        // the INSERT and abort the caller's transaction). Checked before yieldToBosta so a refusal never cancels
        // a generic leg first. A DEAD leg (deleted in Bosta, still 'created') doesn't count once nothing of the
        // order rides on it — it is closed just before the INSERT below (2026-12-11, BRK-48413-EG).
        boolean deadLegReplaceable = orderFreeOfForwardWaybill(jdbc, tenantId, orderId);
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM shipments s WHERE s.order_id = ? AND s.tenant_id = ? AND s.provider = 'bosta' " +
                "  AND s.shipment_leg = 'forward' AND s.internal_state NOT IN ('terminated', 'cancelled')" +
                (deadLegReplaceable ? " AND NOT " + deadForwardLegSql("s") : "") + ")",
                Boolean.class, orderId, tenantId))) {
            throw new ActiveForwardLegException(orderId);
        }

        // V169 Bosta wins: a still-cancellable generic leg is cancelled first; past 'created' → refuse.
        if (com.traceability.courier.GenericShipments.yieldToBosta(jdbc, tenantId, orderId)
                == com.traceability.courier.GenericShipments.BostaLink.BLOCKED) {
            throw new GenericLegBlocksBostaException(orderId);
        }

        // The dead leg gives its one live forward slot (V104) to the new waybill — closed the way a confirmed deletion
        // closes ('cancelled', no history row, no piece writes), in the same transaction as the INSERT, so the order is
        // never left with no live forward leg (it stays pickable on the new 'created' leg).
        if (deadLegReplaceable) {
            int closed = jdbc.update(
                "UPDATE shipments s SET internal_state = 'cancelled'::shipment_internal_state " +
                "WHERE s.order_id = ? AND s.tenant_id = ? AND " + deadForwardLegSql("s"),
                orderId, tenantId);
            if (closed > 0) {
                log.info("createOrFindShipment: order {} — closed {} dead Bosta forward leg(s) for new waybill {}",
                         orderId, closed, trackingNumber);
            }
        }

        UUID id = UUID.randomUUID();
        String rawJson = (delivery != null && delivery.raw() != null)
            ? delivery.raw().toString() : null;
        String bostaId = (delivery != null && delivery.raw() != null)
            ? delivery.raw().path("_id").asText(null) : null;
        if (bostaId != null && bostaId.isBlank()) bostaId = null;
        com.traceability.integrations.bosta.BostaAttentionExtractor.AttentionFields af =
            com.traceability.integrations.bosta.BostaAttentionExtractor.extract(
                delivery != null ? delivery.raw() : null);
        jdbc.update(
            "INSERT INTO shipments " +
            "(id, tenant_id, order_id, provider, tracking_number, internal_state, " +
            " number_of_attempts, failed_delivery_attempts, last_attempt_at, last_failure_reason, " +
            " is_delayed, sla_breached, scheduled_at, courier_name, courier_phone, " +
            " raw, provider_delivery_id) " +
            "VALUES (?, ?, ?, 'bosta', ?, ?::shipment_internal_state, ?, ?, ?::timestamptz, ?, " +
            "        ?, ?, ?::timestamptz, ?, ?, ?::jsonb, ?)",
            id, tenantId, orderId, trackingNumber, internalState,
            af.totalAttempts(), af.failedDeliveryAttempts(),
            af.lastAttemptAt() != null ? af.lastAttemptAt().toString() : null,
            af.lastFailureReason(),
            af.isDelayed(), af.slaBreached(), af.scheduledAt(),
            af.courierName(), af.courierPhone(),
            rawJson, bostaId);
        com.traceability.integrations.bosta.ShipmentSettlement.apply(
            jdbc, id, delivery != null ? delivery.raw() : null);
        clearReconcileFlag(orderId, tenantId, true);
        return id;
    }

    private void clearReconcileFlag(UUID orderId, UUID tenantId) {
        clearReconcileFlag(orderId, tenantId, false);
    }

    /**
     * {@code bostaForwardLeg} (2026-11-05): a Bosta FORWARD leg was just linked / found for the order — the
     * reconcile job's attempt counter also goes back to 0 (it never did since V139 stopped setting
     * bosta_link_status, so an order that had used its 10 attempts before its first link was never reconciled
     * again after that leg died — BROEK BRK-47264-EG). Generic and return-leg links keep the old rule (only a set
     * flag is cleared). No backfill: orders already at the limit change only when a Bosta leg links.
     */
    private void clearReconcileFlag(UUID orderId, UUID tenantId, boolean bostaForwardLeg) {
        // Idempotent: a no-op for orders never flagged and (for a Bosta forward leg) with no attempts counted.
        jdbc.update(
            "UPDATE orders SET bosta_link_status = NULL, bosta_link_attempts = 0, " +
            "    bosta_link_last_check = NULL " +
            "WHERE id = ? AND tenant_id = ? AND (bosta_link_status IS NOT NULL" +
            (bostaForwardLeg ? " OR bosta_link_attempts > 0)" : ")"),
            orderId, tenantId);
        // V139: a linked Bosta shipment makes the order's carrier Bosta (it wins over any other).
        com.traceability.fulfillment.OrderCarrier.recompute(jdbc, tenantId, orderId);
    }

    private void scheduleProviderDeliveryIdFetch(UUID shipmentId, String trackingNumber, UUID tenantId) {
        if (providerIdJob == null || jobScheduler == null) {
            log.debug("provider_delivery_id fetch not wired (hand-built service) — skipped for {}", trackingNumber);
            return;
        }
        final ProviderDeliveryIdJob job = providerIdJob;
        com.traceability.jobs.AfterCommit.runAsync(
            () -> jobScheduler.enqueue(() -> job.fetch(tenantId, shipmentId, trackingNumber, 0)),
            failure -> job.markFailed(tenantId, shipmentId));
    }

    // B1 (2026-10-04): setter-injected so hand-built instances (tests) keep their constructor.
    private ProviderDeliveryIdJob providerIdJob;
    private org.jobrunr.scheduling.JobScheduler jobScheduler;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProviderIdFetch(ProviderDeliveryIdJob providerIdJob, org.jobrunr.scheduling.JobScheduler jobScheduler) {
        this.providerIdJob = providerIdJob;
        this.jobScheduler = jobScheduler;
    }

    /**
     * Primary check: type.code==25 (CRP, Customer Return Pickup) from raw Bosta payload.
     * The normalized type() string is "CUSTOMER RETURN PICKUP" not "CRP" — never use
     * "CRP".equals(delivery.type()); that string exists only in the pre-V43 seed row.
     */
    private static boolean isCrpDelivery(BostaDelivery delivery) {
        if (delivery == null) return false;
        if (delivery.typeCode() == 25) return true;
        // Secondary: catch flat-string API variants or future normalization changes
        return "CUSTOMER RETURN PICKUP".equals(delivery.type()) || "CRP".equals(delivery.type());
    }

    /**
     * True when {@code orderId} has EITHER:
     *   (a) an existing CRP return-leg shipment row (shipment_leg='return') in a
     *       non-terminal state — matched (created), collected (with_courier), in-transit
     *       (returning), or received-not-yet-resolved (delivered); or
     *   (b) an exchange matched to this order (matched_order_id=orderId) whose inbound
     *       leg is not yet resolved (status='matched' — flips to the terminal
     *       'return_received' by {@link #resolveReturnLegIfComplete} once its piece is
     *       dispositioned, same as it does for (a) — see that method's javadoc).
     * Either way, a return-intake scan against such an order is an EXPECTED return, not
     * an illegal-state anomaly.
     *
     * Terminal (excluded) shipment states: returned, lost, exception, terminated,
     * cancelled — a return leg that's actually closed/dead no longer makes a later scan
     * "expected". Exchange side: only 'matched' counts as active — needs_mapping/
     * unmatched/needs_confirmation/bare_return/dismissed/return_received/cancelled are
     * all either not-yet-decided or already-resolved, never "an inbound leg in flight".
     *
     * Shared verbatim by ReturnSessionService.scanPiece() (suppresses the
     * return_session_items.unexpected flag at scan time) and
     * ExceptionService.detectUnexpectedReturn() (suppresses the HIGH exception) — same
     * method, so the two classifications can never drift apart, same discipline as
     * FulfillService.PICKABLE_ORDERS_FILTER. Step 3 Part C extends this SAME method
     * (rather than adding a third classifier) for exactly that reason.
     */
    // Shared with resolveReturnLegIfComplete() below — single source of truth for what
    // "terminal/closed" means for a return-leg shipment.
    private static final String RETURN_LEG_TERMINAL_STATES =
        "'returned'::shipment_internal_state, 'lost'::shipment_internal_state, " +
        "'exception'::shipment_internal_state, 'terminated'::shipment_internal_state, " +
        "'cancelled'::shipment_internal_state";

    public boolean hasActiveReturnLeg(UUID orderId, UUID tenantId) {
        if (orderId == null) return false;
        Boolean exists = jdbc.queryForObject(
            "SELECT EXISTS (" +
            "  SELECT 1 FROM shipments " +
            "  WHERE order_id = ? AND tenant_id = ? AND shipment_leg = 'return' " +
            "    AND internal_state NOT IN (" + RETURN_LEG_TERMINAL_STATES + ")" +
            "  UNION ALL " +
            "  SELECT 1 FROM exchanges " +
            "  WHERE matched_order_id = ? AND tenant_id = ? AND status = 'matched'" +
            ")",
            Boolean.class, orderId, tenantId, orderId, tenantId);
        return Boolean.TRUE.equals(exists);
    }

    /**
     * THE "expected back" rule (returns-expected-back, approved 2026-10-19) for a piece a return
     * scan finds still with_courier / awaiting_pickup: (a) its forward shipment
     * {@code forwardShipmentId} has return-to-sender evidence — a shipment_status_history row in
     * 'returning' or 'returned' (V122: RTO states 20 / 41 move no piece, so the piece is still
     * with_courier until state 46) — or (b) {@link #hasActiveReturnLeg}. Used by
     * ReturnSessionService.scanPiece (the unexpected flag) and
     * ExceptionService.detectUnexpectedReturn (the alert) so the two never disagree. Shopify
     * quantities play no part. An AWB scanned in the session is NOT evidence on its own: a
     * never-collected parcel with no return history stays unexpected.
     *
     * S4 (2026-11-07): (c) a Shopify-native return expects the piece back — {@link #shopifyReturnExpects}, by the
     * piece's order (a shadow resolves to its original) and variant. Null piece / variant → (c) is not asked.
     */
    public boolean isExpectedBack(UUID forwardShipmentId, UUID orderId, UUID tenantId, String pieceId, UUID variantId) {
        if (shopifyReturnExpects(tenantId, pieceId, orderId, variantId)) return true;
        if (forwardShipmentId != null) {
            Boolean rto = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM shipment_status_history h " +
                "  JOIN shipments s ON s.id = h.shipment_id " +
                "  WHERE h.shipment_id = ? AND s.tenant_id = ? AND s.shipment_leg = 'forward' " +
                "    AND h.internal_state IN ('returning', 'returned'))",
                Boolean.class, forwardShipmentId, tenantId);
            if (Boolean.TRUE.equals(rto)) return true;
        }
        return hasActiveReturnLeg(orderId, tenantId);
    }

    /**
     * S4 — the piece is expected back by a Shopify-native return (an open return line of its original order for its
     * variant, or it already satisfies one since it last left). The ONE rule is {@link ShopifyReturnIntake#expects};
     * Scan returns' acceptance, its unexpected flag and detectUnexpectedReturn all ask it through here. A store
     * without returns access has no open line, so nothing changes for it.
     */
    public boolean shopifyReturnExpects(UUID tenantId, String pieceId, UUID orderId, UUID variantId) {
        return ShopifyReturnIntake.expects(jdbc, tenantId, pieceId, orderId, variantId);
    }

    /**
     * Scan-as-truth intake gate (V98): true when {@code orderId} has a CRP return leg
     * (shipment_leg='return') that is still awaiting its intake scan — either
     * non-terminal, or already 'returned' per Bosta (state 46) with
     * return_intake_completed_at still NULL. Return-leg courier states never move pieces,
     * so a returned-but-unscanned leg must keep the order's delivered pieces scannable.
     *
     * Deliberately separate from {@link #hasActiveReturnLeg}: that method and its four
     * callers (unexpected-flag suppression, the exchange-match window bypass,
     * detectUnexpectedReturn) keep treating 'returned' as terminal, unchanged.
     * return_intake_completed_at is stamped by ReturnSessionService.close().
     */
    public boolean hasReturnLegAwaitingIntake(UUID orderId, UUID tenantId) {
        if (orderId == null) return false;
        Boolean exists = jdbc.queryForObject(
            "SELECT EXISTS (" +
            "  SELECT 1 FROM shipments " +
            "  WHERE order_id = ? AND tenant_id = ? AND shipment_leg = 'return' " +
            "    AND ( internal_state NOT IN (" + RETURN_LEG_TERMINAL_STATES + ") " +
            "       OR ( internal_state = 'returned'::shipment_internal_state " +
            "            AND return_intake_completed_at IS NULL ) )" +
            ")",
            Boolean.class, orderId, tenantId);
        return Boolean.TRUE.equals(exists);
    }

    /**
     * THE canonical rule (Step 4c-1): "return leg {@code s} of its order has scan evidence".
     * An order can carry more than one return leg (V104), and a return piece carries no
     * link to the leg it came back on (piece_events.shipment_id is the FORWARD shipment),
     * so this is the only place that decides which leg a return scan belongs to. Used by
     * ReturnSessionService.close() (intake stamping), {@link #resolveReturnLegIfComplete}
     * and {@link #RETURN_LEG_AWAITING_SCAN_SQL} — never re-derive it.
     *
     * Rule 1 — the leg's own AWB was scanned (return_session_shipments) in a non-abandoned
     *          return session S, and S holds a return_received piece event for the order.
     * Rule 2 — the leg is the order's ONLY return leg with return_intake_completed_at NULL,
     *          and a return_received piece event for the order exists at/after the leg's
     *          created_at. Refinements, none of which can change a single-leg order:
     *            • an event from a session in which ANOTHER return leg's AWB was scanned
     *              belongs to that leg (Rule 1) and is not evidence for this one, so a
     *              newer leg's scans never hide an older unscanned leg;
     *            • a leg still in transit (created / with_courier / returning) gets no Rule 2
     *              evidence while the order has another return leg — on a multi-leg order
     *              only its own AWB scan (Rule 1) can speak for it;
     *            • 'terminated' / 'cancelled' legs are not "other legs" (Bosta abandoned
     *              them; they never held V43's per-order slot either).
     * Otherwise the leg has no scan evidence — never guess between legs.
     *
     * Request rule (Step 4d-1, approved 2026-09-26), checked first: the leg has evidence when a
     *          return_received piece event carries the request_id of the return request whose
     *          return_shipment_id is this leg (ReturnSessionService.scanPiece writes it when the
     *          scan was attributed to that request's item). This is exact per leg — it needs
     *          neither an AWB scan nor timing. It only ever ADDS evidence: a leg with no
     *          request, or whose request has no attributed scan, is decided by Rules 1–2
     *          exactly as before.
     *          Untracked-arrival clause (Step 6a, approved 2026-09-27): the leg ALSO has
     *          evidence when its linked request has an UNTRACKED item (order_item_id set, no
     *          piece) that is currently marked arrived (arrived_at set, via the per-item Arrived
     *          action) at/after the leg's created_at. Session-scoped: the arrival's
     *          item_arrived_untracked event carries this session's id. Legs with no request:
     *          unchanged.
     *          Untracked-unit clause (Issue 1, V154, signed off 2026-10-08): the leg ALSO has
     *          evidence when a live untracked_unit_intakes row (a unit of an untracked order line
     *          marked Arrived on this parcel, not undone) names this shipment. Session-scoped by
     *          the row's return_session_id. Also the evidence of a returned-to-sender FORWARD leg
     *          ({@link #returnedToSenderSql}) — no other rule applies to a forward leg.
     *
     * Single-leg orders: Rule 2 is exactly the pre-V104 order-wide check.
     *
     * {@code sessionIdExpr}: null → evidence from any session (Rule 1: any non-abandoned
     * session; Rule 2: any event). Otherwise a SQL expression of type uuid naming one
     * session → evidence from THAT session only (Rule 1: S = it; Rule 2: the event is in it).
     * Alias {@code s} must be the return-leg shipments row. Returns a parenthesized predicate.
     */
    public static String returnLegScanEvidenceSql(String sessionIdExpr) {
        String rule1Session = sessionIdExpr == null ? "" : "AND rss_ev.session_id = " + sessionIdExpr + " ";
        String rule2Session = sessionIdExpr == null ? "" : "AND pe_ev.metadata->>'session_id' = (" + sessionIdExpr + ")::text ";
        String requestSession = sessionIdExpr == null ? "" : "AND pe_rq.metadata->>'session_id' = (" + sessionIdExpr + ")::text ";
        String unitSession = sessionIdExpr == null ? "" : "AND uu_ev.return_session_id = " + sessionIdExpr + " ";
        String untrackedSession = sessionIdExpr == null ? ""
            : "AND EXISTS (SELECT 1 FROM return_request_events e_ut WHERE e_ut.request_id = rr_ut.id " +
              "            AND e_ut.tenant_id = rr_ut.tenant_id AND e_ut.event_type = 'item_arrived_untracked' " +
              "            AND e_ut.metadata->>'item_id' = ri_ut.id::text " +
              "            AND e_ut.metadata->>'session_id' = (" + sessionIdExpr + ")::text) ";
        return "(" +
            // Request rule (4d-1)
            "EXISTS (SELECT 1 FROM return_requests rr_ev " +
            "        JOIN piece_events pe_rq ON pe_rq.tenant_id = rr_ev.tenant_id AND pe_rq.order_id = rr_ev.order_id " +
            "                               AND pe_rq.event_type = 'return_received' " +
            "                               AND pe_rq.metadata->>'request_id' = rr_ev.id::text " +
            "        WHERE rr_ev.tenant_id = s.tenant_id AND rr_ev.return_shipment_id = s.id " + requestSession + ") " +
            "OR " +
            // Request rule, untracked-arrival clause (6a)
            "EXISTS (SELECT 1 FROM return_requests rr_ut " +
            "        JOIN return_request_items ri_ut ON ri_ut.request_id = rr_ut.id AND ri_ut.tenant_id = rr_ut.tenant_id " +
            "        WHERE rr_ut.tenant_id = s.tenant_id AND rr_ut.return_shipment_id = s.id " +
            "          AND ri_ut.order_item_id IS NOT NULL AND ri_ut.arrived_at IS NOT NULL " +
            "          AND ri_ut.arrived_at >= s.created_at " + untrackedSession + ") " +
            "OR " +
            // Untracked-unit clause (Issue 1, V154)
            "EXISTS (SELECT 1 FROM untracked_unit_intakes uu_ev " +
            "        WHERE uu_ev.tenant_id = s.tenant_id AND uu_ev.shipment_id = s.id " +
            "          AND uu_ev.undone_at IS NULL " + unitSession + ") " +
            "OR " +
            // Rule 1
            "EXISTS (SELECT 1 FROM return_session_shipments rss_ev " +
            "        JOIN return_sessions rs_ev ON rs_ev.id = rss_ev.session_id AND rs_ev.tenant_id = rss_ev.tenant_id " +
            "        WHERE rss_ev.tenant_id = s.tenant_id AND rss_ev.awb = s.tracking_number " +
            "          AND rs_ev.status <> 'abandoned' " + rule1Session +
            "          AND EXISTS (SELECT 1 FROM piece_events pe_r1 " +
            "                      WHERE pe_r1.tenant_id = s.tenant_id AND pe_r1.order_id = s.order_id " +
            "                        AND pe_r1.event_type = 'return_received' " +
            "                        AND pe_r1.metadata->>'session_id' = rss_ev.session_id::text)) " +
            // Rule 2
            "OR (s.return_intake_completed_at IS NULL " +
            "    AND NOT EXISTS (SELECT 1 FROM shipments s_un " +
            "                    WHERE s_un.tenant_id = s.tenant_id AND s_un.order_id = s.order_id " +
            "                      AND s_un.shipment_leg = 'return' AND s_un.id <> s.id " +
            "                      AND s_un.return_intake_completed_at IS NULL " +
            "                      AND s_un.internal_state NOT IN ('terminated', 'cancelled')) " +
            "    AND (s.internal_state NOT IN ('created', 'with_courier', 'returning') " +
            "         OR NOT EXISTS (SELECT 1 FROM shipments s_ml " +
            "                        WHERE s_ml.tenant_id = s.tenant_id AND s_ml.order_id = s.order_id " +
            "                          AND s_ml.shipment_leg = 'return' AND s_ml.id <> s.id " +
            "                          AND s_ml.internal_state NOT IN ('terminated', 'cancelled'))) " +
            "    AND EXISTS (SELECT 1 FROM piece_events pe_ev " +
            "                WHERE pe_ev.tenant_id = s.tenant_id AND pe_ev.order_id = s.order_id " +
            "                  AND pe_ev.event_type = 'return_received' " +
            "                  AND pe_ev.occurred_at >= s.created_at " + rule2Session +
            "                  AND NOT EXISTS (SELECT 1 FROM return_session_shipments rss_o " +
            "                                  JOIN shipments s_o ON s_o.tenant_id = rss_o.tenant_id " +
            "                                                    AND s_o.tracking_number = rss_o.awb " +
            "                                  WHERE rss_o.tenant_id = s.tenant_id " +
            "                                    AND rss_o.session_id::text = pe_ev.metadata->>'session_id' " +
            "                                    AND s_o.order_id = s.order_id AND s_o.shipment_leg = 'return' " +
            "                                    AND s_o.id <> s.id " +
            "                                    AND s_o.internal_state NOT IN ('terminated', 'cancelled')))) " +
            ")";
    }

    /**
     * THE single definition of "return leg awaiting scan" (alias {@code s} = shipments):
     * a CRP return leg Bosta reports 'returned', intake not completed, and no scan evidence
     * under {@link #returnLegScanEvidenceSql} (any session — so a scan sitting in a
     * still-open session counts as scanned). Step 4c-1: evidence is per leg, so a newer
     * leg's scans no longer hide an older unscanned leg on the same order.
     * Shared by ExceptionService.detectReturnLegUnscanned() (which adds the age window)
     * and {@link #awaitingScan()} (any age) — never write a second copy.
     */
    public static final String RETURN_LEG_AWAITING_SCAN_SQL =
        "s.shipment_leg = 'return' " +
        "AND s.internal_state = 'returned'::shipment_internal_state " +
        "AND s.return_intake_completed_at IS NULL " +
        "AND NOT " + returnLegScanEvidenceSql(null) + " ";

    /**
     * THE single definition of a returned-to-sender parcel (Issue 1, signed off 2026-10-08): a
     * FORWARD leg Bosta brought back to the merchant — internal_state 'returned' and Bosta type
     * Return to Origin (the verify-by-fetch type.value uppercased, the V122 key; present in both the
     * v0 and the v2-list raw shapes). Only these forward legs get "Mark parcel received" and unit
     * rows in Scan returns; every other forward leg is unchanged. {@code alias} = shipments row.
     *
     * Non-Bosta couriers G3: OR a GENERIC forward leg in 'returned' — it gets there only through a Scan
     * returns scan of its waybill or a piece (GenericLegTransitions.markReturnedByScan; no courier status
     * exists), so it is a parcel returned to sender by definition. The Bosta branch is untouched and a
     * Bosta row can never satisfy the generic one (provider = 'generic').
     */
    public static String returnedToSenderSql(String alias) {
        return "((" + alias + ".shipment_leg = 'forward' " +
               "AND " + alias + ".internal_state = 'returned'::shipment_internal_state " +
               "AND upper(" + alias + ".raw #>> '{type,value}') = 'RETURN TO ORIGIN') " +
               "OR (" + alias + ".provider = 'generic' AND " + alias + ".shipment_leg = 'forward' " +
               "AND " + alias + ".internal_state = 'returned'::shipment_internal_state)) ";
    }

    /**
     * "Return To Receive" for ONE untracked unit (alias {@code u} = untracked_unit_intakes): marked
     * Arrived as sellable, not undone, and not resolved. One exception per unit, keyed on the row id
     * (an undo + re-mark is a new row, so a new key). Shared by ExceptionService.detectReturnToReceive()
     * and the Returns & exchanges case list (via ReturnCaseRules).
     *
     * V247 (2026-11-27): a unit LINKED to a tracked piece in Scan returns (a live
     * untracked_unit_piece_links row) is already in stock as that piece — nothing to receive.
     */
    public static final String UNIT_TO_RECEIVE_KEY_SQL = "'unit:' || u.id::text";
    public static final String UNIT_TO_RECEIVE_OPEN_SQL =
        "u.condition = 'sellable' AND u.undone_at IS NULL " +
        "AND NOT EXISTS (SELECT 1 FROM untracked_unit_piece_links lk " +
        "                WHERE lk.tenant_id = u.tenant_id AND lk.intake_id = u.id AND lk.undone_at IS NULL) " +
        "AND NOT EXISTS (SELECT 1 FROM exception_resolutions er " +
        "                WHERE er.tenant_id = u.tenant_id AND er.exception_type = 'return_to_receive' " +
        "                  AND er.subject_key = " + UNIT_TO_RECEIVE_KEY_SQL + ") ";

    /**
     * D4 (approved 2026-11-16, BRK-47431-EG) — THE one definition of "this allocation ({@code a}) makes its order line
     * tracked": it is live (active / packed), or it was released after its piece really left with the order
     * ({@code orderIdExpr}) — a with_courier / delivered event on the order's forward leg (OrderLineFreeze
     * .pieceLeftWithOrderSql, D1: the returned-and-restocked piece keeps its line tracked), or it came BACK for the order
     * from outside custody (a return_received event from with_courier / delivered / return_in_transit — the scan-back
     * of a piece that was out with the order). A released allocation whose piece never left with the order (picked
     * then unpicked, unpacked, a parcel taken apart — its intake was from packed / awaiting_pickup) does NOT count.
     */
    public static String trackingAllocationSql(String a, String orderIdExpr) {
        return "(" + a + ".status <> 'released' OR EXISTS (SELECT 1 FROM piece_events pe_tr " +
               "   WHERE pe_tr.piece_id = " + a + ".piece_id AND pe_tr.order_id = " + orderIdExpr + " AND (" +
               OrderLineFreeze.pieceLeftWithOrderSql("pe_tr", orderIdExpr) +
               "     OR (pe_tr.event_type = 'return_received' " +
               "         AND pe_tr.from_status::text IN ('with_courier', 'delivered', 'return_in_transit')))))";
    }

    /**
     * THE single definition of an order Traced never tracked: none of its order items has a tracking allocation
     * ({@link #trackingAllocationSql} — D4: live, or released after its piece left with the order; a restocked order
     * keeps those, so it still counts as tracked). {@code orderIdExpr} is the SQL expression for the order id (a column
     * reference or a bind '?'). Used by {@link #isOrderUntracked} and the return-session parcel view — never re-derive it.
     */
    public static String orderUntrackedSql(String orderIdExpr) {
        return "NOT EXISTS (SELECT 1 FROM order_items oi_ut " +
               "            JOIN allocations a_ut ON a_ut.order_item_id = oi_ut.id " +
               "            WHERE oi_ut.order_id = " + orderIdExpr + " AND " + trackingAllocationSql("a_ut", "oi_ut.order_id") + ") ";
    }

    public boolean isOrderUntracked(UUID orderId, UUID tenantId) {
        Boolean untracked = jdbc.queryForObject(
            "SELECT " + orderUntrackedSql("o.id") + " FROM orders o WHERE o.id = ? AND o.tenant_id = ?",
            Boolean.class, orderId, tenantId);
        return Boolean.TRUE.equals(untracked);
    }

    /**
     * "Return To Receive" is still open for a return leg — or, since Issue 1 (V154), a
     * returned-to-sender forward leg (alias {@code s}): marked received as a whole parcel
     * as untracked, and no exception_resolutions row for it resolved at/after the marking
     * (so undo + re-mark re-opens it). Shared by ExceptionService.detectReturnToReceive()
     * and listCrpReturns()'s awaitingReceiving flag.
     */
    public static final String RETURN_TO_RECEIVE_OPEN_SQL =
        "(s.shipment_leg = 'return' OR " + returnedToSenderSql("s") + ") " +
        "AND s.return_intake_outcome = 'received_untracked' " +
        "AND NOT EXISTS (SELECT 1 FROM exception_resolutions er " +
        "                WHERE er.tenant_id = s.tenant_id " +
        "                  AND er.exception_type = 'return_to_receive' " +
        "                  AND er.subject_key = s.id::text " +
        "                  AND er.resolved_at >= s.return_intake_completed_at) ";

    /**
     * When a return leg (alias {@code s}) entered 'returned': shipments.returned_at (stamped
     * by BostaWebhookJob.applyMappedState()), falling back to the earliest 'returned'
     * shipment_status_history row. NULL when neither exists.
     */
    public static final String RETURN_LEG_ENTERED_RETURNED_AT_SQL =
        "COALESCE(s.returned_at, " +
        "    (SELECT MIN(h.occurred_at) FROM shipment_status_history h " +
        "      WHERE h.shipment_id = s.id AND h.internal_state = 'returned')) ";

    /**
     * Returns page "courier returns waiting to be scanned": every return leg awaiting scan
     * (any age), with Bosta's own parcel description from shipments.raw.returnSpecs. No
     * customer name/phone/address — this feed is visible to workers.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> awaitingScan() {
        UUID tenantId = TenantContext.require();
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM shipments s WHERE s.tenant_id = ? AND " + RETURN_LEG_AWAITING_SCAN_SQL,
            Integer.class, tenantId);
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT s.id AS \"shipmentId\", s.tracking_number AS \"trackingNumber\", " +
            "       o.number AS \"orderNumber\", x.returned_at AS \"returnedAt\", " +
            "       (s.raw #>> '{returnSpecs,packageDetails,itemsCount}')::int AS \"itemsCount\", " +
            "       s.raw #>> '{returnSpecs,packageDetails,description}'   AS \"description\", " +
            "       s.raw #>> '{returnSpecs,packageDetails,descriptionAr}' AS \"descriptionAr\" " +
            "FROM shipments s " +
            "JOIN orders o ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "CROSS JOIN LATERAL (SELECT " + RETURN_LEG_ENTERED_RETURNED_AT_SQL + " AS returned_at) x " +
            "WHERE s.tenant_id = ? AND " + RETURN_LEG_AWAITING_SCAN_SQL +
            "ORDER BY x.returned_at DESC NULLS LAST, s.id DESC LIMIT 50",
            tenantId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", count);
        result.put("items", items);
        return result;
    }

    /**
     * Labeling only (return_kind='exchange_match'): true when a matched exchange
     * (status='matched') covers {@code orderId}. The exchange half of
     * {@link #hasActiveReturnLeg}, split out so a CRP-only cover is never labeled as an
     * exchange. Not an acceptance gate — acceptance still goes through hasActiveReturnLeg.
     */
    public boolean hasMatchedExchange(UUID orderId, UUID tenantId) {
        if (orderId == null) return false;
        Boolean exists = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM exchanges " +
            "  WHERE matched_order_id = ? AND tenant_id = ? AND status = 'matched')",
            Boolean.class, orderId, tenantId);
        return Boolean.TRUE.equals(exists);
    }

    /**
     * Closes out the order's active CRP return leg(s) AND any matched exchange once
     * every piece scanned into them has been dispositioned (restocked or marked damaged
     * — no piece remains at return_pending_inspection for this order). Called by
     * ReturnService.restock() / markDamaged() after every disposition.
     *
     * Without this, a return-leg shipment that reached a non-terminal state (typically
     * 'delivered' — the parcel physically arrived) and never gets another Bosta webhook
     * (the common case: Bosta has nothing further to report once a CRP parcel is
     * received) would suppress {@link #hasActiveReturnLeg} FOREVER for that order — a
     * completely unrelated LATER genuine unexpected return on the same order would be
     * wrongly suppressed too. The same is true of a matched exchange left at
     * status='matched' forever: Step 3 Part C's REPORT covers the gated scan-acceptance
     * change separately, but the resolution side (this method) does not depend on it —
     * it fires exactly when it did before, for a piece that already legally reached
     * return_pending_inspection (in-window customer return, or eventually the
     * out-of-window exchange path once approved).
     *
     * Order-scoped, not shipment/exchange-scoped: pieces carry no stored link back to
     * which return-leg shipment id they arrived via (piece_events.shipment_id records the
     * piece's original FORWARD shipment), so this checks "does the order have ANY piece
     * still at return_pending_inspection" rather than per-shipment/per-exchange piece
     * counts. Safe: if a SECOND, later CRP return leg or exchange starts after this one
     * resolves, hasActiveReturnLeg() picks it up independently via its own non-terminal
     * state — resolving early never blocks a future one.
     *
     * Step 4c-1 (V104, several return legs per order): the piece check stays order-scoped,
     * but only legs with scan evidence under {@link #returnLegScanEvidenceSql} and intake
     * not yet stamped are flipped — never a second leg that is still with the courier.
     *
     * Step 3C-fix (Test 2 gap): the CRP-leg resolution above stays unconditional — it has
     * no variant concept. The EXCHANGE resolution is different: on a multi-item matched
     * order, "no piece left at RPI" can become true from disposing a piece that ISN'T the
     * exchange's actual item (the order's OTHER, unrelated delivered item, also covered
     * by the same order-scoped {@link #hasActiveReturnLeg} bypass). Flipping the exchange
     * to return_received in that case would misrepresent it as resolved while its real
     * item was never returned. So the exchange branch is delegated to
     * {@link ExchangeMatchService#resolveIfDispositionedPieceMatches}, which only flips it
     * when {@code dispositionedPieceId} — the piece THIS call is actually resolving — is
     * the one the matcher would currently call "the" match. The piece itself always
     * finishes restocking/damaging via the caller's own ledger.transition() regardless;
     * this guard is purely about the exchange's own status, never about the piece.
     */
    public void resolveReturnLegIfComplete(UUID orderId, UUID tenantId, String dispositionedPieceId) {
        if (orderId == null) return;
        Integer stillPending = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pieces WHERE current_order_id = ? AND tenant_id = ? " +
            "AND status = 'return_pending_inspection'::piece_status",
            Integer.class, orderId, tenantId);
        if (stillPending != null && stillPending == 0) {
            // Step 4c-1: only legs with scan evidence (returnLegScanEvidenceSql, any session)
            // and intake not yet stamped. A leg still with the courier and no evidence of
            // its own is never touched — on a multi-leg order the dispositioned pieces may
            // belong to a different leg. Like before, this writes internal_state only: no
            // shipment_status_history row and no returned_at.
            jdbc.update(
                "UPDATE shipments s SET internal_state = 'returned'::shipment_internal_state " +
                "WHERE s.order_id = ? AND s.tenant_id = ? AND s.shipment_leg = 'return' " +
                "AND s.internal_state NOT IN (" + RETURN_LEG_TERMINAL_STATES + ") " +
                "AND s.return_intake_completed_at IS NULL " +
                "AND " + returnLegScanEvidenceSql(null),
                orderId, tenantId);
            exchangeMatchService.resolveIfDispositionedPieceMatches(orderId, tenantId, dispositionedPieceId);
        }
    }

    /**
     * Creates a return-leg shipment row for a CRP delivery, or finds the existing one
     * (idempotent on tracking_number). Inserts with shipment_leg='return' so it can
     * coexist with an active forward shipment. Since V104 there is no per-order limit on
     * return legs; the global UNIQUE tracking_number is the only guard, and this method
     * finds by tracking number before it inserts.
     */
    private UUID createOrFindReturnShipment(UUID tenantId, UUID orderId, String trackingNumber,
                                             String internalState, BostaDelivery delivery) {
        UUID existing = jdbc.query(
            "SELECT id FROM shipments WHERE tracking_number = ? AND tenant_id = ? AND provider = 'bosta'",
            rs -> rs.next() ? rs.getObject("id", UUID.class) : null,
            trackingNumber, tenantId);
        if (existing != null) {
            if (delivery != null && delivery.raw() != null) {
                String bostaId = delivery.raw().path("_id").asText(null);
                if (bostaId != null && !bostaId.isBlank()) {
                    jdbc.update(
                        "UPDATE shipments SET provider_delivery_id = ? " +
                        "WHERE id = ? AND provider_delivery_id IS NULL",
                        bostaId, existing);
                }
            }
            clearReconcileFlag(orderId, tenantId);
            linkReturnRequest(tenantId, orderId, trackingNumber, existing, delivery);
            return existing;
        }

        UUID id = UUID.randomUUID();
        String rawJson = (delivery != null && delivery.raw() != null)
            ? delivery.raw().toString() : null;
        String bostaId = (delivery != null && delivery.raw() != null)
            ? delivery.raw().path("_id").asText(null) : null;
        if (bostaId != null && bostaId.isBlank()) bostaId = null;
        com.traceability.integrations.bosta.BostaAttentionExtractor.AttentionFields afr =
            com.traceability.integrations.bosta.BostaAttentionExtractor.extract(
                delivery != null ? delivery.raw() : null);
        jdbc.update(
            "INSERT INTO shipments " +
            "(id, tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, " +
            " number_of_attempts, failed_delivery_attempts, last_attempt_at, last_failure_reason, " +
            " is_delayed, sla_breached, scheduled_at, courier_name, courier_phone, " +
            " raw, provider_delivery_id) " +
            "VALUES (?, ?, ?, 'bosta', ?, ?::shipment_internal_state, 'return', ?, ?, ?::timestamptz, ?, " +
            "        ?, ?, ?::timestamptz, ?, ?, ?::jsonb, ?)",
            id, tenantId, orderId, trackingNumber, internalState,
            afr.totalAttempts(), afr.failedDeliveryAttempts(),
            afr.lastAttemptAt() != null ? afr.lastAttemptAt().toString() : null,
            afr.lastFailureReason(),
            afr.isDelayed(), afr.slaBreached(), afr.scheduledAt(),
            afr.courierName(), afr.courierPhone(),
            rawJson, bostaId);
        com.traceability.integrations.bosta.ShipmentSettlement.apply(
            jdbc, id, delivery != null ? delivery.raw() : null);
        clearReconcileFlag(orderId, tenantId);
        linkReturnRequest(tenantId, orderId, trackingNumber, id, delivery);
        return id;
    }

    /**
     * Step 4c-3 — a return request whose Bosta booking produced this tracking number gets its
     * return_shipment_id. The booking side does the reverse (links an already-existing shipment
     * when it saves the tracking number), so webhook-first and booking-first both converge; the
     * booking sweeper repairs the one interleaving where both miss (4d-1).
     *
     * Step 4d-1 — when no request holds this tracking number, a leg the merchant booked by hand
     * in Bosta is matched to the order's single eligible approved request
     * ({@link ReturnRequestLifecycle#autoMatchLeg}); the tracking-number link always wins.
     */
    private void linkReturnRequest(UUID tenantId, UUID orderId, String trackingNumber, UUID shipmentId,
                                   BostaDelivery delivery) {
        requests.linkByTracking(tenantId, trackingNumber, shipmentId);
        requests.autoMatchLeg(tenantId, orderId, shipmentId, trackingNumber,
            ReturnRequestLifecycle.parseInstant(
                delivery != null && delivery.raw() != null ? delivery.raw().path("createdAt").asText(null) : null));
    }

    private void resolveUnlinked(UUID tenantId, String trackingNumber) {
        jdbc.update(
            "UPDATE unlinked_bosta_deliveries SET resolved = true, last_seen_at = now() " +
            "WHERE tenant_id = ? AND tracking_number = ? AND resolved = false",
            tenantId, trackingNumber);
    }

    // ---- PII helpers --------------------------------------------------------

    /**
     * Public entry point for BostaWebhookJob (linked path — shipment already existed,
     * so tryMatchDelivery was never called and PII was never written on first arrival).
     * Also called by tryMatchDelivery itself for the first-match path.
     */
    public void populateConsigneePii(UUID orderId, UUID tenantId, BostaDelivery delivery) {
        if (delivery == null || delivery.raw() == null) return;
        populateConsigneePiiFromRaw(orderId, tenantId, delivery.raw());
    }

    /**
     * Populates orders.customer_name / customer_phone / address from a raw Bosta JsonNode.
     *
     * Called by:
     *   • populateConsigneePii(delivery) above — first-match and subsequent-event paths
     *   • manualLink() — uses the raw stored in unlinked_bosta_deliveries, no API call needed
     *
     * Fill-only-if-null: COALESCE keeps any existing Shopify-sourced value untouched.
     * GDPR guard: skips the UPDATE entirely if pii_redacted_at IS NOT NULL.
     *
     * Verified Bosta v0 field paths (delivery-receiver.json + BostaShapeRegressionTest):
     *   name  ← receiver.fullName (fallback: firstName + " " + lastName)
     *   phone ← receiver.phone (E.164, normalized to canonical 01XXXXXXXXX)
     *   addr  ← dropOffAddress.{firstLine, city.name, zone.name, district.name}
     *           (CRP / type.code=25: pickupAddress — the customer; dropOffAddress is the merchant)
     */
    void populateConsigneePiiFromRaw(UUID orderId, UUID tenantId, JsonNode raw) {
        if (raw == null) return;

        // Name: prefer fullName, fall back to firstName + lastName
        String fullName = raw.path("receiver").path("fullName").asText(null);
        if (fullName == null || fullName.isBlank()) {
            String first = raw.path("receiver").path("firstName").asText(null);
            String last  = raw.path("receiver").path("lastName").asText(null);
            if (first != null || last != null) {
                fullName = ((first != null ? first : "") + " " + (last != null ? last : "")).strip();
                if (fullName.isBlank()) fullName = null;
            }
        }

        // Phone: normalize to canonical 01XXXXXXXXX
        String phone = normalizePhone(raw.path("receiver").path("phone").asText(null));

        // Address: build JSON only when at least one field is present.
        // CRP (type 25): the customer is where the courier PICKS UP — pickupAddress.
        // dropOffAddress/returnAddress on a CRP are the merchant's own location, and
        // writing those into orders.address would pollute the customer's record.
        // receiver is the customer on both SEND and CRP (the merchant is raw.sender).
        JsonNode drop     = raw.path("type").path("code").asInt(-1) == 25
                            ? raw.path("pickupAddress") : raw.path("dropOffAddress");
        String firstLine  = drop.path("firstLine").asText(null);
        String city       = drop.path("city").path("name").asText(null);
        String zone       = drop.path("zone").path("name").asText(null);
        String district   = drop.path("district").path("name").asText(null);

        String addressJson = null;
        if (firstLine != null || city != null || zone != null || district != null) {
            ObjectNode addr = mapper.createObjectNode();
            if (firstLine != null) addr.put("firstLine", firstLine);
            if (city     != null) addr.put("city",      city);
            if (zone     != null) addr.put("zone",      zone);
            if (district != null) addr.put("district",  district);
            addressJson = addr.toString();
        }

        if (fullName == null && phone == null && addressJson == null) return;

        // Build B: pii_source becomes 'bosta' only when Bosta itself fills an empty field and no source is
        // recorded yet — a Shopify-filled order keeps 'shopify' (and its name / phone: fill-only).
        jdbc.update(
            "UPDATE warehouse_orders " +
            "SET customer_name  = COALESCE(customer_name,  ?), " +
            "    customer_phone = COALESCE(customer_phone, ?), " +
            "    address        = COALESCE(address,        ?::jsonb), " +
            "    pii_source     = CASE WHEN pii_source IS NULL " +
            "                           AND ((customer_name  IS NULL AND ?::text  IS NOT NULL) " +
            "                             OR (customer_phone IS NULL AND ?::text  IS NOT NULL) " +
            "                             OR (address        IS NULL AND ?::jsonb IS NOT NULL)) " +
            "                          THEN 'bosta' ELSE pii_source END " +
            "WHERE id = ? AND tenant_id = ? " +
            "  AND pii_redacted_at IS NULL",
            fullName, phone, addressJson, fullName, phone, addressJson, orderId, tenantId);

        log.debug("Populated consignee PII for order {} from Bosta receiver", orderId);
    }

    // ---- matching helpers ---------------------------------------------------

    /**
     * Matches a Bosta delivery to an order by businessReference (order number) or
     * shopifyOrderId (Shopify numeric order ID from plugin-created deliveries).
     *
     * LIMIT 2 is intentional: if the DB returns 2 rows the strong key is ambiguous
     * (same order number stored twice — shouldn't happen, but guard anyway).
     * Ambiguous → StrongMatch.ambiguous() so tryMatchDelivery routes to unlinked
     * immediately without falling through to phone+COD.
     */
    private StrongMatch matchByBusinessReference(UUID tenantId, String businessRef, String shopifyOrderId) {
        // 2026-10-05: the shared reference rule (OrderReference) — as sent, '#'-stripped / '#'-prefixed,
        // external_id, and both sides of a ':' (BROEK's "BRK-44903-EG:BRK-44903-EG-R1" customer-return
        // pickups), then shopifyInfo.orderId as a Shopify GID; internal orders never match.
        List<UUID> ids = com.traceability.integrations.bosta.OrderReference.resolve(
            jdbc, tenantId, businessRef, shopifyOrderId);
        log.debug("matchByBusinessReference: ref='{}' shopifyOrderId='{}' → {} row(s)",
            businessRef, shopifyOrderId, ids.size());
        if (ids.size() == 1) return StrongMatch.found(ids.get(0));
        if (ids.size() > 1) {
            log.warn("matchByBusinessReference: AMBIGUOUS — ref='{}' / shopifyOrderId='{}' matched {} orders for tenant={}",
                businessRef, shopifyOrderId, ids.size(), tenantId);
            return StrongMatch.ambiguous();
        }
        return StrongMatch.notFound();
    }

    /**
     * Phone+COD fallback matcher.
     *
     * Phone normalization contract: both sides are canonicalized to 11-digit 01XXXXXXXXX form.
     *   Bosta side: normalized in Java by normalizePhone() before the query.
     *   Order side: normalized at query time via the SQL expression
     *     '0' || RIGHT(REGEXP_REPLACE(customer_phone, '[^0-9]', '', 'g'), 10)
     *   This means the storage format of orders.customer_phone cannot cause silent mismatches;
     *   '+20XXXXXXXXXX', '00201XXXXXXXXX', '01XXXXXXXXX', and forms with spaces all canonicalize
     *   identically. The functional index on this expression (V19) keeps the lookup fast once
     *   PCD approval lands and customer_phone is populated.
     *
     * Pre-PCD state: all orders.customer_phone are NULL. The phone+COD query returns 0 rows
     * for every delivery (NULL equality is always false), so all fallback deliveries route to
     * unlinked_bosta_deliveries with reason NO_MATCH. This is safe and expected; the operator
     * resolves manually. Once PCD is approved, the same code auto-links without change.
     *
     * COD = 0 (prepaid): treated as a valid match value, not "missing". Passing cod=0 to
     * the query is correct. Note that prepaid orders currently store cod_amount=NULL
     * (not 0) so a Bosta COD=0 will produce NO_MATCH in practice — acceptable because
     * phone+COD together disambiguate once phones are populated, and a 0-amount match
     * without phone confirmation would be too ambiguous anyway.
     */
    private MatchResult matchByPhoneAndCod(UUID tenantId, BostaDelivery delivery) {
        if (delivery.raw() == null) return MatchResult.flagged(REASON_NO_MATCH);
        JsonNode raw = delivery.raw();

        // COD: flat scalar at raw.cod (NOT nested raw.cod.amount).
        // A present value of 0 is valid (prepaid order) — only absent or JSON-null is "missing".
        JsonNode codNode = raw.path("cod");
        if (codNode.isMissingNode() || codNode.isNull()) {
            return MatchResult.flagged(REASON_NO_MATCH);
        }
        BigDecimal cod;
        try { cod = new BigDecimal(codNode.asText()); }
        catch (NumberFormatException e) { return MatchResult.flagged(REASON_NO_MATCH); }

        // Normalize Bosta phone. If absent or invalid → COD-only matching, which is too
        // ambiguous to auto-link. Flag immediately without running a candidate query.
        // Bosta v0 API places the recipient in "receiver", not "consignee".
        String rawPhone   = raw.path("receiver").path("phone").asText(null);
        String bostaPhone = normalizePhone(rawPhone);
        if (bostaPhone == null) {
            return MatchResult.flagged(REASON_COD_ONLY);
        }

        // Candidate query: phone+COD+non-terminal+no-active-shipment.
        // Terminal statuses: delivered, returned, lost, cancelled.
        // NOT EXISTS sub-select excludes orders already linked to an active shipment,
        // providing a secondary concurrency guard alongside the ux_active_shipment_per_order
        // partial unique index (V19).
        List<UUID> candidates = jdbc.query(
            "SELECT id FROM merchant_orders " +
            "WHERE tenant_id = ? " +
            "  AND '0' || RIGHT(REGEXP_REPLACE(customer_phone, '[^0-9]', '', 'g'), 10) = ? " +
            "  AND cod_amount = ? " +
            "  AND status NOT IN ('delivered','returned','lost','cancelled') " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM shipments s " +
            "      WHERE s.order_id  = merchant_orders.id " +
            "        AND s.tenant_id = ? " +
            "        AND s.internal_state NOT IN ('terminated','cancelled') " +
            "  )",
            (rs, i) -> rs.getObject("id", UUID.class),
            tenantId, bostaPhone, cod, tenantId);

        return switch (candidates.size()) {
            case 0  -> MatchResult.flagged(REASON_NO_MATCH);
            case 1  -> MatchResult.linked(candidates.get(0));
            default -> MatchResult.flagged(REASON_AMBIGUOUS_MULTI);
        };
    }

    /**
     * Normalizes an Egyptian phone number to canonical 11-digit 01XXXXXXXXX form.
     * Returns null for absent, malformed, or non-Egyptian numbers.
     *
     * Handles:
     *   +201001234567   (E.164, 12 digits after stripping '+')
     *   00201001234567  (IDD prefix, 14 digits)
     *   201001234567    (country code without '+', 12 digits)
     *   01001234567     (local, already canonical, 11 digits)
     *   1001234567      (local without leading zero, 10 digits)
     *   +20 100 123 4567 (E.164 with spaces)
     */
    public static String normalizePhone(String phone) {
        if (phone == null) return null;
        String digits = phone.replaceAll("[^0-9]", "");
        if (digits.startsWith("0020") && digits.length() == 14) {
            digits = "0" + digits.substring(4);   // 0020XXXXXXXXXX → 0XXXXXXXXXX
        } else if (digits.startsWith("20") && digits.length() == 12) {
            digits = "0" + digits.substring(2);   // 20XXXXXXXXXX → 0XXXXXXXXXX
        } else if (digits.length() == 10) {
            digits = "0" + digits;                // XXXXXXXXXX → 0XXXXXXXXXX (missing leading zero)
        }
        if (digits.startsWith("01") && digits.length() == 11) return digits;
        return null;
    }

    // ---- private record for matchByPhoneAndCod result ----------------------

    private record MatchResult(UUID orderId, String reason) {
        static MatchResult linked(UUID id)        { return new MatchResult(id, null); }
        static MatchResult flagged(String reason) { return new MatchResult(null, reason); }
    }
}
