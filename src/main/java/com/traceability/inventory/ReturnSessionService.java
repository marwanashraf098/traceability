package com.traceability.inventory;

import com.traceability.portal.ReturnRequestLifecycle;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * FR-24: session-based returns rebuild. Replaces the old waybill-first returns session
 * (which required a shipment match up front and rode the shared `receipts` table,
 * kind='returns' — see V29__returns_session.sql). That flow is fully superseded here;
 * old closed sessions become inert history (piece history stays intact in piece_events,
 * no backfill into the new tables per the FR-24 build plan).
 *
 * Model: a session is a free-scan working set. Each scan resolves to one of three
 * outcomes — legal (piece transitions to return_pending_inspection, item created
 * disposition=pending), illegal-state (piece is ours but not in a return-eligible
 * status — no transition, item created unexpected=true, disposition can only ever
 * become 'mismatch'), or foreign (matches nothing of ours — 422, no row written at
 * all). An AWB scan doesn't create a persisted row; it surfaces the shipment's
 * still-unscanned expected pieces as a transient, recomputed-on-read list (backed by
 * return_session_shipments, which just remembers which AWBs were scanned into this
 * session for the close-summary count + audit).
 *
 * Abandon does NOT revert (change B, approved 2026-08-14): undispositioned legal-scan
 * pieces simply stay at return_pending_inspection and resurface as "unassigned
 * pending" — no reverse InventoryLedger.ALLOWED pairs, no cancel event. The session
 * itself is soft-deleted (status='abandoned', rows kept) since real pieces and
 * piece_events already reference it by the time abandon can be called.
 *
 * InventoryLedger remains the sole writer of piece_events — this service only calls
 * ledger.transition() (legal-scan transitions), ledger.recordReturnReceived() (the
 * "adopt" sibling-append for a piece already at return_pending_inspection before this
 * session touched it — 3rd write path), ledger.recordLabelReprinted() (reprint — 4th
 * write path), and ReturnService.restock()/markDamaged() (which themselves only call
 * ledger.transition()).
 */
@Service
public class ReturnSessionService {

    /**
     * Q2: a session item was scanned on a paired phone — its return_received event in this
     * session carries {"via":"phone"} (piece_events stays the single history source).
     * Illegal-state scans write no event and so are never marked.
     */
    static final String VIA_PHONE_SQL =
        "EXISTS (SELECT 1 FROM piece_events pe WHERE pe.piece_id = i.piece_id AND pe.tenant_id = i.tenant_id " +
        "        AND pe.event_type = 'return_received' AND pe.metadata->>'session_id' = i.session_id::text " +
        "        AND pe.metadata->>'via' = 'phone')";

    /**
     * returns-expected-back: the item's piece is on an AWB scanned in this session — a shipment
     * the piece's own events carry, or any leg of its order. Display only (which reason the
     * UNEXPECTED badge shows); never an acceptance or "expected back" rule.
     */
    static final String ON_SCANNED_AWB_SQL =
        "EXISTS (SELECT 1 FROM return_session_shipments rss " +
        "        JOIN shipments s ON s.tracking_number = rss.awb AND s.tenant_id = rss.tenant_id " +
        "        WHERE rss.session_id = i.session_id AND rss.tenant_id = i.tenant_id " +
        "          AND (s.order_id = p.current_order_id " +
        "               OR s.id IN (SELECT pe.shipment_id FROM piece_events pe " +
        "                           WHERE pe.piece_id = i.piece_id AND pe.tenant_id = i.tenant_id " +
        "                             AND pe.shipment_id IS NOT NULL)))";

    private static final Logger log = LoggerFactory.getLogger(ReturnSessionService.class);

    /** Statuses from which a scan legally moves a piece into return_pending_inspection. */
    private static final Set<PieceStatus> LEGAL_SCAN_STATUSES = Set.of(
        PieceStatus.RETURN_IN_TRANSIT, PieceStatus.WITH_COURIER, PieceStatus.AWAITING_PICKUP,
        PieceStatus.DELIVERED, PieceStatus.RETURN_PENDING_INSPECTION
    );

    private final JdbcTemplate       jdbc;
    private final InventoryLedger    ledger;
    private final ReturnService      returnService;
    private final ShipmentLinkService shipmentLinkService;
    private final Clock              clock;
    /** Step 4d-1: return-request attribution + lifecycle, on this service's own JdbcTemplate. */
    private final ReturnRequestLifecycle requests;
    /** Issue 1 (V154): untracked order lines on a parcel, one row per unit — same JdbcTemplate. */
    private final UntrackedParcelUnits untrackedUnits;
    /** Non-Bosta couriers G3: a generic leg scanned back becomes 'returned' — on this service's own connection. */
    private final com.traceability.courier.GenericLegTransitions genericLegs;
    /** V247: "this label is that unit" — the candidate rule and guards, same JdbcTemplate. */
    private final UntrackedUnitLinks unitLinks;
    /** V247: a damaged link moves the piece available → damaged through the one Lookup adjust path. */
    private PieceAdjustService pieceAdjust;

    /**
     * V247 (Q2): THE "still blocks closing" rule for a pending item {@code i} (piece {@code p}): only a LEGAL scan —
     * the piece is at return_pending_inspection, so restock / damaged are possible. A pending item in any other state
     * (an illegal-state scan) no longer blocks: close marks it 'needs_review' and a manager alert follows
     * (return_needs_review). Used by close() and ReturnSessionAutoCloseJob.
     */
    public static final String BLOCKS_CLOSE_SQL =
        "(i.disposition = 'pending' AND p.status = 'return_pending_inspection'::piece_status)";

    public ReturnSessionService(JdbcTemplate jdbc, InventoryLedger ledger,
                                ReturnService returnService, ShipmentLinkService shipmentLinkService,
                                Clock clock) {
        this.jdbc                = jdbc;
        this.ledger              = ledger;
        this.returnService       = returnService;
        this.shipmentLinkService = shipmentLinkService;
        this.clock               = clock;
        this.requests            = new ReturnRequestLifecycle(jdbc);
        this.untrackedUnits      = new UntrackedParcelUnits(jdbc);
        this.genericLegs         = new com.traceability.courier.GenericLegTransitions(jdbc, ledger);
        this.unitLinks           = new UntrackedUnitLinks(jdbc, untrackedUnits);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setPieceAdjustService(PieceAdjustService pieceAdjust) {
        this.pieceAdjust = pieceAdjust;
    }

    // ── Create / open ─────────────────────────────────────────────────────────

    /**
     * Claim-before-call: the INSERT itself is the one-open-session-per-tenant guard
     * (return_sessions_one_open_per_tenant, V73). A concurrent second call gets a
     * DuplicateKeyException from the DB driver, propagated uncaught — Spring rolls the
     * transaction back cleanly. The controller catches it and calls
     * getOpenSessionSummary() (a fresh, separate transaction) to build the 409 body;
     * querying inside THIS transaction after the violation would fail outright —
     * Postgres aborts the whole transaction on the constraint violation and only a
     * rollback is valid until it ends (see TransferService's identical note on
     * transfer_pieces_one_active for the same pattern).
     */
    @Transactional
    public UUID createSession(String note, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        UUID id = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO return_sessions (id, tenant_id, status, opened_by, note) " +
            "VALUES (?, ?, 'open', ?, ?)",
            id, tenantId, actorUserId, note);
        return id;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOpenSessionSummary() {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT rs.id, rs.opened_by, rs.opened_at, " +
            "       (SELECT COUNT(*) FROM return_session_items i " +
            "        WHERE i.session_id = rs.id AND i.tenant_id = rs.tenant_id) AS piece_count " +
            "FROM return_sessions rs WHERE rs.tenant_id = ? AND rs.status = 'open'",
            tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ── Abandon (soft-delete, no revert — change B) ──────────────────────────────

    @Transactional
    public void abandon(UUID sessionId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        jdbc.update(
            "UPDATE return_sessions SET status = 'abandoned', closed_by = ?, closed_at = now() " +
            "WHERE id = ? AND tenant_id = ?",
            actorUserId, sessionId, tenantId);
    }

    // ── Scan ──────────────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> scan(UUID sessionId, String rawScan, UUID locationId, UUID actorUserId) {
        return scan(sessionId, rawScan, locationId, actorUserId, false);
    }

    /**
     * Q2: {@code viaPhone} — verified server-side by the caller (PhoneScanSource) — adds
     * {"via":"phone"} to the metadata of every return_received event this scan writes (the
     * history is the single source; no row of its own). Nothing else about the scan changes.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> scan(UUID sessionId, String rawScan, UUID locationId, UUID actorUserId,
                                    boolean viaPhone) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);

        String cleaned = rawScan == null ? "" : rawScan.replaceAll("\\s+", "");
        if (cleaned.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Empty scan");
        }

        Map<String, Object> piece = fetchPieceByScan(cleaned, tenantId);
        // Flexible labeling v1: an untagged piece is only matchable by its typed internal code and
        // never leaves untagged (it's tagged at packing) — refused. Order seals (slice 8) revisit this.
        if (piece != null && Boolean.TRUE.equals(piece.get("untagged"))) throw com.traceability.labels.UntaggedException.piece();
        if (piece != null) {
            return scanPiece(sessionId, tenantId, piece, locationId, actorUserId, viaPhone);
        }

        String trackingNumber = TrackingNumberNormalizer.normalize(cleaned);
        // G3: the shared generic resolver (G2) — OFF, with no key lookup, for a tenant with the switch off and no
        // live generic shipment; then everything here is exactly the Bosta path.
        WaybillScanKeys.Generic generic = WaybillScanKeys.lookup(jdbc, tenantId, cleaned);
        if (trackingNumber != null) {
            List<Map<String, Object>> shipmentRows = jdbc.queryForList(
                "SELECT 1 FROM shipments WHERE tracking_number = ? AND tenant_id = ? AND provider = 'bosta'",
                trackingNumber, tenantId);
            if (!shipmentRows.isEmpty()) {
                if (generic.matched()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, WaybillScanKeys.AMBIGUOUS_EN);
                }
                return scanAwb(sessionId, tenantId, trackingNumber, viaPhone);
            }
        }
        if (generic.matched()) {
            return scanGenericAwb(sessionId, tenantId, generic.match(), viaPhone);
        }
        // G4a: no generic forward shipment carries the key — a portal request's generic RETURN leg may (the
        // tracking number the merchant entered). Only for a key the resolver computed (generic keys apply here).
        if (generic.kind() == WaybillScanKeys.Kind.NONE) {
            WaybillScanKeys.Match returnLeg = WaybillScanKeys.lookupReturnLeg(jdbc, tenantId, generic.key());
            if (returnLeg != null) return scanGenericReturnLeg(sessionId, tenantId, returnLeg, viaPhone);
        }

        // Flexible labeling: a printed label nobody has tagged a piece with yet.
        var unusedLabel = com.traceability.labels.UnusedLabels.find(jdbc, tenantId, ScanInputNormalizer.normalizePiece(cleaned));
        if (unusedLabel.isPresent()) {
            throw com.traceability.labels.UnusedLabels.notUsedYet(unusedLabel.get());
        }
        // Foreign scan: nothing of ours matched. No row written, ledger untouched.
        log.warn("Foreign return scan: raw={} session={} tenant={}", rawScan, sessionId, tenantId);
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
            "Scan does not match any piece or shipment: " + rawScan);
    }

    /**
     * G3 — a generic (non-Bosta courier) waybill scanned back. No courier status exists for it, so the scan IS the
     * evidence: a leg with the courier or delivered becomes 'returned' (GenericLegTransitions, source return_scan)
     * and its pieces are then expected back (ShipmentLinkService.isExpectedBack reads that history row). The
     * session remembers the AWB as its tracking number plus the shipment id (V173), so the parcel card and every
     * existing awb reader work as for a Bosta parcel. Pieces move one by one as they are scanned, like Bosta's.
     */
    private Map<String, Object> scanGenericAwb(UUID sessionId, UUID tenantId, WaybillScanKeys.Match match, boolean viaPhone) {
        // G4a: while a customer return of the order is in progress (a portal request, or a generic return leg
        // awaiting intake), its original waybill coming back is the CUSTOMER's parcel — the forward leg stays as
        // it is (delivered), not "returned to sender". Otherwise G3 unchanged.
        if (!com.traceability.courier.GenericPortalReturns.customerReturnInProgress(jdbc, tenantId, match.orderId())) {
            genericLegs.markReturnedByScan(tenantId, match.shipmentId());
        }
        jdbc.update(
            "INSERT INTO return_session_shipments (id, tenant_id, session_id, awb, via_phone, shipment_id) " +
            "VALUES (?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT (session_id, awb) DO UPDATE SET via_phone = return_session_shipments.via_phone OR EXCLUDED.via_phone",
            UUID.randomUUID(), tenantId, sessionId, match.trackingNumber(), viaPhone, match.shipmentId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scanType", "awb");
        result.put("awb", match.trackingNumber());
        result.put("carrier", match.carrierName());
        result.put("expectedPieces", fetchExpectedPieces(sessionId, tenantId));
        return result;
    }

    /**
     * G4a — a portal request's generic RETURN leg scanned back by its tracking number: no courier status exists
     * and nothing moves here. The session remembers it (its own tracking number + shipment id, like G3's
     * generic waybill), so the request's parcel card opens and the canonical evidence rule's Rule 1 sees it;
     * pieces move one by one as they are scanned. The leg becomes 'returned' when the session closes and
     * stamps its intake (GenericLegTransitions.markIntakeCompleteReturnLegsReturned).
     */
    private Map<String, Object> scanGenericReturnLeg(UUID sessionId, UUID tenantId, WaybillScanKeys.Match match,
                                                     boolean viaPhone) {
        jdbc.update(
            "INSERT INTO return_session_shipments (id, tenant_id, session_id, awb, via_phone, shipment_id) " +
            "VALUES (?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT (session_id, awb) DO UPDATE SET via_phone = return_session_shipments.via_phone OR EXCLUDED.via_phone",
            UUID.randomUUID(), tenantId, sessionId, match.trackingNumber(), viaPhone, match.shipmentId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scanType", "awb");
        result.put("awb", match.trackingNumber());
        result.put("carrier", match.carrierName());
        result.put("expectedPieces", fetchExpectedPieces(sessionId, tenantId));
        return result;
    }

    private Map<String, Object> scanPiece(UUID sessionId, UUID tenantId, Map<String, Object> piece,
                                          UUID requestedLocationId, UUID actorUserId, boolean viaPhone) {
        String pieceId = (String) piece.get("id");
        // 123ru7v2cc0 commit 2: a return session has no location and Scan returns sends none — the piece lands at the
        // main warehouse (ReturnService.restock's rule), on its event AND pieces.current_location_id. No main warehouse →
        // null, exactly as before (a scan is never refused for it).
        UUID locationId = PieceEventLocation.orMain(jdbc, tenantId, requestedLocationId);

        // Idempotent re-scan: same piece already has an item row in this session — return
        // it as-is rather than re-processing (single post-action view, no duplicate work).
        List<Map<String, Object>> existing = jdbc.queryForList(
            "SELECT id FROM return_session_items WHERE session_id = ? AND piece_id = ? AND tenant_id = ?",
            sessionId, pieceId, tenantId);
        if (!existing.isEmpty()) {
            return itemRow((UUID) existing.get(0).get("id"), tenantId);
        }

        PieceStatus current   = PieceStatus.fromDb((String) piece.get("status"));
        UUID orderId          = (UUID) piece.get("order_id");
        UUID shipmentId       = (UUID) piece.get("shipment_id");
        UUID pieceVariantId   = (UUID) piece.get("variant_id");
        // D3 (approved 2026-11-16, BRK-47903-EG; narrowed 2026-11-16): a piece still packed / awaiting pickup whose
        // order's waybill is DEAD — deleted in Bosta, or cancelled / terminated — and no forward leg of the order ever
        // moved never left Traced: the parcel was taken apart. It goes back on the shelf (an unpack), never a return:
        // no 'rto', no inspection, no Shopify +1, the order's demand intact. A live 'created' waybill keeps today's
        // path (flagged unexpected) — ReturnsExpectedBackTest e5 / w2.
        if ((current == PieceStatus.PACKED || current == PieceStatus.AWAITING_PICKUP) && orderId != null
                && waybillDiedBeforeItMoved(orderId, tenantId)) {
            return unpackByScan(sessionId, tenantId, pieceId, current, orderId, locationId, actorUserId, viaPhone);
        }
        // D3 idempotent re-scan: the piece this session already put back on the shelf — same answer, nothing written.
        if (current == PieceStatus.AVAILABLE) {
            List<Map<String, Object>> unpacked = jdbc.queryForList(
                "SELECT pe.order_id, o.number FROM piece_events pe LEFT JOIN warehouse_orders o ON o.id = pe.order_id AND o.tenant_id = pe.tenant_id " +
                "WHERE pe.piece_id = ? AND pe.tenant_id = ? AND pe.event_type = 'unpacked' " +
                "  AND pe.metadata->>'via' = 'return_scan' AND pe.metadata->>'session_id' = ? " +
                "  AND pe.occurred_at = (SELECT max(x.occurred_at) FROM piece_events x WHERE x.piece_id = pe.piece_id)",
                pieceId, tenantId, sessionId.toString());
            if (!unpacked.isEmpty()) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("scanType", "unpacked");
                result.put("pieceId", pieceId);
                result.put("orderId", unpacked.get(0).get("order_id"));
                result.put("orderNumber", unpacked.get(0).get("number"));
                result.put("orderReopened", false);
                return result;
            }
        }
        // Defect replacement S5 (D2): is this the OUTGOING piece of a live exchange (the replacement the customer
        // should have)? Decided here, before the G3 marking below can turn a delivered generic leg into 'returned';
        // recorded on the return_received event (ReturnGradingHints). A scan attributed to a request is never one.
        ReturnGradingHints.Outgoing outgoing = (current == PieceStatus.WITH_COURIER || current == PieceStatus.DELIVERED)
            ? ReturnGradingHints.outgoing(jdbc, tenantId, pieceId) : null;
        // G3: a piece of an order whose GENERIC forward leg is with the courier or delivered — the scan is the
        // return evidence (same rule as its waybill): the leg becomes 'returned', the piece is expected back.
        // Never a Bosta leg (returnableGenericLeg reads provider = 'generic' only).
        boolean genericReturn = false;
        if (current == PieceStatus.WITH_COURIER || current == PieceStatus.AWAITING_PICKUP || current == PieceStatus.DELIVERED) {
            UUID genericLeg = genericLegs.returnableGenericLeg(tenantId, orderId);
            // G4a: a DELIVERED piece of an order whose customer return is in progress (a portal request on it —
            // which is what attribution below binds to — or a generic return leg awaiting intake) is the
            // customer's return: no "returned to sender" marking; the request rules below accept it.
            // S4: likewise a delivered piece a Shopify-native return expects back is the customer's return.
            if (genericLeg != null && current == PieceStatus.DELIVERED
                    && (com.traceability.courier.GenericPortalReturns.customerReturnInProgress(jdbc, tenantId, orderId)
                        || shipmentLinkService.shopifyReturnExpects(tenantId, pieceId, orderId, pieceVariantId))) {
                genericLeg = null;
            }
            if (genericLeg != null) {
                genericLegs.markReturnedByScan(tenantId, genericLeg);
                shipmentId = genericLeg;
                genericReturn = true;
            }
        }
        String metaSuffix     = "\"session_id\":\"" + sessionId + "\"" + (viaPhone ? ",\"via\":\"phone\"" : "");
        boolean legal;
        boolean unexpected = false;
        // Step 4d-1: the open return-request item this scan was attributed to (DELIVERED only).
        ReturnRequestLifecycle.Attribution attribution = null;

        switch (current) {
            case RETURN_IN_TRANSIT -> {
                legal = true;
                String meta = "{\"return_kind\":\"rto\"," + metaSuffix + "}";
                ledger.transition(pieceId, PieceStatus.RETURN_IN_TRANSIT, PieceStatus.RETURN_PENDING_INSPECTION,
                    "return_received", actorUserId, new TransitionContext(orderId, shipmentId, locationId, orderId, meta));
            }
            case WITH_COURIER -> {
                legal = true;
                // Not unexpected if the courier is bringing it back — its forward leg is on its
                // way back to sender (RTO states move no piece before 46), or the order has a
                // CRP return leg / matched exchange in flight. ShipmentLinkService.isExpectedBack
                // is the one rule; detectUnexpectedReturn uses it too.
                unexpected = !shipmentLinkService.isExpectedBack(shipmentId, orderId, tenantId, pieceId, pieceVariantId);
                String meta = "{\"return_kind\":\"rto\"," + metaSuffix
                    + (outgoing == null ? "" : "," + outgoing.metaFragment()) + "}";
                ledger.transition(pieceId, PieceStatus.WITH_COURIER, PieceStatus.RETURN_PENDING_INSPECTION,
                    "return_received", actorUserId, new TransitionContext(orderId, shipmentId, locationId, orderId, meta));
            }
            case AWAITING_PICKUP -> {
                legal = true;
                unexpected = !shipmentLinkService.isExpectedBack(shipmentId, orderId, tenantId, pieceId, pieceVariantId);
                String meta = "{\"return_kind\":\"rto\"," + metaSuffix + "}";
                ledger.transition(pieceId, PieceStatus.AWAITING_PICKUP, PieceStatus.RETURN_PENDING_INSPECTION,
                    "return_received", actorUserId, new TransitionContext(orderId, shipmentId, locationId, orderId, meta));
            }
            case DELIVERED -> {
                // Step 4d-1: a piece bound to an 'awaiting' item of an open return request on
                // this order (approved / pickup_booked / received) — or a same-variant
                // substitute for one — is expected back regardless of the return window: the
                // merchant approved this specific return. Anything else is never attached.
                UUID variantId = (UUID) piece.get("variant_id");
                attribution = requests.attributionFor(tenantId, orderId, pieceId, variantId);
                boolean inWindow = withinReturnWindow(pieceId, tenantId);
                // Step 3C: a matched exchange's old item is expected back regardless of the
                // generic customer-return window — the merchant already confirmed this
                // specific return via matching (ExchangeMatchService/Part D), so it isn't a
                // walk-in "is this even still returnable" judgment call. hasActiveReturnLeg()
                // is order-scoped (see Test 2 in the Step 3C report) — any delivered piece on
                // a matched-exchange order clears this, not only the specific matched variant.
                boolean matchedExchangeCover = !inWindow && shipmentLinkService.hasActiveReturnLeg(orderId, tenantId);
                // Scan-as-truth: a CRP return leg that hasn't had its intake scan yet —
                // including one Bosta already reports 'returned' (state 46), which
                // hasActiveReturnLeg() treats as terminal — covers the order's delivered
                // pieces. Return-leg courier states no longer move pieces, so this scan is
                // the ONLY way such a piece reaches return_pending_inspection.
                boolean crpAwaitingIntake = shipmentLinkService.hasReturnLegAwaitingIntake(orderId, tenantId);
                // S4: a Shopify-native return of this order (a replacement's: of its original) expects this
                // variant back — accepted regardless of the window, like an approved Traced request.
                boolean shopifyReturn = shipmentLinkService.shopifyReturnExpects(tenantId, pieceId, orderId, variantId);
                if (attribution != null || inWindow || matchedExchangeCover || crpAwaitingIntake || genericReturn
                        || shopifyReturn) {
                    legal = true;
                    // Label = what actually covers the piece, independent of the window
                    // (acceptance above is unchanged). Precedence:
                    // exchange_match > request_return > crp_return > customer_return_shopify > rto
                    // > customer_after_delivery.
                    //   exchange_match — a matched exchange on this order.
                    //   request_return — attributed to an open return-request item (4d-1).
                    //   crp_return     — a return leg, non-terminal or awaiting intake
                    //                    (hasReturnLegAwaitingIntake covers both).
                    //   customer_return_shopify — a Shopify-native return expects it (S4).
                    //   customer_after_delivery — in window, none of the above.
                    String returnKind = shipmentLinkService.hasMatchedExchange(orderId, tenantId) ? "exchange_match"
                        : attribution != null ? "request_return"
                        : crpAwaitingIntake ? "crp_return"
                        : shopifyReturn ? "customer_return_shopify"
                        : genericReturn ? "rto"
                        : "customer_after_delivery";
                    String requestMeta = attribution == null ? ""
                        : ",\"request_id\":\"" + attribution.requestId() + "\",\"request_item_id\":\"" + attribution.itemId() + "\"";
                    if (attribution != null) outgoing = null;   // a genuine return of the replacement
                    String meta = "{\"return_kind\":\"" + returnKind + "\"," + metaSuffix + requestMeta
                        + (outgoing == null ? "" : "," + outgoing.metaFragment()) + "}";
                    ledger.transition(pieceId, PieceStatus.DELIVERED, PieceStatus.RETURN_PENDING_INSPECTION,
                        "return_received", actorUserId, new TransitionContext(orderId, shipmentId, locationId, orderId, meta));
                    if (attribution != null) {
                        requests.markArrived(tenantId, attribution, pieceId, actorUserId, sessionId);
                    } else {
                        // Accepted by today's rules but part of no request item (e.g. a different
                        // variant): noted on the order's open requests, never bound to them.
                        requests.noteUnexpected(tenantId, orderId, pieceId, variantId, actorUserId, sessionId);
                    }
                } else {
                    // Outside the customer return window and no active return leg / matched
                    // exchange / return leg awaiting intake / open request item covers it:
                    // ours, but no longer return-eligible. Illegal-state
                    // fork — no transition, mismatch-only.
                    legal = false; unexpected = true;
                    log.warn("Illegal-state return scan (delivered, out of window): piece={} session={}", pieceId, sessionId);
                }
            }
            case RETURN_PENDING_INSPECTION -> {
                // Adopt: Bosta state-46 (or a prior session) already put this piece here.
                // No status transition — sibling-append only, carrying this session's id.
                legal = true;
                String meta = "{" + metaSuffix + "}";
                ledger.recordReturnReceived(pieceId, locationId, actorUserId, orderId, shipmentId, meta);
            }
            default -> {
                // Ours, but in a status with no return-eligible transition (available,
                // reserved, packed, damaged, lost, destroyed, out_on_transfer, sold).
                // No ledger write at all — restock()/markDamaged() will independently
                // reject this piece with 409 since it never reaches return_pending_inspection.
                legal = false; unexpected = true;
                log.warn("Illegal-state return scan (status={}): piece={} session={}", current.db, pieceId, sessionId);
            }
        }

        if (legal && locationId != null) {
            jdbc.update("UPDATE pieces SET current_location_id = ? WHERE id = ?", locationId, pieceId);
        }

        UUID itemId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO return_session_items (id, tenant_id, session_id, piece_id, scanned_by, scan_source, unexpected, " +
            "    request_item_id) " +
            "VALUES (?, ?, ?, ?, ?, 'barcode', ?, ?)",
            itemId, tenantId, sessionId, pieceId, actorUserId, unexpected,
            attribution == null ? null : attribution.itemId());
        if (attribution != null) requests.reevaluate(tenantId, attribution.requestId(), actorUserId);
        // S5 (D2): the replacement was delivered and its piece came back — the customer didn't get it. The request
        // records it (drawer note); the alert exchange_replacement_returned reads the piece event.
        if (legal && outgoing != null && outgoing.delivered() && outgoing.requestId() != null) {
            requests.outgoingPieceReturned(tenantId, outgoing.requestId(), pieceId, actorUserId, sessionId);
        }
        // S4: which Shopify return line this piece satisfies (oldest open line of its order + variant). A Traced
        // request that took the scan first is recorded with it — the Shopify line is covered by that scan.
        if (legal) {
            ShopifyReturnIntake.link(jdbc, tenantId, pieceId, orderId, pieceVariantId, sessionId, itemId,
                attribution == null ? null : attribution.itemId(), actorUserId);
        }

        return itemRow(itemId, tenantId);
    }

    /** D3 — the order's NEWEST forward leg is dead (deleted in Bosta, or cancelled / terminated) and NO forward leg of
     *  the order ever moved (OrderLineFreeze.legMovedSql). A live 'created' waybill, or no forward leg at all, is false. */
    private boolean waybillDiedBeforeItMoved(UUID orderId, UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM shipments s WHERE s.order_id = ? AND s.tenant_id = ? " +
            "    AND " + OrderLineFreeze.newestForwardLegSql("s") +
            "    AND (s.provider_deleted_at IS NOT NULL OR s.internal_state IN ('cancelled', 'terminated'))) " +
            "AND NOT EXISTS (SELECT 1 FROM shipments s WHERE s.order_id = ? AND s.tenant_id = ? AND s.shipment_leg = 'forward' " +
            "    AND " + OrderLineFreeze.legMovedSql("s") + ")",
            Boolean.class, orderId, tenantId, orderId, tenantId));
    }

    /**
     * D3 — a piece of a parcel taken apart before the courier had it, scanned in Scan returns: back to 'available'
     * through the ledger's existing unwind edges (packed:available / awaiting_pickup:available), event 'unpacked'
     * (metadata via return_scan + the session), its live allocation released, put at the session's location. When it
     * was the order's last held piece the order goes back to Pick &amp; Pack under D2's rule (OrderReopen) — demand
     * intact. No return_session_items row (not a return); the feedback strip reads the event ("Back on shelf — order X
     * needs repacking"). No Shopify write — packing never changed Shopify.
     */
    private Map<String, Object> unpackByScan(UUID sessionId, UUID tenantId, String pieceId, PieceStatus current, UUID orderId,
                                             UUID locationId, UUID actorUserId, boolean viaPhone) {
        String meta = "{\"via\":\"return_scan\",\"scope\":\"piece\",\"session_id\":\"" + sessionId + "\""
            + (viaPhone ? ",\"scan\":\"phone\"" : "") + "}";
        ledger.transition(pieceId, current, PieceStatus.AVAILABLE, "unpacked", actorUserId,
            new TransitionContext(orderId, null, locationId, null, meta));
        jdbc.update("UPDATE allocations SET status = 'released' WHERE piece_id = ? AND tenant_id = ? AND status IN ('active', 'packed')",
            pieceId, tenantId);
        if (locationId != null) jdbc.update("UPDATE pieces SET current_location_id = ? WHERE id = ?", locationId, pieceId);
        boolean reopened = OrderReopen.reopen(jdbc, tenantId, orderId, actorUserId, "return_scan_unpack", null);
        String number = jdbc.queryForObject("SELECT number FROM warehouse_orders WHERE id = ? AND tenant_id = ?",
            String.class, orderId, tenantId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scanType", "unpacked");
        result.put("pieceId", pieceId);
        result.put("orderId", orderId);
        result.put("orderNumber", number);
        result.put("orderReopened", reopened);
        return result;
    }

    private Map<String, Object> scanAwb(UUID sessionId, UUID tenantId, String trackingNumber, boolean viaPhone) {
        // Issue 1 (V154): via_phone remembers that this parcel's AWB was a verified phone scan in this
        // session (PhoneScanSource) — its untracked unit marks carry the phone marker. Sticky: a later
        // hardware re-scan never clears it.
        jdbc.update(
            "INSERT INTO return_session_shipments (id, tenant_id, session_id, awb, via_phone) VALUES (?, ?, ?, ?, ?) " +
            "ON CONFLICT (session_id, awb) DO UPDATE SET via_phone = return_session_shipments.via_phone OR EXCLUDED.via_phone",
            UUID.randomUUID(), tenantId, sessionId, trackingNumber, viaPhone);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scanType", "awb");
        result.put("awb", trackingNumber);
        result.put("expectedPieces", fetchExpectedPieces(sessionId, tenantId));
        // Courier (CRP) return label: add Bosta's own parcel description so the worker knows
        // which of the order's pieces are actually in this parcel. Forward AWBs unchanged.
        List<Map<String, Object>> crp = courierReturnInfo(
            "rss.session_id = ? AND rss.tenant_id = ? AND rss.awb = ?", sessionId, tenantId, trackingNumber);
        if (!crp.isEmpty()) {
            result.put("itemsCount",    crp.get(0).get("itemsCount"));
            result.put("description",   crp.get(0).get("description"));
            result.put("descriptionAr", crp.get(0).get("descriptionAr"));
        } else {
            // 2026-11-12: an exchange trip — Bosta's note of the item coming BACK (keys only on such an AWB).
            List<Map<String, Object>> x = jdbc.queryForList(
                "SELECT (s.raw #>> '{returnSpecs,packageDetails,itemsCount}')::int AS \"itemsCount\", " +
                "       COALESCE(s.raw #>> '{returnSpecs,packageDetails,description}', xt.inbound_description) AS \"description\", " +
                "       COALESCE(s.raw #>> '{returnSpecs,packageDetails,descriptionAr}', xt.inbound_description_ar) AS \"descriptionAr\" " +
                "FROM shipments s JOIN exchanges xt ON xt.tenant_id = s.tenant_id AND xt.tracking_number = s.tracking_number " +
                "WHERE s.tenant_id = ? AND s.tracking_number = ? AND " + ExchangeInbound.tripSql("s"),
                tenantId, trackingNumber);
            if (!x.isEmpty()) {
                result.put("itemsCount",    x.get(0).get("itemsCount"));
                result.put("description",   x.get(0).get("description"));
                result.put("descriptionAr", x.get(0).get("descriptionAr"));
            }
        }
        return result;
    }

    /**
     * Bosta's returnSpecs.packageDetails for return-leg (CRP) AWBs scanned into a session.
     * Forward-leg AWBs never match (shipment_leg='return' filter).
     */
    private List<Map<String, Object>> courierReturnInfo(String where, Object... args) {
        return jdbc.queryForList(
            "SELECT rss.awb, " +
            "       (s.raw #>> '{returnSpecs,packageDetails,itemsCount}')::int AS \"itemsCount\", " +
            "       s.raw #>> '{returnSpecs,packageDetails,description}'   AS \"description\", " +
            "       s.raw #>> '{returnSpecs,packageDetails,descriptionAr}' AS \"descriptionAr\" " +
            "FROM return_session_shipments rss " +
            "JOIN shipments s ON s.tracking_number = rss.awb AND s.tenant_id = rss.tenant_id " +
            "                AND s.shipment_leg = 'return' " +
            "WHERE " + where + " ORDER BY rss.awb",
            args);
    }

    // ── Disposition ───────────────────────────────────────────────────────────

    /**
     * returns-expected-back (approved 2026-10-19; reverses part of 14e4a8f): the endpoint's entry.
     * Owner, manager and worker may RESTOCK or mark DAMAGED any item, expected or unexpected — the actor recorded on
     * the item and the ledger events is the caller. MISMATCH stays owner / manager: anyone else gets
     * 403 NEEDS_MANAGER before anything is read or written. The unexpected flag and the
     * unexpected_return alert are untouched by who grades.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> disposition(UUID sessionId, String pieceId, String disposition,
                                           String reason, UUID locationId, UUID actorUserId, String actorRole) {
        return dispositionConfirmable(sessionId, pieceId, disposition, reason, locationId, actorUserId, actorRole, false);
    }

    /**
     * Defect replacement S5: a RESTOCK the worker confirmed ("Restock it anyway?") — needed for a damaged replacement or
     * a delivered exchange's outgoing piece (ReturnGradingHints). A separate entry, not a flag on
     * {@link #disposition}, so every callable disposition entry keeps exactly the role-taking shape
     * (ReturnsDispositionEntryGuardTest). Takes the caller's role too; restock has no role rule today.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> restockConfirmed(UUID sessionId, String pieceId, UUID locationId, UUID actorUserId,
                                                String actorRole) {
        return dispositionConfirmable(sessionId, pieceId, "restock", null, locationId, actorUserId, actorRole, true);
    }

    /**
     * The checked entry's body. Without {@code confirmed}, a restock that needs the worker's confirm (ReturnGradingHints)
     * answers 409 RESTOCK_CONFIRM_REQUIRED (details.reason) before anything is written. Every other disposition ignores it.
     */
    private Map<String, Object> dispositionConfirmable(UUID sessionId, String pieceId, String disposition,
                                                       String reason, UUID locationId, UUID actorUserId,
                                                       String actorRole, boolean confirmed) {
        if ("restock".equals(disposition) && !confirmed) {
            String needed = ReturnGradingHints.confirmRequired(jdbc, TenantContext.require(), sessionId, pieceId);
            if (needed != null) throw ReturnGradingHints.confirmException(needed);
        }
        if ("mismatch".equals(disposition)
                && !"owner".equalsIgnoreCase(actorRole) && !"manager".equalsIgnoreCase(actorRole)) {
            throw new ReturnSessionException(ReturnSessionException.Code.NEEDS_MANAGER,
                "This needs a manager or owner",
                "هذا الإجراء يحتاج إلى مدير أو مالك",
                HttpStatus.FORBIDDEN, Map.of());
        }
        return dispositionInternal(sessionId, pieceId, disposition, reason, locationId, actorUserId);
    }

    /**
     * The disposition itself, WITHOUT the role check — it skips the mismatch-needs-a-manager rule.
     * Private on purpose: only {@link #disposition(UUID, String, String, String, UUID, UUID, String)}
     * calls it, and it must never be called from a controller (ReturnsDispositionEntryGuardTest).
     * Runs inside the public method's transaction.
     */
    private Map<String, Object> dispositionInternal(UUID sessionId, String pieceId, String disposition,
                                                    String reason, UUID locationId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        // V247 (Q2): a manager settles a 'needs_review' item (left by close) as "Not the real piece" — the session
        // is closed by then. The public entry already required owner / manager for mismatch.
        if ("mismatch".equals(disposition)) {
            Map<String, Object> item = jdbc.query(
                "SELECT i.disposition FROM return_session_items i WHERE i.session_id = ? AND i.piece_id = ? " +
                "AND i.tenant_id = ? FOR UPDATE",
                rs -> rs.next() ? Map.<String, Object>of("disposition", rs.getString(1)) : null,
                sessionId, pieceId, tenantId);
            if (item != null && "needs_review".equals(item.get("disposition"))) {
                jdbc.update(
                    "UPDATE return_session_items SET disposition = 'mismatch', disposition_at = now(), disposition_by = ? " +
                    "WHERE session_id = ? AND piece_id = ? AND tenant_id = ? AND disposition = 'needs_review'",
                    actorUserId, sessionId, pieceId, tenantId);
                log.warn("Return mismatch (from needs review): piece={} session={}", pieceId, sessionId);
                return fetchItemByPiece(sessionId, pieceId, tenantId);
            }
        }
        requireOpen(sessionId, tenantId);

        if (!Set.of("restock", "damaged", "mismatch").contains(disposition)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "disposition must be one of restock, damaged, mismatch");
        }

        Map<String, Object> item = fetchItemByPiece(sessionId, pieceId, tenantId);
        if (!"pending".equals(item.get("disposition"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Item already dispositioned as " + item.get("disposition"));
        }

        switch (disposition) {
            // restock()/markDamaged() are the existing return_pending_inspection guard —
            // this is what makes "illegal-state item rejects restock/damage" free: those
            // pieces never reached return_pending_inspection, so these throw 409 unchanged.
            case "restock"  -> returnService.restock(pieceId, locationId, actorUserId);
            case "damaged"  -> returnService.markDamaged(pieceId, reason, actorUserId); // 400 inside if reason blank
            case "mismatch" -> log.warn("Return mismatch: piece={} session={}", pieceId, sessionId);
            // No ledger transition for mismatch — piece stays at return_pending_inspection.
            // No revert, no cancel event (change B) — a dedicated mismatch-resolution
            // action is a tracked future item, not this pass.
        }

        String stored = "restock".equals(disposition) ? "restocked" : disposition;
        jdbc.update(
            "UPDATE return_session_items SET disposition = ?, disposition_at = now(), disposition_by = ?, damage_reason = ? " +
            "WHERE session_id = ? AND piece_id = ? AND tenant_id = ?",
            stored, actorUserId, "damaged".equals(disposition) ? reason : null, sessionId, pieceId, tenantId);

        // Step 4d-1: a FINAL disposition (restocked / damaged — never mismatch) of a scan
        // attributed to a return-request item finishes that item and releases its piece now.
        if (!"mismatch".equals(stored)) {
            UUID requestItemId = jdbc.query(
                "SELECT request_item_id FROM return_session_items WHERE session_id = ? AND piece_id = ? AND tenant_id = ?",
                rs -> rs.next() ? rs.getObject("request_item_id", UUID.class) : null,
                sessionId, pieceId, tenantId);
            requests.onFinalDisposition(tenantId, requestItemId, stored, actorUserId);
            if (requestItemId != null && shopifyReturnSync != null) {
                UUID requestId = jdbc.query("SELECT request_id FROM return_request_items WHERE id = ? AND tenant_id = ?",
                    rs -> rs.next() ? rs.getObject(1, UUID.class) : null, requestItemId, tenantId);
                shopifyReturnSync.nudge(tenantId, requestId);
            }
        }

        return fetchItemByPiece(sessionId, pieceId, tenantId);
    }

    // ── Reprint ───────────────────────────────────────────────────────────────

    /**
     * Reprint is allowed in ANY piece status (change per FR-24 §3 — widens the old
     * ReturnSessionController.validateAndRecordReprint() gate, which only allowed
     * return_pending_inspection/damaged; that old gated endpoint is untouched — this is
     * a separate surface, per the transfers-spec precedent of not widening it). Reads
     * the stored barcode; never mints one. Non-status sibling-append via
     * InventoryLedger.recordLabelReprinted() (4th write path, unchanged).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> recordReprint(UUID sessionId, String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);

        Map<String, Object> piece = jdbc.query(
            "SELECT p.id, p.barcode, p.current_order_id AS order_id, p.current_location_id AS location_id, " +
            "       s.id AS shipment_id " +
            "FROM pieces p " +
            "LEFT JOIN orders o    ON o.id = p.current_order_id AND o.tenant_id = ? " +
            "LEFT JOIN shipments s ON s.order_id = o.id AND s.tenant_id = ? AND s.shipment_leg = 'forward' " +
            "WHERE p.id = ? AND p.tenant_id = ?",
            rs -> {
                if (!rs.next()) return null;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id",         rs.getString("id"));
                m.put("barcode",    rs.getString("barcode"));
                m.put("orderId",    rs.getObject("order_id",    UUID.class));
                m.put("locationId", rs.getObject("location_id", UUID.class));
                m.put("shipmentId", rs.getObject("shipment_id", UUID.class));
                return m;
            },
            tenantId, tenantId, pieceId, tenantId);

        if (piece == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found: " + pieceId);
        }
        // An untagged piece has no label to print — refused before any event.
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);

        ledger.recordLabelReprinted(pieceId, actorUserId,
            (UUID) piece.get("locationId"), (UUID) piece.get("orderId"), (UUID) piece.get("shipmentId"));

        return Map.of("pieceId", pieceId, "barcode", piece.get("barcode"));
    }

    /** Renders the reprinted label (the caller's PDF); may fail — then nothing is recorded. */
    @FunctionalInterface
    public interface LabelPdf { byte[] render() throws java.io.IOException; }

    /**
     * The intake "Reprint label" (flexible labeling slice 5 fix): renders the PDF FIRST and only then records
     * label_reprinted through {@link #recordReprint} (which validates the session and the piece) — one transaction,
     * so a print that fails, or a refusal, never leaves a reprint event. Prints the piece's own code — for a piece
     * labeled at packing, the code bound to it then.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public byte[] reprintLabel(UUID sessionId, String pieceId, UUID actorUserId, LabelPdf pdf) throws java.io.IOException {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        byte[] bytes = pdf.render();
        recordReprint(sessionId, pieceId, actorUserId);
        return bytes;
    }

    /**
     * The old gated reprint's endpoint (GET /returns/pieces/{id}/label), render-first (flexible labeling slice 5 fix,
     * 2026-10-25): renders the PDF, then {@link #validateAndRecordReprint} — the gate itself, unchanged — validates
     * and records label_reprinted, in one transaction. A print that fails, or a piece the gate refuses, leaves no
     * event (it used to record first, in a separate call).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public byte[] reprintGated(String pieceId, UUID actorUserId, LabelPdf pdf) throws java.io.IOException {
        byte[] bytes = pdf.render();
        validateAndRecordReprint(pieceId, actorUserId);
        return bytes;
    }

    /**
     * PRE-EXISTING, UNTOUCHED (FR-12 change 3) — the old single-piece gated reprint path.
     * Kept exactly as it was: only return_pending_inspection/damaged pieces qualify.
     * recordReprint() above is a deliberately separate, unrestricted surface for the new
     * session model — this one is not widened to match it, per the transfers-spec
     * precedent of never widening this specific gate (TransferService.
     * reprintOutstandingLabels() built its own method rather than reuse/widen this one).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> validateAndRecordReprint(String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        Map<String, Object> piece = fetchPieceContextForOldReprintGate(pieceId, tenantId);
        PieceStatus current = PieceStatus.fromDb((String) piece.get("status"));

        if (current != PieceStatus.RETURN_PENDING_INSPECTION && current != PieceStatus.DAMAGED) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Label reprint in the returns flow is only available for pieces in " +
                "return_pending_inspection or damaged status (current: " + current.db + ")");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);   // before the event (PDF is a separate call)

        ledger.recordLabelReprinted(pieceId, actorUserId,
                (UUID) piece.get("locationId"), (UUID) piece.get("orderId"), (UUID) piece.get("shipmentId"));

        return Map.of("pieceId", pieceId, "barcode", piece.get("barcode"));
    }

    private Map<String, Object> fetchPieceContextForOldReprintGate(String pieceId, UUID tenantId) {
        Map<String, Object> row = jdbc.query(
            "SELECT p.id, p.barcode, p.status::text AS status, " +
            "       p.current_order_id AS order_id, " +
            "       p.current_location_id AS location_id, " +
            "       s.id AS shipment_id " +
            "FROM pieces p " +
            "LEFT JOIN orders o    ON o.id = p.current_order_id AND o.tenant_id = ? " +
            "LEFT JOIN shipments s ON s.order_id = o.id AND s.tenant_id = ? AND s.shipment_leg = 'forward' " +
            "WHERE p.id = ? AND p.tenant_id = ?",
            rs -> {
                if (!rs.next()) return null;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id",         rs.getString("id"));
                m.put("barcode",    rs.getString("barcode"));
                m.put("status",     rs.getString("status"));
                m.put("orderId",    rs.getObject("order_id",    UUID.class));
                m.put("locationId", rs.getObject("location_id", UUID.class));
                m.put("shipmentId", rs.getObject("shipment_id", UUID.class));
                return m;
            },
            tenantId, tenantId, pieceId, tenantId);

        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found: " + pieceId);
        }
        return row;
    }

    // ── Close ─────────────────────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> close(UUID sessionId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);

        List<Map<String, Object>> pending = jdbc.queryForList(
            "SELECT i.piece_id AS \"pieceId\", p.barcode, pr.title AS \"productTitle\" " +
            "FROM return_session_items i " +
            "JOIN pieces p    ON p.id = i.piece_id " +
            "JOIN variants v  ON v.id = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE i.session_id = ? AND i.tenant_id = ? AND " + BLOCKS_CLOSE_SQL + " " +
            "ORDER BY i.scanned_at ASC",
            sessionId, tenantId);

        if (!pending.isEmpty()) {
            throw new ReturnSessionException(ReturnSessionException.Code.SESSION_CLOSE_BLOCKED,
                pending.size() + " piece(s) still need a disposition before this session can close",
                "يوجد " + pending.size() + " قطعة بحاجة إلى قرار قبل إمكانية إغلاق الجلسة",
                HttpStatus.CONFLICT,
                Map.of("blockingItems", pending));
        }

        // V247 (Q2): every other still-pending item (an illegal-state scan — the piece isn't at
        // return_pending_inspection) goes to a manager: 'needs_review', one return_needs_review alert each.
        // Nothing moves (no piece event, no stock, no Shopify).
        jdbc.update(
            "UPDATE return_session_items i SET disposition = 'needs_review', disposition_at = now(), disposition_by = ? " +
            "FROM pieces p WHERE p.id = i.piece_id AND p.tenant_id = i.tenant_id " +
            "  AND i.session_id = ? AND i.tenant_id = ? AND i.disposition = 'pending' AND NOT " + BLOCKS_CLOSE_SQL,
            actorUserId, sessionId, tenantId);

        Map<String, Object> counts = jdbc.query(
            "SELECT " +
            "  COUNT(*)                                          AS piece_count, " +
            "  COUNT(*) FILTER (WHERE disposition = 'restocked') AS restocked_count, " +
            "  COUNT(*) FILTER (WHERE disposition = 'damaged')   AS damaged_count, " +
            "  COUNT(*) FILTER (WHERE disposition = 'mismatch')  AS mismatch_count, " +
            "  COUNT(*) FILTER (WHERE disposition = 'linked')    AS linked_count, " +
            "  COUNT(*) FILTER (WHERE disposition = 'needs_review') AS needs_review_count " +
            "FROM return_session_items WHERE session_id = ? AND tenant_id = ?",
            rs -> {
                rs.next();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pieceCount",      rs.getInt("piece_count"));
                m.put("restockedCount",  rs.getInt("restocked_count"));
                m.put("damagedCount",    rs.getInt("damaged_count"));
                m.put("mismatchCount",   rs.getInt("mismatch_count"));
                // V247: present only when there are any (the close response's existing keys are unchanged).
                if (rs.getInt("linked_count") > 0)       m.put("linkedCount", rs.getInt("linked_count"));
                if (rs.getInt("needs_review_count") > 0) m.put("needsReviewCount", rs.getInt("needs_review_count"));
                return m;
            },
            sessionId, tenantId);

        Integer shipmentCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_session_shipments WHERE session_id = ? AND tenant_id = ?",
            Integer.class, sessionId, tenantId);

        jdbc.update(
            "UPDATE return_sessions SET status = 'closed', closed_by = ?, closed_at = now() " +
            "WHERE id = ? AND tenant_id = ?",
            actorUserId, sessionId, tenantId);

        // Scan-as-truth intake completion (close only — abandon never gets here): a return
        // leg is intake-complete when it has scan evidence FROM THIS SESSION under the
        // canonical ShipmentLinkService.returnLegScanEvidenceSql (Step 4c-1): its own AWB was
        // scanned here, or it is its order's only unstamped return leg and a piece of the
        // order was legally scanned here. Either way the evidence needs a return_received
        // event of this session, so illegal-state (mismatch) scans, which write no event,
        // never complete a leg. Several legs of one order and no AWB → none is stamped
        // (never guess). The single-statement UPDATE evaluates "only unstamped leg" against
        // the pre-close state, so stamping one leg here can't make another eligible.
        // Step 5 (V101): also record HOW and BY WHOM — outcome 'scanned', the closing user
        // (NULL when ReturnSessionAutoCloseJob closes it = system), and this session.
        jdbc.update(
            "UPDATE shipments s SET return_intake_completed_at = now(), " +
            "    return_intake_outcome = 'scanned', return_intake_by = ?, return_intake_session_id = cs.session_id " +
            "FROM (SELECT ?::uuid AS session_id) cs " +
            "WHERE s.tenant_id = ? AND s.shipment_leg = 'return' " +
            "  AND s.return_intake_completed_at IS NULL " +
            "  AND " + ShipmentLinkService.returnLegScanEvidenceSql("cs.session_id"),
            actorUserId, sessionId, tenantId);
        // G4a: a generic return leg has no courier status — once its intake is stamped it is 'returned'
        // (generic return legs only; a Bosta leg is never touched).
        genericLegs.markIntakeCompleteReturnLegsReturned(tenantId);

        Map<String, Object> result = new LinkedHashMap<>(counts);
        result.put("sessionId", sessionId.toString());
        result.put("shipmentCount", shipmentCount);
        result.put("closedAt", Instant.now(clock).toString());
        return result;
    }

    // ── Mark a courier-return parcel received (untracked order) ────────────────

    /**
     * Step 5: a courier-return (CRP) parcel whose order Traced never tracked has no Traced
     * labels to scan, so its intake can never complete through a piece scan. A worker opens
     * the parcel, checks it against Bosta's note, and marks it received here. NO piece is
     * created or moved and NO Shopify write happens — the return_to_receive exception asks a
     * manager to add the item in their next Receiving session.
     *
     * Allowed only when: the session is open; the shipment is a return leg of this tenant;
     * its AWB was scanned in THIS session; its intake is not already complete; and the order
     * is untracked (ShipmentLinkService.orderUntrackedSql). Otherwise 409 with a specific
     * message; another tenant's shipment is a plain 404.
     */
    @Transactional
    public void markReceived(UUID sessionId, UUID shipmentId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        Map<String, Object> leg = requireScannedParcel(sessionId, shipmentId, tenantId);

        // Issue 1 (signed off 2026-10-08): a returned-to-sender forward leg too — no other forward leg.
        if (!"return".equals(leg.get("shipment_leg")) && !Boolean.TRUE.equals(leg.get("returned_to_sender"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only courier-return or returned-to-sender parcels can be marked received.");
        }
        if (leg.get("return_intake_completed_at") != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This parcel's intake is already complete.");
        }
        // Step 6a: a leg linked to a return request is received item by item (Arrived on its
        // untracked items, scans for its tracked pieces) — never as a whole parcel.
        String linkedReference = jdbc.queryForList(
            "SELECT reference FROM return_requests WHERE return_shipment_id = ? AND tenant_id = ?",
            String.class, shipmentId, tenantId).stream().findFirst().orElse(null);
        if (linkedReference != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This parcel belongs to return request " + linkedReference + " — mark its items Arrived instead.");
        }
        if (!shipmentLinkService.isOrderUntracked((UUID) leg.get("order_id"), tenantId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This order has tracked items — scan them instead.");
        }
        // Issue 1 (signed off): the whole-parcel mark is the fallback while no item is marked; once
        // one is, the parcel is handled item by item.
        if (untrackedUnits.hasLiveMark(tenantId, shipmentId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Items on this parcel are already marked — undo them to mark the whole parcel received.");
        }
        int updated = jdbc.update(
            "UPDATE shipments s SET return_intake_completed_at = now(), " +
            "    return_intake_outcome = 'received_untracked', return_intake_by = ?, " +
            "    return_intake_session_id = ? " +
            "WHERE s.id = ? AND s.tenant_id = ? " +
            "  AND (s.shipment_leg = 'return' OR " + ShipmentLinkService.returnedToSenderSql("s") + ") " +
            "  AND s.return_intake_completed_at IS NULL",
            actorUserId, sessionId, shipmentId, tenantId);
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This parcel's intake is already complete.");
        }
    }

    /**
     * Reverses {@link #markReceived} — only while the SAME session is still open, and only
     * for an intake this session recorded as 'received_untracked'. Clears all four fields,
     * so the parcel is back in "waiting to be scanned" and the exception disappears.
     */
    @Transactional
    public void undoMarkReceived(UUID sessionId, UUID shipmentId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        requireScannedParcel(sessionId, shipmentId, tenantId);
        int updated = jdbc.update(
            "UPDATE shipments s SET return_intake_completed_at = NULL, return_intake_outcome = NULL, " +
            "    return_intake_by = NULL, return_intake_session_id = NULL " +
            "WHERE s.id = ? AND s.tenant_id = ? " +
            "  AND (s.shipment_leg = 'return' OR " + ShipmentLinkService.returnedToSenderSql("s") + ") " +
            "  AND s.return_intake_outcome = 'received_untracked' AND s.return_intake_session_id = ?",
            shipmentId, tenantId, sessionId);
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only a parcel marked received in this session can be undone.");
        }
    }

    // ── Issue 1 (V154): untracked order lines on a parcel — one row per unit ─────

    /**
     * POST /returns/sessions/{sessionId}/parcels/{shipmentId}/units/arrived {orderItemId, unitNo,
     * condition}: one unit of an untracked order line came back in this parcel. Session open, the
     * parcel's AWB scanned here (else 409); another tenant's shipment is a 404. The parcel becomes
     * handled (UntrackedParcelUnits.mark). No piece, no stock, no Shopify.
     */
    @Transactional
    public void unitArrived(UUID sessionId, UUID shipmentId, UUID orderItemId, int unitNo, String condition,
                            UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        Map<String, Object> leg = requireScannedParcel(sessionId, shipmentId, tenantId);
        untrackedUnits.mark(tenantId, sessionId, leg, orderItemId, unitNo, condition, actorUserId);
    }

    /** POST …/units/arrived/undo {orderItemId, unitNo} — only a mark made in this (open) session. */
    @Transactional
    public void undoUnitArrived(UUID sessionId, UUID shipmentId, UUID orderItemId, int unitNo, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        requireScannedParcel(sessionId, shipmentId, tenantId);
        untrackedUnits.undo(tenantId, sessionId, shipmentId, orderItemId, unitNo, actorUserId);
    }

    // ── V247: "this label is that unit" — link an unexpected piece to an untracked unit ─────

    /**
     * POST /returns/sessions/{sessionId}/items/{pieceId}/link-unit {shipmentId, orderItemId, unitNo, condition}: the
     * scanned piece IS this unit of an untracked line on a parcel scanned in this session (same variant — Q1). Allowed
     * on a 'pending' item while the session is open (any session user), on a 'needs_review' item (owner / manager,
     * the session may be closed), or on a 'mismatch' item of a CLOSED session (owner / manager — link from a closed
     * session, 2026-11-28; no undo there). Guards: {@link UntrackedUnitLinks#refusal} (available, at the main warehouse, no live
     * allocation; lost refused — Q4), the unit is a candidate ({@link UntrackedUnitLinks#candidates}), not linked yet,
     * not received. A double tap on the same unit returns the same link.
     *
     * Writes: the unit's intake (when it wasn't marked Arrived yet — then {@code condition} is required, and it becomes
     * the link's), the link row, the piece event 'return_unit_linked' (InventoryLedger), for a damaged unit the
     * available → damaged move through PieceAdjustService (its own Shopify damage move), and the item → 'linked'.
     * The unit's Return To Receive closes (ShipmentLinkService.UNIT_TO_RECEIVE_OPEN_SQL). The order line is NOT marked
     * tracked (Q5). No Shopify +1 (Q3) — {@code shopifyMayBeLow} only says Shopify may be 1 low at Main.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> linkUnit(UUID sessionId, String pieceId, UUID shipmentId, UUID orderItemId, int unitNo,
                                        String condition, UUID actorUserId, String actorRole) {
        UUID tenantId = TenantContext.require();
        List<String> st = jdbc.queryForList("SELECT status FROM return_sessions WHERE id = ? AND tenant_id = ?",
            String.class, sessionId, tenantId);
        if (st.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Return session not found");
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT id, disposition FROM return_session_items WHERE session_id = ? AND piece_id = ? AND tenant_id = ? " +
            "FOR UPDATE", sessionId, pieceId, tenantId);
        if (items.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Item not found in this session");
        UUID itemId = (UUID) items.get(0).get("id");
        String disposition = (String) items.get(0).get("disposition");
        boolean manager = "owner".equalsIgnoreCase(actorRole) || "manager".equalsIgnoreCase(actorRole);

        if ("linked".equals(disposition)) {
            // Double tap: the same unit again is the same link; another unit is a 409.
            Map<String, Object> live = liveLinkForItem(tenantId, itemId);
            if (live != null && shipmentId.equals(live.get("shipment_id")) && orderItemId.equals(live.get("order_item_id"))
                    && unitNo == ((Number) live.get("unit_no")).intValue()) {
                return linkResult(tenantId, sessionId, pieceId);
            }
            throw UntrackedUnitLinks.refused(new UntrackedUnitLinks.Refusal("item_already_linked",
                "This label is already linked to another item — undo that link first.",
                "هذا الملصق مربوط بعنصر آخر — ألغِ هذا الربط أولًا."));
        }
        if ("needs_review".equals(disposition)) {
            if (!manager) {
                throw new ReturnSessionException(ReturnSessionException.Code.NEEDS_MANAGER,
                    "This needs a manager or owner", "هذا الإجراء يحتاج إلى مدير أو مالك",
                    HttpStatus.FORBIDDEN, Map.of());
            }
        } else if ("mismatch".equals(disposition)) {
            // Link from a closed session (2026-11-28): a manager says a label marked "Not the real piece" IS the
            // untracked unit after all — owner / manager, a CLOSED session only (no undo there in v1). The row
            // becomes 'linked', so its return_mismatch alert clears; the unit's Return To Receive closes by its rule.
            if (!manager) {
                throw new ReturnSessionException(ReturnSessionException.Code.NEEDS_MANAGER,
                    "This needs a manager or owner", "هذا الإجراء يحتاج إلى مدير أو مالك",
                    HttpStatus.FORBIDDEN, Map.of());
            }
            if (!"closed".equals(st.get(0))) {
                throw UntrackedUnitLinks.refused(new UntrackedUnitLinks.Refusal("mismatch_session_not_closed",
                    "A label marked not the real piece can be linked only once its session is closed.",
                    "يمكن ربط ملصق مسجّل «ليست القطعة الصحيحة» فقط بعد إغلاق جلسته."));
            }
        } else if ("pending".equals(disposition)) {
            if (!"open".equals(st.get(0))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Return session is not open");
            }
        } else {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Item already dispositioned as " + disposition);
        }

        UntrackedUnitLinks.Piece piece = unitLinks.piece(tenantId, pieceId);
        if (piece == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        UntrackedUnitLinks.Refusal why = UntrackedUnitLinks.refusal(piece);
        if (why != null) throw UntrackedUnitLinks.refused(why);

        Map<String, Object> unit = unitLinks.candidates(tenantId, sessionId, piece).stream()
            .filter(c -> shipmentId.toString().equals(c.get("shipmentId")) && orderItemId.toString().equals(c.get("orderItemId"))
                && unitNo == ((Number) c.get("unitNo")).intValue())
            .findFirst()
            .orElseThrow(() -> UntrackedUnitLinks.refused(new UntrackedUnitLinks.Refusal("unit_not_linkable",
                "This label can only be linked to an untracked item of the same product and size, on a parcel scanned " +
                "in this session, that isn't linked or received yet.",
                "يمكن ربط هذا الملصق فقط بعنصر غير متتبَّع من نفس المنتج والمقاس، في طرد ممسوح في هذه الجلسة، " +
                "ولم يُربط أو يُستلم بعد.")));

        boolean createdIntake = false;
        String intake = (String) unit.get("intakeId");
        if (intake == null) {
            if (!"sellable".equals(condition) && !"damaged".equals(condition)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "condition must be sellable or damaged");
            }
            Map<String, Object> leg = requireScannedParcel(sessionId, shipmentId, tenantId);
            untrackedUnits.mark(tenantId, sessionId, leg, orderItemId, unitNo, condition, actorUserId);
            intake = jdbc.queryForObject(
                "SELECT id::text FROM untracked_unit_intakes WHERE tenant_id = ? AND shipment_id = ? AND order_item_id = ? " +
                "AND unit_no = ? AND undone_at IS NULL", String.class, tenantId, shipmentId, orderItemId, unitNo);
            createdIntake = true;
        } else {
            String marked = (String) unit.get("condition");
            if (condition != null && !condition.equals(marked)) {
                throw UntrackedUnitLinks.refused(new UntrackedUnitLinks.Refusal("unit_marked_other_condition",
                    "This item is already marked " + marked + " — undo that first to link it as " + condition + ".",
                    "هذا العنصر مسجّل بالفعل بحالة مختلفة — ألغِ ذلك أولًا لربطه بالحالة الجديدة."));
            }
            condition = marked;
        }

        boolean mayBeLow = unitLinks.shopifyMayBeLow(tenantId, orderItemId);
        int inserted = jdbc.update(
            "INSERT INTO untracked_unit_piece_links (tenant_id, session_id, session_item_id, intake_id, piece_id, condition, " +
            "    created_intake, shopify_may_be_low, actor_user_id) VALUES (?, ?, ?, ?::uuid, ?, ?, ?, ?, ?) " +
            "ON CONFLICT DO NOTHING",
            tenantId, sessionId, itemId, intake, pieceId, condition, createdIntake, mayBeLow, actorUserId);
        if (inserted == 0) {
            throw UntrackedUnitLinks.refused(new UntrackedUnitLinks.Refusal("already_linked",
                "This item or this label was just linked — refresh to see it.",
                "تم ربط هذا العنصر أو هذا الملصق للتو — حدّث الصفحة لرؤيته."));
        }

        UUID unitOrder = jdbc.queryForObject("SELECT order_id FROM order_items WHERE id = ? AND tenant_id = ?",
            UUID.class, orderItemId, tenantId);
        ledger.recordReturnUnitLink(pieceId, true, actorUserId, piece.locationId(), unitOrder, shipmentId,
            linkMetadata(sessionId, intake, orderItemId, unitNo, condition));
        if ("damaged".equals(condition)) {
            // The one available → damaged path (Lookup's): its ledger transition + the FR-17 trigger-3 damage move.
            pieceAdjust.adjustPiece(pieceId, "damaged", "other",
                "Came back damaged — linked to a returned untracked item in Scan returns", actorUserId);
        }
        jdbc.update(
            "UPDATE return_session_items SET disposition = 'linked', disposition_at = now(), disposition_by = ? " +
            "WHERE id = ? AND tenant_id = ?", actorUserId, itemId, tenantId);
        log.info("Return unit linked: piece={} session={} intake={} condition={}", pieceId, sessionId, intake, condition);
        return linkResult(tenantId, sessionId, pieceId);
    }

    /**
     * POST …/items/{pieceId}/link-unit/undo: while the session is open, a SELLABLE link (a damaged one moved the piece
     * — Lookup's Back to good is the way back). The link is undone, the intake too when the link created it, the item
     * is pending again (and the unit's Return To Receive is back), event 'return_unit_unlinked'.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> undoLinkUnit(UUID sessionId, String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT id, disposition FROM return_session_items WHERE session_id = ? AND piece_id = ? AND tenant_id = ? " +
            "FOR UPDATE", sessionId, pieceId, tenantId);
        if (items.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Item not found in this session");
        UUID itemId = (UUID) items.get(0).get("id");
        Map<String, Object> link = "linked".equals(items.get(0).get("disposition")) ? liveLinkForItem(tenantId, itemId) : null;
        if (link == null || !sessionId.equals(link.get("session_id"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a link made in this session can be undone.");
        }
        if (!"sellable".equals(link.get("condition"))) {
            throw UntrackedUnitLinks.refused(new UntrackedUnitLinks.Refusal("damaged_link",
                "A damaged link can't be undone here — the piece is damaged now. Use Back to good in Lookup if it was a mistake.",
                "لا يمكن إلغاء ربط تالف هنا — القطعة تالفة الآن. استخدم «إرجاع إلى سليم» في البحث إذا كان خطأ."));
        }
        jdbc.update("UPDATE untracked_unit_piece_links SET undone_at = now(), undone_by = ? " +
            "WHERE id = ? AND tenant_id = ? AND undone_at IS NULL", actorUserId, link.get("id"), tenantId);
        UUID shipmentId = (UUID) link.get("shipment_id");
        UUID orderItemId = (UUID) link.get("order_item_id");
        int unitNo = ((Number) link.get("unit_no")).intValue();
        if (Boolean.TRUE.equals(link.get("created_intake"))) {
            untrackedUnits.undo(tenantId, sessionId, shipmentId, orderItemId, unitNo, actorUserId);
        }
        jdbc.update(
            "UPDATE return_session_items SET disposition = 'pending', disposition_at = NULL, disposition_by = NULL " +
            "WHERE id = ? AND tenant_id = ? AND disposition = 'linked'", itemId, tenantId);
        UUID unitOrder = jdbc.queryForObject("SELECT order_id FROM order_items WHERE id = ? AND tenant_id = ?",
            UUID.class, orderItemId, tenantId);
        UUID location = jdbc.queryForObject("SELECT current_location_id FROM pieces WHERE id = ? AND tenant_id = ?",
            UUID.class, pieceId, tenantId);
        ledger.recordReturnUnitLink(pieceId, false, actorUserId, location, unitOrder, shipmentId,
            linkMetadata(sessionId, link.get("intake_id").toString(), orderItemId, unitNo, "sellable"));
        return fetchItemByPiece(sessionId, pieceId, tenantId);
    }

    private Map<String, Object> liveLinkForItem(UUID tenantId, UUID itemId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT lk.id, lk.session_id, lk.intake_id, lk.condition, lk.created_intake, " +
            "       u.shipment_id, u.order_item_id, u.unit_no " +
            "FROM untracked_unit_piece_links lk JOIN untracked_unit_intakes u ON u.id = lk.intake_id AND u.tenant_id = lk.tenant_id " +
            "WHERE lk.tenant_id = ? AND lk.session_item_id = ? AND lk.undone_at IS NULL",
            tenantId, itemId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> linkResult(UUID tenantId, UUID sessionId, String pieceId) {
        Map<String, Object> result = new LinkedHashMap<>(fetchItemByPiece(sessionId, pieceId, tenantId));
        unitLinks.sessionLinks(tenantId, sessionId).stream()
            .filter(l -> pieceId.equals(l.get("pieceId"))).findFirst()
            .ifPresent(l -> result.put("unitLink", l));
        return result;
    }

    private static String linkMetadata(UUID sessionId, String intakeId, UUID orderItemId, int unitNo, String condition) {
        return "{\"session_id\":\"" + sessionId + "\",\"intake_id\":\"" + intakeId + "\",\"order_item_id\":\"" +
               orderItemId + "\",\"unit_no\":" + unitNo + ",\"condition\":\"" + condition + "\"}";
    }

    // ── Step 6a: untracked request items — "Arrived" in a return session ─────────

    /**
     * POST /returns/sessions/{sessionId}/request-items/{itemId}/arrived {condition}: an untracked
     * request item arrived in this parcel. Only while the session is open AND the parcel's AWB was
     * scanned here — the request's linked courier-return leg, or for an exchange the Bosta
     * exchange AWB. The effect is ReturnRequestLifecycle.arrivedUntracked (the only writer).
     * Another tenant's item is a plain 404.
     */
    @Transactional
    public void requestItemArrived(UUID sessionId, UUID itemId, String condition, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        UUID requestId = requireItemParcelScanned(sessionId, itemId, tenantId);
        requests.arrivedUntracked(tenantId, requestId, itemId, condition, actorUserId, sessionId);
        if (shopifyReturnSync != null) shopifyReturnSync.nudge(tenantId, requestId);
    }

    /** POST /returns/sessions/{sessionId}/request-items/{itemId}/arrived/undo — same guards. */
    @Transactional
    public void undoRequestItemArrived(UUID sessionId, UUID itemId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpen(sessionId, tenantId);
        UUID requestId = requireItemParcelScanned(sessionId, itemId, tenantId);
        requests.undoArrivedUntracked(tenantId, requestId, itemId, actorUserId, sessionId);
        if (shopifyReturnSync != null) shopifyReturnSync.nudge(tenantId, requestId);
    }

    /** Shopify-native returns S5a: a graded / arrived request item is processed in Shopify (listed tenants only). */
    private com.traceability.portal.ShopifyReturnSyncScheduler shopifyReturnSync;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShopifyReturnSync(com.traceability.portal.ShopifyReturnSyncScheduler shopifyReturnSync) {
        this.shopifyReturnSync = shopifyReturnSync;
    }

    /** The item's request (404 when not this tenant's), provided its parcel AWB was scanned in this session (else 409). */
    private UUID requireItemParcelScanned(UUID sessionId, UUID itemId, UUID tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT ri.request_id, " +
            "       EXISTS (SELECT 1 FROM return_session_shipments rss " +
            "               WHERE rss.session_id = ? AND rss.tenant_id = ri.tenant_id " +
            "                 AND (rss.awb = (SELECT s.tracking_number FROM shipments s WHERE s.id = rr.return_shipment_id " +
            "                                 AND s.tenant_id = rr.tenant_id) " +
            "                  OR rss.awb = (SELECT e.tracking_number FROM exchanges e WHERE e.return_request_id = rr.id " +
            "                                 AND e.tenant_id = rr.tenant_id))) AS scanned_here " +
            "FROM return_request_items ri JOIN return_requests rr ON rr.id = ri.request_id AND rr.tenant_id = ri.tenant_id " +
            "WHERE ri.id = ? AND ri.tenant_id = ?",
            sessionId, itemId, tenantId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Request item not found");
        if (!Boolean.TRUE.equals(rows.get(0).get("scanned_here"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Scan this parcel's AWB in this session first.");
        }
        return (UUID) rows.get(0).get("request_id");
    }

    /** The shipment (this tenant, else 404) whose AWB was scanned in this session (else 409). */
    private Map<String, Object> requireScannedParcel(UUID sessionId, UUID shipmentId, UUID tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT s.id, s.order_id, s.shipment_leg, s.tracking_number, s.return_intake_completed_at, " +
            "       s.return_intake_outcome, " + ShipmentLinkService.returnedToSenderSql("s") + " AS returned_to_sender, " +
            "       EXISTS (SELECT 1 FROM return_session_shipments rss " +
            "               WHERE rss.session_id = ? AND rss.tenant_id = s.tenant_id " +
            "                 AND rss.awb = s.tracking_number) AS scanned_here " +
            "FROM shipments s WHERE s.id = ? AND s.tenant_id = ?",
            sessionId, shipmentId, tenantId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shipment not found");
        }
        Map<String, Object> leg = rows.get(0);
        if (!Boolean.TRUE.equals(leg.get("scanned_here"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Scan this parcel's AWB in this session first.");
        }
        return leg;
    }

    // ── List / detail ─────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> listSessions(int page, int size) {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT rs.id, rs.status, rs.opened_by, rs.opened_at, rs.closed_by, rs.closed_at, rs.note, " +
            "       (SELECT COUNT(*) FROM return_session_items i WHERE i.session_id = rs.id) AS piece_count, " +
            "       (SELECT COUNT(*) FILTER (WHERE i.disposition = 'restocked') " +
            "        FROM return_session_items i WHERE i.session_id = rs.id) AS restocked_count, " +
            "       (SELECT COUNT(*) FILTER (WHERE i.disposition = 'damaged') " +
            "        FROM return_session_items i WHERE i.session_id = rs.id) AS damaged_count, " +
            "       (SELECT COUNT(*) FILTER (WHERE i.disposition = 'mismatch') " +
            "        FROM return_session_items i WHERE i.session_id = rs.id) AS mismatch_count, " +
            // V247: linked to an untracked unit / left for a manager at close.
            "       (SELECT COUNT(*) FILTER (WHERE i.disposition = 'linked') " +
            "        FROM return_session_items i WHERE i.session_id = rs.id) AS linked_count, " +
            "       (SELECT COUNT(*) FILTER (WHERE i.disposition = 'needs_review') " +
            "        FROM return_session_items i WHERE i.session_id = rs.id) AS needs_review_count " +
            "FROM return_sessions rs " +
            "WHERE rs.tenant_id = ? " +
            "ORDER BY rs.opened_at DESC, rs.id DESC " +
            "LIMIT ? OFFSET ?",
            tenantId, size, (long) page * size);
        // V247: linked_count / needs_review_count present only on a session that has any (other rows unchanged).
        for (Map<String, Object> row : items) {
            if (((Number) row.get("linked_count")).longValue() == 0) row.remove("linked_count");
            if (((Number) row.get("needs_review_count")).longValue() == 0) row.remove("needs_review_count");
        }
        int total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_sessions WHERE tenant_id = ?", Integer.class, tenantId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getSession(UUID sessionId) {
        UUID tenantId = TenantContext.require();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, status, opened_by, opened_at, closed_by, closed_at, note " +
            "FROM return_sessions WHERE id = ? AND tenant_id = ?",
            sessionId, tenantId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Return session not found");
        }

        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT i.id, i.piece_id, p.barcode, p.status::text AS status, " +
            "       v.title AS variant_title, pr.title AS product_title, v.sku, " +
            "       i.disposition, i.unexpected, i.scan_source, i.damage_reason, " +
            "       " + VIA_PHONE_SQL + " AS via_phone, " +
            "       " + ON_SCANNED_AWB_SQL + " AS on_scanned_awb, " +
            // Q2: the order the piece came back from — the phone's "Received · #1047" line.
            "       (SELECT o.number FROM orders o WHERE o.id = p.current_order_id AND o.tenant_id = p.tenant_id) AS order_number, " +
            "       i.scanned_at, i.disposition_at, p.short_code " +
            "FROM return_session_items i " +
            "JOIN pieces p    ON p.id  = i.piece_id " +
            "JOIN variants v  ON v.id  = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE i.session_id = ? AND i.tenant_id = ? " +
            "ORDER BY i.scanned_at ASC",
            sessionId, tenantId);
        List<Map<String, Object>> expected = fetchExpectedPieces(sessionId, tenantId);
        addLinkInfo(items, sessionId, tenantId, "closed".equals(rows.get(0).get("status")));
        addGradingHints(items, sessionId, tenantId);

        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("items", items);
        // V247: the session's live unit links (present only when there is one — the merged rows).
        List<Map<String, Object>> sessionLinks = unitLinks.sessionLinks(tenantId, sessionId);
        if (!sessionLinks.isEmpty()) result.put("unitLinks", sessionLinks);
        result.put("expectedPieces", expected);
        // Q2: how many of this session's pieces were scanned on a paired phone.
        result.put("phoneScanCount", items.stream().filter(i -> Boolean.TRUE.equals(i.get("via_phone"))).count());
        // Re-read on every load (the scan handler reloads detail, it never keeps the scan
        // response), so the session view renders Bosta's parcel description from here.
        result.put("courierReturns", courierReturnInfo(
            "rss.session_id = ? AND rss.tenant_id = ?", sessionId, tenantId));
        addParcelView(result, sessionId, tenantId, items, expected);
        return result;
    }

    /**
     * Defect replacement S5 — on a pending item at return_pending_inspection, only where it applies (every other row's
     * keys are unchanged): {@code replacementDefect} {reason, requestReference} (D1) or {@code outgoingExchange}
     * {orderNumber, originalOrderNumber, requestReference, confirmRequired} (D2). ReturnGradingHints is the rule.
     */
    private void addGradingHints(List<Map<String, Object>> items, UUID sessionId, UUID tenantId) {
        for (Map<String, Object> it : items) {
            if (!"pending".equals(it.get("disposition")) || !"return_pending_inspection".equals(it.get("status"))) continue;
            String pieceId = String.valueOf(it.get("piece_id"));
            UUID requestItemId = jdbc.query(
                "SELECT request_item_id FROM return_session_items WHERE id = ? AND tenant_id = ?",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null, it.get("id"), tenantId);
            Map<String, Object> defect = ReturnGradingHints.replacementDefectHint(jdbc, tenantId, requestItemId);
            if (defect != null) { it.put("replacementDefect", defect); continue; }
            Map<String, Object> out = ReturnGradingHints.outgoingHint(jdbc, tenantId, sessionId, pieceId);
            if (out != null) it.put("outgoingExchange", out);
        }
    }

    /**
     * V247 — on the item rows, only where it applies (every other row's keys are unchanged):
     * {@code linkCandidates} — the units this label could be ({@link UntrackedUnitLinks#candidates}), on a 'pending' or
     * 'needs_review' item, or a 'mismatch' item of a CLOSED session (link from a closed session, 2026-11-28), when there
     * is at least one; {@code reviewResolved} — on a 'needs_review' item, whether a
     * manager already marked its alert "nothing to do".
     */
    private void addLinkInfo(List<Map<String, Object>> items, UUID sessionId, UUID tenantId, boolean closed) {
        for (Map<String, Object> it : items) {
            Object d = it.get("disposition");
            // Link from a closed session (2026-11-28): a 'mismatch' row of a CLOSED session can be linked too.
            boolean closedMismatch = closed && "mismatch".equals(d);
            if (!"pending".equals(d) && !"needs_review".equals(d) && !closedMismatch) continue;
            if (!"available".equals(it.get("status"))) {
                if ("needs_review".equals(d)) it.put("reviewResolved", reviewResolved(tenantId, it.get("id")));
                continue;
            }
            List<Map<String, Object>> c = unitLinks.candidates(tenantId, sessionId,
                unitLinks.piece(tenantId, (String) it.get("piece_id")));
            if (!c.isEmpty()) it.put("linkCandidates", c);
            if ("needs_review".equals(d)) it.put("reviewResolved", reviewResolved(tenantId, it.get("id")));
        }
    }

    private boolean reviewResolved(UUID tenantId, Object itemId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM exception_resolutions er WHERE er.tenant_id = ? " +
            "               AND er.exception_type = 'return_needs_review' AND er.subject_key = 'return_needs_review:item:' || ?::text)",
            Boolean.class, tenantId, itemId.toString()));
    }

    /**
     * Step 5 parcel view — additive to items / expectedPieces / courierReturns (kept for
     * compatibility). One parcel per AWB scanned in this session, newest first, with the
     * expected pieces grouped under the AWB they came from and the session items that belong
     * to that parcel's order; otherItems = items tied to no scanned AWB (plain piece scans);
     * lastScan = the newest of piece scan / AWB scan / mark-received, for the feedback strip.
     *
     * An item's order is the order on its return_received event in THIS session, falling
     * back to pieces.current_order_id (illegal-state scans write no event) — never
     * current_order_id alone, because restock() clears it.
     */
    private void addParcelView(Map<String, Object> result, UUID sessionId, UUID tenantId,
                               List<Map<String, Object>> items, List<Map<String, Object>> expected) {
        List<Map<String, Object>> legs = jdbc.queryForList(
            "SELECT s.id AS shipment_id, rss.awb, s.shipment_leg, s.order_id, o.number AS order_number, " +
            "       o.customer_name, rss.linked_at, " +
            "       CASE WHEN s.shipment_leg = 'return' THEN " + ShipmentLinkService.RETURN_LEG_ENTERED_RETURNED_AT_SQL +
            "            ELSE s.returned_at END AS returned_at, " +
            "       (s.raw #>> '{returnSpecs,packageDetails,itemsCount}')::int AS items_count, " +
            "       s.raw #>> '{returnSpecs,packageDetails,description}'   AS description, " +
            "       s.raw #>> '{returnSpecs,packageDetails,descriptionAr}' AS description_ar, " +
            "       " + ShipmentLinkService.orderUntrackedSql("s.order_id") + " AS untracked, " +
            // Issue 1: a returned-to-sender forward leg — Bosta's own status + forward package note.
            "       " + ShipmentLinkService.returnedToSenderSql("s") + " AS returned_to_sender, " +
            "       s.raw #>> '{state,value}' AS bosta_state, s.raw ->> 'changedToRTODate' AS rto_since, " +
            "       (s.raw #>> '{specs,packageDetails,itemsCount}') AS fwd_items_count, " +
            "       s.raw #>> '{specs,packageDetails,description}' AS fwd_description, " +
            "       s.return_intake_outcome, s.return_intake_completed_at, s.return_intake_session_id, " +
            "       u.name AS marked_by, rq.id AS request_id, rq.reference AS request_reference, " +
            "       CASE WHEN s.provider = 'generic' THEN COALESCE(s.carrier_name, '') END AS generic_carrier, " +
            // Step 6a: the return request whose items this parcel carries — the linked courier-return
            // leg's request, or for a Traced-booked exchange AWB the exchange's request.
            "       COALESCE(rq.id, xrq.id) AS items_request_id, COALESCE(rq.reference, xrq.reference) AS items_request_reference, " +
            // 2026-11-12: a Bosta exchange trip (type 30, not turned around) brings back the INBOUND item of the
            // ORIGINAL order (ExchangeInbound) — never the replacement the AWB's own order holds.
            "       xt.id AS x_id, xt.return_request_id AS x_request_id, xt.matched_order_id AS x_original_order_id, " +
            "       xo.number AS x_original_number, xiv.id AS x_inbound_variant_id, xiv.title AS x_inbound_variant_title, " +
            "       xipr.title AS x_inbound_product_title, xiv.sku AS x_inbound_sku, " +
            "       xt.inbound_description AS x_inbound_description, xt.inbound_description_ar AS x_inbound_description_ar, " +
            "       " + ShipmentLinkService.orderUntrackedSql("xt.matched_order_id") + " AS x_original_untracked " +
            "FROM return_session_shipments rss " +
            "JOIN shipments s ON s.tracking_number = rss.awb AND s.tenant_id = rss.tenant_id " +
            "                AND (s.provider = 'bosta' OR s.id = rss.shipment_id) " +
            "JOIN orders o    ON o.id = s.order_id AND o.tenant_id = s.tenant_id " +
            "LEFT JOIN users u ON u.id = s.return_intake_by " +
            "LEFT JOIN return_requests rq ON rq.return_shipment_id = s.id AND rq.tenant_id = s.tenant_id " +
            "LEFT JOIN exchanges xe ON xe.tracking_number = s.tracking_number AND xe.tenant_id = s.tenant_id " +
            "                      AND xe.return_request_id IS NOT NULL " +
            "LEFT JOIN return_requests xrq ON xrq.id = xe.return_request_id AND xrq.tenant_id = s.tenant_id " +
            ExchangeInbound.tripJoinSql("xt", "s") +
            "LEFT JOIN orders xo ON xo.id = xt.matched_order_id AND xo.tenant_id = xt.tenant_id " +
            "LEFT JOIN variants xiv ON xiv.id = " + ExchangeInbound.variantSql("xt") + " " +
            "LEFT JOIN products xipr ON xipr.id = xiv.product_id " +
            "WHERE rss.session_id = ? AND rss.tenant_id = ? " +
            "ORDER BY rss.linked_at DESC, rss.id DESC",
            sessionId, tenantId);

        Map<Object, Object> itemOrder = new HashMap<>();
        jdbc.query(
            "SELECT i.id, COALESCE((SELECT pe.order_id FROM piece_events pe " +
            "                       WHERE pe.piece_id = i.piece_id AND pe.tenant_id = i.tenant_id " +
            "                         AND pe.event_type = 'return_received' " +
            "                         AND pe.metadata->>'session_id' = ? " +
            "                       ORDER BY pe.occurred_at DESC, pe.id DESC LIMIT 1), " +
            "                      p.current_order_id) AS order_id " +
            "FROM return_session_items i JOIN pieces p ON p.id = i.piece_id " +
            "WHERE i.session_id = ? AND i.tenant_id = ?",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> itemOrder.put(rs.getObject("id"), rs.getObject("order_id")),
            sessionId.toString(), sessionId, tenantId);

        // Step 4d-2: scans attributed to a return request (return_session_items.request_item_id)
        // belong to the parcel card of the leg linked to that request — exactly, per leg.
        Map<Object, Object> itemRequest = new HashMap<>();
        jdbc.query(
            "SELECT i.id, ri.request_id FROM return_session_items i " +
            "JOIN return_request_items ri ON ri.id = i.request_item_id AND ri.tenant_id = i.tenant_id " +
            "WHERE i.session_id = ? AND i.tenant_id = ?",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> itemRequest.put(rs.getObject("id"), rs.getObject("request_id")),
            sessionId, tenantId);
        Set<Object> linkedRequests = new HashSet<>();
        for (Map<String, Object> leg : legs) {
            if (leg.get("request_id") != null) linkedRequests.add(leg.get("request_id"));
            // A Traced-booked exchange trip carries exactly its request's items, like a request-linked return leg.
            if (leg.get("x_request_id") != null) linkedRequests.add(leg.get("x_request_id"));
        }

        List<Map<String, Object>> parcels = new ArrayList<>();
        Set<Object> ordersTaken = new HashSet<>();
        Set<Object> itemsTaken = new HashSet<>();
        for (Map<String, Object> it : items) {
            if (linkedRequests.contains(itemRequest.get(it.get("id")))) itemsTaken.add(it.get("id"));
        }
        Set<Object> expectedTaken = new HashSet<>();
        for (Map<String, Object> leg : legs) {
            boolean exchangeTrip = leg.get("x_id") != null;
            // A dashboard exchange trip's items belong to the ORIGINAL order (null while it isn't matched yet).
            Object orderId = exchangeTrip ? leg.get("x_original_order_id") : leg.get("order_id");
            String awb = (String) leg.get("awb");
            Object requestId = leg.get("request_id") != null ? leg.get("request_id") : leg.get("x_request_id");

            List<Map<String, Object>> parcelExpected = new ArrayList<>();
            List<Map<String, Object>> scanned = new ArrayList<>();
            if (requestId != null) {
                // Linked to a request: exactly its items — still-awaited ones as expected, the
                // scans attributed to it as scanned.
                parcelExpected.addAll(jdbc.queryForList(
                    "SELECT p.id, p.barcode, p.status::text AS status, v.title AS variant_title, " +
                    "       pr.title AS product_title, v.sku, ?::text AS awb " +
                    "FROM return_request_items ri " +
                    "JOIN pieces p    ON p.id = ri.piece_id AND p.tenant_id = ri.tenant_id " +
                    "JOIN variants v  ON v.id = p.variant_id " +
                    "JOIN products pr ON pr.id = v.product_id " +
                    "WHERE ri.request_id = ? AND ri.tenant_id = ? AND ri.item_status = 'awaiting' " +
                    "  AND NOT EXISTS (SELECT 1 FROM return_session_items si " +
                    "                  WHERE si.session_id = ? AND si.piece_id = p.id) " +
                    "ORDER BY pr.title, v.title, p.id",
                    awb, requestId, tenantId, sessionId));
                for (Map<String, Object> it : items) {
                    if (requestId.equals(itemRequest.get(it.get("id")))) scanned.add(it);
                }
            } else {
                // A leg with no request: the order-level grouping — scanned items go to the order's
                // first such parcel card.
                boolean firstParcelForOrder = ordersTaken.add(orderId);

                for (Map<String, Object> e : expected) {
                    if (awb.equals(e.get("awb")) && expectedTaken.add(e.get("id"))) parcelExpected.add(e);
                }
                if (firstParcelForOrder && orderId != null) {
                    for (Map<String, Object> it : items) {
                        if (orderId != null && orderId.equals(itemOrder.get(it.get("id"))) && itemsTaken.add(it.get("id"))) {
                            scanned.add(it);
                        }
                    }
                }
            }
            String outcome = (String) leg.get("return_intake_outcome");
            boolean anyPending = scanned.stream().anyMatch(it -> "pending".equals(it.get("disposition")));
            boolean complete = outcome != null
                || (!scanned.isEmpty() && parcelExpected.isEmpty() && !anyPending);
            // Step 6a: every item of the request this parcel carries, untracked ones included
            // (tracked:false + the item id, for the per-item Arrived action). A request with
            // untracked items is complete once none of them is still awaited.
            Object itemsRequestId = leg.get("items_request_id");
            List<Map<String, Object>> requestItems = itemsRequestId == null ? List.of() : requestItems(itemsRequestId, tenantId);
            long untrackedAwaiting = requestItems.stream()
                .filter(ri -> Boolean.FALSE.equals(ri.get("tracked")) && "awaiting".equals(ri.get("itemStatus"))).count();
            long untrackedArrived = requestItems.stream()
                .filter(ri -> Boolean.FALSE.equals(ri.get("tracked")) && ri.get("arrivedCondition") != null).count();
            if (untrackedAwaiting + untrackedArrived > 0) {
                complete = outcome != null || (parcelExpected.isEmpty() && !anyPending && untrackedAwaiting == 0
                    && (!scanned.isEmpty() || untrackedArrived > 0));
            }
            // Issue 1 (V154): no request on this parcel → its order's untracked lines, one row per unit.
            // Partial returns are normal: the parcel is handled once a unit is marked (the leg's intake
            // is stamped then) — unmarked units didn't come back. Never blocks closing the session.
            List<Map<String, Object>> units = (requestId == null && itemsRequestId == null)
                ? untrackedUnits.units(tenantId, (UUID) leg.get("shipment_id")) : List.of();
            long unitsIn = units.stream().filter(u -> u.get("intakeId") != null).count();
            if (!units.isEmpty()) {
                complete = outcome != null && !anyPending;
            }
            boolean returnedToSender = Boolean.TRUE.equals(leg.get("returned_to_sender"));

            // Bug 2 / 3 (2026-11-16): the item lines Bosta printed on this parcel's label (BostaLabelLines — never
            // itemsCount). A return pickup / exchange trip: what comes back (returnSpecs); a returned-to-sender leg:
            // what was sent (specs). Unreadable → no key, every count as before.
            String labelText = ("return".equals(leg.get("shipment_leg")) || exchangeTrip)
                ? (String) (leg.get("description") != null || !exchangeTrip ? leg.get("description") : leg.get("x_inbound_description"))
                : returnedToSender && leg.get("generic_carrier") == null ? (String) leg.get("fwd_description") : null;
            com.traceability.integrations.bosta.BostaLabelLines.Label label =
                com.traceability.integrations.bosta.BostaLabelLines.parse(labelText);
            if (label != null) {
                units = onLabel(units, label);
                parcelExpected = onLabel(parcelExpected, label);
                scanned = onLabel(scanned, label);
            }

            Map<String, Object> parcel = new LinkedHashMap<>();
            parcel.put("shipmentId", leg.get("shipment_id").toString());
            parcel.put("awb", awb);
            parcel.put("leg", leg.get("shipment_leg"));
            parcel.put("orderNumber", exchangeTrip ? leg.get("x_original_number") : leg.get("order_number"));
            parcel.put("requestReference", leg.get("request_reference"));
            parcel.put("customerShortName", shortName((String) leg.get("customer_name")));
            parcel.put("returnedAt", leg.get("returned_at"));
            if ("return".equals(leg.get("shipment_leg")) || exchangeTrip) {
                // An exchange trip: Bosta's note of what comes BACK (returnSpecs), else the exchange's own copy.
                Map<String, Object> bosta = new LinkedHashMap<>();
                bosta.put("itemsCount", leg.get("items_count"));
                bosta.put("description", leg.get("description") != null || !exchangeTrip
                    ? leg.get("description") : leg.get("x_inbound_description"));
                bosta.put("descriptionAr", leg.get("description_ar") != null || !exchangeTrip
                    ? leg.get("description_ar") : leg.get("x_inbound_description_ar"));
                parcel.put("bosta", bosta);
            } else if (leg.get("generic_carrier") != null) {
                // G3: another courier's parcel — no Bosta block; the card names its carrier instead.
                parcel.put("bosta", null);
                parcel.put("carrier", leg.get("generic_carrier"));
            } else if (returnedToSender) {
                // Issue 1: never a blank card — Bosta's status and its forward package note.
                Map<String, Object> bosta = new LinkedHashMap<>();
                Object n = leg.get("fwd_items_count");
                bosta.put("itemsCount", n != null && n.toString().matches("\\d+") ? Integer.valueOf(n.toString()) : null);
                bosta.put("description", leg.get("fwd_description"));
                bosta.put("descriptionAr", null);
                bosta.put("state", leg.get("bosta_state"));
                bosta.put("rtoSince", leg.get("rto_since"));
                parcel.put("bosta", bosta);
            } else {
                parcel.put("bosta", null);
            }
            parcel.put("tracked", !Boolean.TRUE.equals(exchangeTrip ? leg.get("x_original_untracked") : leg.get("untracked")));
            if (exchangeTrip) {
                // Present only on an exchange trip (every other card is unchanged).
                Map<String, Object> exchange = new LinkedHashMap<>();
                exchange.put("originalOrderNumber", leg.get("x_original_number"));
                exchange.put("tracedRequest", leg.get("x_request_id") != null);
                exchange.put("inboundKnown", leg.get("x_inbound_variant_id") != null);
                exchange.put("inboundProductTitle", leg.get("x_inbound_product_title"));
                exchange.put("inboundVariantTitle", leg.get("x_inbound_variant_title"));
                exchange.put("inboundSku", leg.get("x_inbound_sku"));
                parcel.put("exchange", exchange);
            }
            parcel.put("intakeOutcome", outcome);
            parcel.put("markedBy", outcome != null ? leg.get("marked_by") : null);
            parcel.put("markedAt", outcome != null ? leg.get("return_intake_completed_at") : null);
            parcel.put("markedInThisSession", sessionId.equals(leg.get("return_intake_session_id")));
            parcel.put("expectedPieces", parcelExpected);
            parcel.put("scannedItems", scanned);
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("expected", scanned.size() + parcelExpected.size());
            counts.put("scanned", scanned.size());
            parcel.put("returnedToSender", returnedToSender);
            parcel.put("untrackedUnits", units);
            parcel.put("unitsIn", unitsIn);
            // The whole-parcel mark (signed-off fallback): an untracked order, no request, nothing
            // marked yet, intake not yet recorded — a courier return or a returned-to-sender leg.
            parcel.put("canMarkReceived", ("return".equals(leg.get("shipment_leg")) || returnedToSender)
                && Boolean.TRUE.equals(leg.get("untracked")) && requestId == null && itemsRequestId == null
                && outcome == null && unitsIn == 0);
            parcel.put("counts", counts);
            if (label != null) {
                // Present only when the label reads (exact-key screens elsewhere unchanged).
                Map<String, Object> bl = new LinkedHashMap<>();
                bl.put("total", label.total());
                List<Map<String, Object>> blLines = new ArrayList<>();
                for (com.traceability.integrations.bosta.BostaLabelLines.Line l : label.lines()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sku", l.sku());
                    m.put("quantity", l.quantity());
                    m.put("name", l.name());
                    blLines.add(m);
                }
                bl.put("lines", blLines);
                parcel.put("bostaLabel", bl);
            }
            parcel.put("complete", complete);
            parcel.put("itemsRequestId", itemsRequestId == null ? null : itemsRequestId.toString());
            parcel.put("itemsRequestReference", leg.get("items_request_reference"));
            parcel.put("requestItems", requestItems);
            parcels.add(parcel);
        }

        List<Map<String, Object>> otherItems = new ArrayList<>();
        for (Map<String, Object> it : items) {
            if (!itemsTaken.contains(it.get("id"))) otherItems.add(it);
        }
        result.put("parcels", parcels);
        result.put("otherItems", otherItems);
        result.put("lastScan", lastScan(sessionId, tenantId, items, legs));
    }

    /**
     * Bug 2 / 3 — copies of {@code rows} (never the shared item maps) with {@code onLabel} (its SKU is on the Bosta label)
     * and {@code labelQuantity}; rows on the label first, the rest after in their own order ("Not on the Bosta label").
     */
    private static List<Map<String, Object>> onLabel(List<Map<String, Object>> rows,
                                                     com.traceability.integrations.bosta.BostaLabelLines.Label label) {
        List<Map<String, Object>> on = new ArrayList<>(), off = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(r);
            int qty = label.quantityOf((String) r.get("sku"));
            copy.put("onLabel", qty > 0);
            copy.put("labelQuantity", qty);
            (qty > 0 ? on : off).add(copy);
        }
        on.addAll(off);
        return on;
    }

    /** Step 6a — a request's items for its parcel card: tracked (piece) and untracked (order-line unit) alike. */
    private List<Map<String, Object>> requestItems(Object requestId, UUID tenantId) {
        return jdbc.queryForList(
            "SELECT ri.id::text AS \"id\", (ri.piece_id IS NOT NULL) AS \"tracked\", ri.piece_id AS \"pieceId\", " +
            "       p.short_code AS \"shortCode\", ri.order_item_id::text AS \"orderItemId\", ri.unit_no AS \"unitNo\", " +
            "       pr.title AS \"productTitle\", v.title AS \"variantTitle\", ri.item_status AS \"itemStatus\", " +
            "       ri.arrived_condition AS \"arrivedCondition\", ri.arrived_at AS \"arrivedAt\" " +
            "FROM return_request_items ri " +
            "LEFT JOIN pieces p ON p.id = ri.piece_id " +
            "JOIN variants v ON v.id = ri.variant_id JOIN products pr ON pr.id = v.product_id " +
            "WHERE ri.request_id = ? AND ri.tenant_id = ? AND ri.item_status <> 'not_coming' " +
            "ORDER BY pr.title, v.title, ri.created_at, ri.unit_no NULLS FIRST, ri.id",
            requestId, tenantId);
    }

    /** Newest of: piece scan, AWB scan, mark-received in this session. Null when nothing yet. */
    private Map<String, Object> lastScan(UUID sessionId, UUID tenantId,
                                         List<Map<String, Object>> items, List<Map<String, Object>> legs) {
        Map<String, Object> best = null;
        java.sql.Timestamp bestAt = null;
        for (Map<String, Object> it : items) {
            java.sql.Timestamp at = (java.sql.Timestamp) it.get("scanned_at");
            if (at != null && (bestAt == null || at.after(bestAt))) {
                bestAt = at;
                Object code = it.get("short_code") != null ? it.get("short_code") : it.get("barcode");
                best = scanEntry("piece", code, it.get("product_title"), at);
            }
        }
        for (Map<String, Object> leg : legs) {
            java.sql.Timestamp at = (java.sql.Timestamp) leg.get("linked_at");
            if (at != null && (bestAt == null || at.after(bestAt))) {
                bestAt = at;
                best = scanEntry("awb", leg.get("awb"), null, at);
            }
            java.sql.Timestamp marked = (java.sql.Timestamp) leg.get("return_intake_completed_at");
            if ("received_untracked".equals(leg.get("return_intake_outcome"))
                    && sessionId.equals(leg.get("return_intake_session_id"))
                    && marked != null && (bestAt == null || marked.after(bestAt))) {
                bestAt = marked;
                best = scanEntry("marked_received", leg.get("awb"), null, marked);
            }
        }
        // D3: a piece this session put back on the shelf (unpacked, not returned) — label = the order to repack.
        for (Map<String, Object> u : jdbc.queryForList(
                "SELECT COALESCE(p.short_code, p.barcode) AS code, o.number, pe.occurred_at FROM piece_events pe " +
                "JOIN pieces p ON p.id = pe.piece_id LEFT JOIN warehouse_orders o ON o.id = pe.order_id AND o.tenant_id = pe.tenant_id " +
                "WHERE pe.tenant_id = ? AND pe.event_type = 'unpacked' AND pe.metadata->>'via' = 'return_scan' " +
                "  AND pe.metadata->>'session_id' = ? ORDER BY pe.occurred_at DESC LIMIT 1",
                tenantId, sessionId.toString())) {
            java.sql.Timestamp at = (java.sql.Timestamp) u.get("occurred_at");
            if (at != null && (bestAt == null || at.after(bestAt))) {
                best = scanEntry("unpacked", u.get("code"), u.get("number"), at);
            }
        }
        return best;
    }

    private static Map<String, Object> scanEntry(String kind, Object code, Object label, java.sql.Timestamp at) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("code", code);
        m.put("label", label);
        m.put("at", at.toInstant().toString());
        return m;
    }

    /** "Mariam Samir" → "Mariam S." ; single name as-is ; null stays null. First name + last initial only. */
    static String shortName(String fullName) {
        if (fullName == null || fullName.isBlank()) return null;
        String[] parts = fullName.trim().split("\\s+");
        if (parts.length == 1) return parts[0];
        return parts[0] + " " + parts[parts.length - 1].codePoints()
            .limit(1).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append) + ".";
    }

    // ── Analytics (derive-on-read) ────────────────────────────────────────────

    /**
     * "Unassigned pending" is defined by the session relationship, not status alone
     * (load-bearing per the FR-24 build plan, change B): a piece at
     * return_pending_inspection resurfaces here unless it has an item row that is
     * either in a still-open session, or already resolved (disposition <> 'pending').
     * This is what stops a mismatched piece from re-appearing here even though it
     * physically remains at return_pending_inspection forever (mismatch never
     * transitions it) — its item row has a resolved disposition, so the NOT EXISTS
     * excludes it. An abandoned session's still-pending items do NOT exclude their
     * pieces (status='abandoned' is neither 'open' nor a resolved disposition) — those
     * pieces correctly resurface, which is the point of change B's no-revert design.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> analytics(Instant from, Instant to) {
        UUID tenantId = TenantContext.require();
        Instant effTo   = to != null ? to : clock.instant();
        Instant effFrom = from != null ? from : effTo.minus(30, ChronoUnit.DAYS);
        Timestamp tsFrom = Timestamp.from(effFrom);
        Timestamp tsTo   = Timestamp.from(effTo);

        Integer totalReturns = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_session_items WHERE tenant_id = ? AND scanned_at BETWEEN ? AND ?",
            Integer.class, tenantId, tsFrom, tsTo);
        Integer restockedCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_session_items " +
            "WHERE tenant_id = ? AND disposition = 'restocked' AND disposition_at BETWEEN ? AND ?",
            Integer.class, tenantId, tsFrom, tsTo);
        Integer damagedCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_session_items " +
            "WHERE tenant_id = ? AND disposition = 'damaged' AND disposition_at BETWEEN ? AND ?",
            Integer.class, tenantId, tsFrom, tsTo);
        Integer mismatchCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_session_items " +
            "WHERE tenant_id = ? AND disposition = 'mismatch' AND disposition_at BETWEEN ? AND ?",
            Integer.class, tenantId, tsFrom, tsTo);
        // V247: linked to an untracked unit (the piece was already in stock) / left for a manager at close.
        Integer linkedCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_session_items " +
            "WHERE tenant_id = ? AND disposition = 'linked' AND disposition_at BETWEEN ? AND ?",
            Integer.class, tenantId, tsFrom, tsTo);
        Integer needsReviewCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM return_session_items " +
            "WHERE tenant_id = ? AND disposition = 'needs_review' AND disposition_at BETWEEN ? AND ?",
            Integer.class, tenantId, tsFrom, tsTo);

        int neverReceivedWindowDays = jdbc.queryForObject(
            "SELECT never_received_window_days FROM tenants WHERE id = ?", Integer.class, tenantId);
        int expectedNotScannedCount = returnService.neverReceived(neverReceivedWindowDays).size();

        Integer unassignedPendingCount = jdbc.queryForObject(unassignedPendingCountSql(), Integer.class, tenantId);
        List<Map<String, Object>> unassignedPending = jdbc.queryForList(unassignedPendingListSql(), tenantId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("from", effFrom.toString());
        result.put("to", effTo.toString());
        result.put("totalReturns", totalReturns);
        result.put("restockedCount", restockedCount);
        result.put("damagedCount", damagedCount);
        result.put("mismatchCount", mismatchCount);
        // V247: present only when there are any (the existing analytics keys are unchanged).
        if (linkedCount != null && linkedCount > 0)           result.put("linkedCount", linkedCount);
        if (needsReviewCount != null && needsReviewCount > 0) result.put("needsReviewCount", needsReviewCount);
        result.put("expectedNotScannedCount", expectedNotScannedCount);
        result.put("unassignedPendingCount", unassignedPendingCount);
        result.put("unassignedPending", unassignedPending);
        return result;
    }

    private static String unassignedPendingPredicate() {
        return
            "p.tenant_id = ? AND p.status = 'return_pending_inspection'::piece_status " +
            "  AND NOT EXISTS ( " +
            "      SELECT 1 FROM return_session_items i " +
            "      JOIN return_sessions s ON i.session_id = s.id " +
            "      WHERE i.piece_id = p.id AND i.tenant_id = p.tenant_id " +
            "        AND (s.status = 'open' OR i.disposition <> 'pending')) ";
    }

    private static String unassignedPendingCountSql() {
        return "SELECT COUNT(*) FROM pieces p WHERE " + unassignedPendingPredicate();
    }

    private static String unassignedPendingListSql() {
        return
            "SELECT p.id AS \"pieceId\", p.barcode, pr.title AS \"productTitle\", v.sku, " +
            "       p.last_event_at AS \"lastEventAt\" " +
            "FROM pieces p " +
            "JOIN variants v  ON v.id  = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE " + unassignedPendingPredicate() +
            "ORDER BY p.last_event_at ASC LIMIT 50";
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /** The scan is normalized for the lookup only (Caps Lock / Arabic layout — ScanInputNormalizer). */
    private Map<String, Object> fetchPieceByScan(String scan, UUID tenantId) {
        String lookup = ScanInputNormalizer.normalizePiece(scan);
        return jdbc.query(
            "SELECT p.id, p.status::text AS status, p.variant_id, p.short_code IS NULL AS untagged, " +
            "       p.current_order_id AS order_id, s.id AS shipment_id " +
            "FROM pieces p " +
            "LEFT JOIN orders o    ON o.id = p.current_order_id AND o.tenant_id = ? " +
            "LEFT JOIN shipments s ON s.order_id = o.id AND s.tenant_id = ? AND s.shipment_leg = 'forward' " +
            "WHERE (p.barcode = ? OR p.id = ? OR p.short_code = ?) AND p.tenant_id = ?",
            rs -> {
                if (!rs.next()) return null;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id",         rs.getString("id"));
                m.put("status",     rs.getString("status"));
                m.put("variant_id", rs.getObject("variant_id", UUID.class));
                m.put("order_id",   rs.getObject("order_id",   UUID.class));
                m.put("shipment_id", rs.getObject("shipment_id", UUID.class));
                m.put("untagged",   rs.getBoolean("untagged"));
                return m;
            },
            tenantId, tenantId, lookup, lookup, lookup, tenantId);
    }

    /** The piece statuses a returning piece can be in when its parcel is scanned. */
    private static final String RETURNING_PIECE_STATUSES_SQL =
        "p.status IN ('return_in_transit'::piece_status, 'with_courier'::piece_status, " +
        "             'awaiting_pickup'::piece_status, 'delivered'::piece_status, " +
        "             'return_pending_inspection'::piece_status) ";

    /** The latest allocation of allocation {@code a}'s piece (allocations are never deleted). */
    private static final String LATEST_ALLOCATION_SQL =
        "a.status IN ('active','packed','released') " +
        "AND a.id = (SELECT a2.id FROM allocations a2 WHERE a2.piece_id = a.piece_id ORDER BY a2.allocated_at DESC LIMIT 1) ";

    /**
     * Expected-but-unscanned pieces for every AWB scanned into this session — recomputed on read.
     * 2026-11-12: a Bosta exchange trip ({@link ExchangeInbound#tripSql}) expects what comes BACK, never the
     * replacement its own order holds: a Traced-booked exchange its request's awaiting pieces; a dashboard exchange the
     * ORIGINAL order's pieces of the inbound variant (none while that is unknown — never guessed). Every other AWB:
     * its order's pieces, as before.
     */
    private List<Map<String, Object>> fetchExpectedPieces(UUID sessionId, UUID tenantId) {
        String notScanned =
            "NOT EXISTS (SELECT 1 FROM return_session_items i WHERE i.session_id = rss.session_id AND i.piece_id = p.id) ";
        String scannedLeg =
            "FROM return_session_shipments rss " +
            "JOIN shipments s    ON s.tracking_number = rss.awb AND s.tenant_id = rss.tenant_id " +
            "                    AND (s.provider = 'bosta' OR s.id = rss.shipment_id) ";
        String pieceCols =
            "SELECT p.id, p.barcode, p.status::text AS status, " +
            "       v.title AS variant_title, pr.title AS product_title, v.sku, rss.awb, p.last_event_at ";
        String pieceJoins =
            "JOIN variants v     ON v.id = p.variant_id " +
            "JOIN products pr    ON pr.id = v.product_id ";
        return jdbc.queryForList(
            "SELECT q.id, q.barcode, q.status, q.variant_title, q.product_title, q.sku, q.awb FROM (" +
            // Every AWB that isn't an exchange trip: its order's pieces (unchanged).
            pieceCols + scannedLeg +
            "JOIN orders o       ON o.id = s.order_id AND o.tenant_id = rss.tenant_id " +
            "JOIN order_items oi ON oi.order_id = o.id " +
            "JOIN allocations a  ON a.order_item_id = oi.id AND " + LATEST_ALLOCATION_SQL +
            "JOIN pieces p       ON p.id = a.piece_id AND p.tenant_id = rss.tenant_id " + pieceJoins +
            "WHERE rss.session_id = ? AND rss.tenant_id = ? AND NOT " + ExchangeInbound.tripSql("s") +
            "  AND " + RETURNING_PIECE_STATUSES_SQL + " AND " + notScanned +
            "UNION ALL " +
            // A dashboard exchange trip: the original order's pieces of the inbound variant.
            pieceCols + scannedLeg +
            "JOIN exchanges xt   ON xt.tenant_id = s.tenant_id AND xt.tracking_number = s.tracking_number " +
            "                    AND xt.return_request_id IS NULL AND " + ExchangeInbound.tripSql("s") +
            "JOIN order_items oi ON oi.order_id = xt.matched_order_id AND oi.tenant_id = rss.tenant_id " +
            "JOIN allocations a  ON a.order_item_id = oi.id AND " + LATEST_ALLOCATION_SQL +
            "JOIN pieces p       ON p.id = a.piece_id AND p.tenant_id = rss.tenant_id " +
            "                    AND p.variant_id = " + ExchangeInbound.variantSql("xt") + " " + pieceJoins +
            "WHERE rss.session_id = ? AND rss.tenant_id = ? " +
            "  AND " + RETURNING_PIECE_STATUSES_SQL + " AND " + notScanned +
            "UNION ALL " +
            // A Traced-booked exchange trip: exactly its request's awaiting pieces.
            pieceCols + scannedLeg +
            "JOIN exchanges xt   ON xt.tenant_id = s.tenant_id AND xt.tracking_number = s.tracking_number " +
            "                    AND xt.return_request_id IS NOT NULL AND " + ExchangeInbound.tripSql("s") +
            "JOIN return_request_items ri ON ri.request_id = xt.return_request_id AND ri.tenant_id = xt.tenant_id " +
            "                    AND ri.item_status = 'awaiting' " +
            "JOIN pieces p       ON p.id = ri.piece_id AND p.tenant_id = rss.tenant_id " + pieceJoins +
            "WHERE rss.session_id = ? AND rss.tenant_id = ? " +
            "  AND " + RETURNING_PIECE_STATUSES_SQL + " AND " + notScanned +
            ") q ORDER BY q.last_event_at ASC",
            sessionId, tenantId, sessionId, tenantId, sessionId, tenantId);
    }

    private Map<String, Object> itemRow(UUID itemId, UUID tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT i.id, i.piece_id, p.barcode, p.status::text AS status, " +
            "       v.title AS variant_title, pr.title AS product_title, v.sku, " +
            "       i.disposition, i.unexpected, i.scan_source, i.damage_reason, " +
            "       " + VIA_PHONE_SQL + " AS via_phone, " +
            "       " + ON_SCANNED_AWB_SQL + " AS on_scanned_awb, " +
            // Q2: the order the piece came back from — the phone's "Received · #1047" line.
            "       (SELECT o.number FROM orders o WHERE o.id = p.current_order_id AND o.tenant_id = p.tenant_id) AS order_number, " +
            "       i.scanned_at, i.disposition_at " +
            "FROM return_session_items i " +
            "JOIN pieces p    ON p.id  = i.piece_id " +
            "JOIN variants v  ON v.id  = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE i.id = ? AND i.tenant_id = ?",
            itemId, tenantId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Item not found");
        return rows.get(0);
    }

    private Map<String, Object> fetchItemByPiece(UUID sessionId, String pieceId, UUID tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT i.id, i.piece_id, p.barcode, p.status::text AS status, " +
            "       v.title AS variant_title, pr.title AS product_title, v.sku, " +
            "       i.disposition, i.unexpected, i.scan_source, i.damage_reason, " +
            "       " + VIA_PHONE_SQL + " AS via_phone, " +
            "       " + ON_SCANNED_AWB_SQL + " AS on_scanned_awb, " +
            // Q2: the order the piece came back from — the phone's "Received · #1047" line.
            "       (SELECT o.number FROM orders o WHERE o.id = p.current_order_id AND o.tenant_id = p.tenant_id) AS order_number, " +
            "       i.scanned_at, i.disposition_at " +
            "FROM return_session_items i " +
            "JOIN pieces p    ON p.id  = i.piece_id " +
            "JOIN variants v  ON v.id  = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE i.session_id = ? AND i.piece_id = ? AND i.tenant_id = ?",
            sessionId, pieceId, tenantId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Item not found in this session");
        }
        return rows.get(0);
    }

    private boolean withinReturnWindow(String pieceId, UUID tenantId) {
        int windowDays = jdbc.queryForObject(
            "SELECT customer_return_window_days FROM tenants WHERE id = ?", Integer.class, tenantId);
        Timestamp lastEventAt = jdbc.queryForObject(
            "SELECT last_event_at FROM pieces WHERE id = ? AND tenant_id = ?",
            Timestamp.class, pieceId, tenantId);
        Instant cutoff = clock.instant().minus(windowDays, ChronoUnit.DAYS);
        return lastEventAt != null && !lastEventAt.toInstant().isBefore(cutoff);
    }

    private void requireOpen(UUID sessionId, UUID tenantId) {
        List<String> rows = jdbc.queryForList(
            "SELECT status FROM return_sessions WHERE id = ? AND tenant_id = ?",
            String.class, sessionId, tenantId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Return session not found");
        }
        if (!"open".equals(rows.get(0))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Return session is not open");
        }
    }
}
