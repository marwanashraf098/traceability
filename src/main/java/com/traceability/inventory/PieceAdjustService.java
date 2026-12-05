package com.traceability.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.account.AuditService;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * FR-13: Manual piece adjustments.
 *
 * 13.1 / 13.3 — adjustPiece(): available→lost/damaged/destroyed and lost→available ("found it").
 * D11          — restore(): damaged→available ("Back to good").
 * 13.2         — releaseForAdjust(): operator releases a reserved/packed piece from its order
 *                before adjusting. Uses the same transition+allocation-release paths as
 *                FulfillService.unscan() (reserved) and unpackPiece() (packed) — no new edges.
 */
@Service
public class PieceAdjustService {

    private static final Set<String> VALID_REASONS = Set.of(
        "cycle_count_missing", "damaged_in_storage", "sample_giveaway",
        "theft_suspected", "receiving_correction", "other"
    );

    private static final Set<String> ADJUST_TARGET_STATUSES = Set.of(
        "lost", "damaged", "destroyed", "available"
    );

    private static final Set<String> VOID_REASONS = Set.of(
        "receiving_overcount", "duplicate_entry", "other"
    );

    private static final Set<String> HOLD_REASONS = Set.of(
        "quality_check", "quarantine", "repair", "other"
    );

    private static final String FIND_PIECE_STATUS =
        "SELECT status::text, current_location_id FROM pieces WHERE id = ? AND tenant_id = ?";

    private static final String FIND_COMMITTED_ORDER =
        "SELECT o.id AS order_id, o.number AS order_number " +
        "FROM allocations a " +
        "JOIN order_items oi ON oi.id = a.order_item_id " +
        "JOIN orders o ON o.id = oi.order_id " +
        "WHERE a.piece_id = ? AND a.tenant_id = ? AND a.status IN ('active','packed') " +
        "LIMIT 1";

    private static final String FIND_ACTIVE_ALLOC =
        "SELECT a.id, a.status::text AS alloc_status, oi.order_id " +
        "FROM allocations a " +
        "JOIN order_items oi ON oi.id = a.order_item_id " +
        "WHERE a.piece_id = ? AND a.tenant_id = ? AND a.status IN ('active','packed') " +
        "LIMIT 1";

    private final JdbcTemplate   jdbc;
    private final InventoryLedger ledger;
    private final AuditService   auditService;
    private final ObjectMapper   mapper;
    private final ShopifyInventoryService shopifyInventory;

    public PieceAdjustService(JdbcTemplate jdbc, InventoryLedger ledger,
                               AuditService auditService, ObjectMapper mapper,
                               ShopifyInventoryService shopifyInventory) {
        this.jdbc         = jdbc;
        this.ledger       = ledger;
        this.auditService = auditService;
        this.mapper       = mapper;
        this.shopifyInventory = shopifyInventory;
    }

    /**
     * Adjust a piece's status: available→lost/damaged/destroyed or lost→available (found it).
     *
     * Guards:
     *  - reserved/packed pieces → 409 PIECE_COMMITTED (caller must release first via releaseForAdjust)
     *  - damaged/destroyed → available → 409 (terminal, cannot reverse)
     *  - reason=other without note → 400
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void adjustPiece(String pieceId, String toStatusStr, String reason,
                             String note, UUID actorUserId) {
        adjustPiece(pieceId, toStatusStr, reason, note, actorUserId, null);
    }

    /**
     * Same, from a stock take (its Apply damaged / finalize damage corrections): the event's metadata carries the
     * session's id ({@code session_id}), so StockTakeDrift never reads the stock take's own change as "moved during
     * the count" (123ru7v2cc0). {@code stockTakeSessionId} null = exactly {@link #adjustPiece(String, String, String,
     * String, UUID)}.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void adjustPiece(String pieceId, String toStatusStr, String reason,
                             String note, UUID actorUserId, UUID stockTakeSessionId) {
        UUID tenantId = TenantContext.require();

        if (!ADJUST_TARGET_STATUSES.contains(toStatusStr)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "toStatus must be one of: lost, damaged, destroyed, available");
        }
        if (!VALID_REASONS.contains(reason)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Invalid reason: " + reason);
        }
        if ("other".equals(reason) && (note == null || note.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "note is required when reason is 'other'");
        }

        record PieceRow(String status, UUID currentLocationId) {}
        PieceRow pieceRow = jdbc.query(FIND_PIECE_STATUS,
            rs -> rs.next() ? new PieceRow(rs.getString(1), rs.getObject(2, UUID.class)) : null,
            pieceId, tenantId);
        if (pieceRow == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);   // flexible labeling v1: tag it first
        PieceStatus current = PieceStatus.fromDb(pieceRow.status());
        UUID currentLocationId = pieceRow.currentLocationId();

        if (current == PieceStatus.RESERVED || current == PieceStatus.PACKED) {
            Map<String, Object> order = jdbc.query(FIND_COMMITTED_ORDER,
                rs -> rs.next()
                    ? Map.of("orderId", rs.getObject("order_id"),
                             "orderNumber", rs.getString("order_number"))
                    : null,
                pieceId, tenantId);
            throw new PieceCommittedException(
                order != null ? (UUID) order.get("orderId") : null,
                order != null ? (String) order.get("orderNumber") : null);
        }

        // The reconcile-only ALLOWED edges (out_on_transfer:available/damaged/lost — see
        // InventoryLedger.ALLOWED) are legal ONLY through TransferService.reconcileScanBack()/
        // classifyShortfall(), which resolve the matching transfer_pieces row (outcome, line
        // counters) in the SAME transaction as the ledger transition. Reaching this method
        // with current == OUT_ON_TRANSFER would pass every other guard here and every ALLOWED
        // check, but silently leave that transfer_pieces row orphaned (outcome IS NULL
        // forever), permanently blocking closeTransfer() for that transfer. Reject before
        // transition() is ever called — no partial state to unwind.
        if (current == PieceStatus.OUT_ON_TRANSFER) {
            UUID blockingTransferId = jdbc.query(
                "SELECT transfer_id FROM transfer_pieces WHERE piece_id = ? AND tenant_id = ? AND outcome IS NULL LIMIT 1",
                rs -> rs.next() ? rs.getObject("transfer_id", UUID.class) : null,
                pieceId, tenantId);
            throw new PieceOutOnTransferException(blockingTransferId);
        }

        // Kashier S7b: a piece held by the plan is released only by an upgrade (PlanKeep) — never by a Lookup adjust.
        // plan_held → lost is a ledger edge for the STOCK TAKE only (no Shopify write); here it would also send the
        // Lookup write-off's −1 on top of the hold's.
        if (current == PieceStatus.PLAN_HELD) {
            throw new com.traceability.billing.keep.PlanKeepException(
                com.traceability.billing.keep.PlanKeepException.Code.PIECE_PLAN_HELD);
        }

        PieceStatus toStatus = PieceStatus.fromDb(toStatusStr);

        if (toStatus == PieceStatus.AVAILABLE
                && (current == PieceStatus.DAMAGED || current == PieceStatus.DESTROYED)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Piece is in terminal status '" + current.db + "' — cannot reverse to available");
        }

        // FR-17 v2 trigger 3: a currently-sellable piece damaged in the warehouse — the damage move
        // (available → damaged). Claimed ONLY from AVAILABLE — a piece already left the sellable pool
        // once at hold_enter (FR-13.x), so on_hold:damaged escalation (also legal per
        // InventoryLedger.ALLOWED) makes no Shopify call, or it would count twice (bad → bad: never a
        // write). Damaged pieces reaching DAMAGED via return_pending_inspection go through
        // ReturnService.markDamaged() instead — a separate method with no call here.
        // Claim-before-call in THIS transaction (keyed by the damage event id, written into the
        // piece event); sent after commit — a rolled-back adjustment never reaches Shopify.
        Map<String, Object> extra = new LinkedHashMap<>();
        if (stockTakeSessionId != null) extra.put("session_id", stockTakeSessionId.toString());
        Long claimId = null;
        if (current == PieceStatus.AVAILABLE && toStatus == PieceStatus.DAMAGED) {
            String damageEventId = UUID.randomUUID().toString();
            extra.put("damage_event_id", damageEventId);
            claimId = shopifyInventory.claimPieceDeparture(tenantId, "damage_move", pieceId,
                pieceId + ":" + damageEventId);
        } else if (current == PieceStatus.AVAILABLE
                && (toStatus == PieceStatus.LOST || toStatus == PieceStatus.DESTROYED)) {
            // D1 (2026-10-10): a Shopify-counted piece written off in Lookup → −1 at the main warehouse,
            // once (pushPieceWriteOff — the sixth named decrement). on_hold → lost/destroyed already
            // left Shopify at hold_enter: bad → bad, no write.
            String writeOffEventId = UUID.randomUUID().toString();
            extra.put("write_off_event_id", writeOffEventId);
            claimId = shopifyInventory.claimPieceDeparture(tenantId, "piece_write_off", pieceId,
                pieceId + ":" + writeOffEventId);
        } else if (current == PieceStatus.LOST && toStatus == PieceStatus.AVAILABLE) {
            // Found it (D5): +1 only when the piece's departure reached Shopify (its write-off −1, its
            // stock-take push, its hold_enter applied — or it left before the seed); an unsent write-off
            // is cancelled here. Decided before the transition, in this transaction.
            String restoreEventId = UUID.randomUUID().toString();
            extra.put("restore_event_id", restoreEventId);
            claimId = shopifyInventory.claimPieceReturn(tenantId, "piece_write_off_return", pieceId,
                pieceId + ":" + restoreEventId);
        }

        String metadata = buildMeta(reason, note, extra);

        // 123ru7v2cc0 commit 2: Found it (lost → available) records where the piece is — its current location, else the
        // main warehouse. Every other adjustment records no location (unchanged).
        UUID eventLocation = current == PieceStatus.LOST && toStatus == PieceStatus.AVAILABLE
            ? PieceEventLocation.orMain(jdbc, tenantId, currentLocationId) : null;
        ledger.transition(pieceId, current, toStatus, "adjusted", actorUserId,
            new TransitionContext(null, null, eventLocation, null, metadata));
        pushAfterCommit(tenantId, claimId);

        if (toStatus == PieceStatus.DAMAGED) {
            jdbc.update("UPDATE pieces SET condition = 'damaged' WHERE id = ? AND tenant_id = ?",
                pieceId, tenantId);
        }

        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("from",   current.db);
        auditMeta.put("to",     toStatusStr);
        auditMeta.put("reason", reason);
        if (note != null && !note.isBlank()) auditMeta.put("note", note);
        auditService.record(actorUserId, "piece_adjust", "piece", pieceId, auditMeta);
    }

    /**
     * FR-13.x — Void: a receiving-overcount / duplicate-entry correction, NOT a loss. Source is
     * available ONLY (unlike adjustPiece(), which also accepts lost→available). Reserved/packed
     * → PieceCommittedException (release-first, same guard as adjustPiece()). out_on_transfer →
     * PieceOutOnTransferException, same reasoning as adjustPiece(). Any other non-available
     * status → 409. Terminal: no reverse edge exists (voided is a dead end in ALLOWED).
     *
     * Shopify: the decrement is conditional — see ShopifyInventoryService.processVoidCorrection()
     * — it only fires if the piece's originating receiving increment actually applied; otherwise
     * the on_hand count is already correct and the call is skipped (still recorded for audit).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void voidPiece(String pieceId, String reason, String note, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        if (!VOID_REASONS.contains(reason)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "reason must be one of: receiving_overcount, duplicate_entry, other");
        }
        if ("other".equals(reason) && (note == null || note.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "note is required when reason is 'other'");
        }

        record PieceRow(String status, UUID currentLocationId) {}
        PieceRow pieceRow = jdbc.query(FIND_PIECE_STATUS,
            rs -> rs.next() ? new PieceRow(rs.getString(1), rs.getObject(2, UUID.class)) : null,
            pieceId, tenantId);
        if (pieceRow == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);   // flexible labeling v1: tag it first
        PieceStatus current = PieceStatus.fromDb(pieceRow.status());
        UUID currentLocationId = pieceRow.currentLocationId();

        if (current == PieceStatus.RESERVED || current == PieceStatus.PACKED) {
            Map<String, Object> order = jdbc.query(FIND_COMMITTED_ORDER,
                rs -> rs.next()
                    ? Map.of("orderId", rs.getObject("order_id"),
                             "orderNumber", rs.getString("order_number"))
                    : null,
                pieceId, tenantId);
            throw new PieceCommittedException(
                order != null ? (UUID) order.get("orderId") : null,
                order != null ? (String) order.get("orderNumber") : null);
        }

        if (current == PieceStatus.OUT_ON_TRANSFER) {
            UUID blockingTransferId = jdbc.query(
                "SELECT transfer_id FROM transfer_pieces WHERE piece_id = ? AND tenant_id = ? AND outcome IS NULL LIMIT 1",
                rs -> rs.next() ? rs.getObject("transfer_id", UUID.class) : null,
                pieceId, tenantId);
            throw new PieceOutOnTransferException(blockingTransferId);
        }

        if (current != PieceStatus.AVAILABLE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Piece must be available to void (current: " + current.db + ")");
        }

        String metadata = buildMeta(reason, note);

        // Claim-before-call in this transaction (void is terminal — keyed by the piece); sent after commit.
        Long claimId = shopifyInventory.claimPieceDeparture(tenantId, "void_correction", pieceId, pieceId);

        ledger.transition(pieceId, PieceStatus.AVAILABLE, PieceStatus.VOIDED, "voided", actorUserId,
            new TransitionContext(null, null, null, null, metadata));
        pushAfterCommit(tenantId, claimId);

        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("from",   current.db);
        auditMeta.put("to",     "voided");
        auditMeta.put("reason", reason);
        if (note != null && !note.isBlank()) auditMeta.put("note", note);
        auditService.record(actorUserId, "piece_void", "piece", pieceId, auditMeta);
    }

    /**
     * FR-13.x — On Hold (enter): reversible QC/quarantine. Source is available ONLY —
     * reserved/packed → PieceCommittedException (release-first), out_on_transfer →
     * PieceOutOnTransferException, same guards as voidPiece()/adjustPiece().
     *
     * Generates a fresh holdEventId per call and stores it in the 'held' piece_events row's
     * metadata — unhold() reads it back to scope the Shopify hold_exit claim to the SAME hold
     * cycle (a piece can be held/released/held again; piece_id alone would collide with a
     * prior cycle's already-'applied' claim row).
     *
     * @return the generated hold event id (also embedded in the piece_events metadata)
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID hold(String pieceId, String reason, String note, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        if (!HOLD_REASONS.contains(reason)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "reason must be one of: quality_check, quarantine, repair, other");
        }
        if ("other".equals(reason) && (note == null || note.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "note is required when reason is 'other'");
        }

        record PieceRow(String status, UUID currentLocationId) {}
        PieceRow pieceRow = jdbc.query(FIND_PIECE_STATUS,
            rs -> rs.next() ? new PieceRow(rs.getString(1), rs.getObject(2, UUID.class)) : null,
            pieceId, tenantId);
        if (pieceRow == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);   // flexible labeling v1: tag it first
        PieceStatus current = PieceStatus.fromDb(pieceRow.status());
        UUID currentLocationId = pieceRow.currentLocationId();

        if (current == PieceStatus.RESERVED || current == PieceStatus.PACKED) {
            Map<String, Object> order = jdbc.query(FIND_COMMITTED_ORDER,
                rs -> rs.next()
                    ? Map.of("orderId", rs.getObject("order_id"),
                             "orderNumber", rs.getString("order_number"))
                    : null,
                pieceId, tenantId);
            throw new PieceCommittedException(
                order != null ? (UUID) order.get("orderId") : null,
                order != null ? (String) order.get("orderNumber") : null);
        }

        if (current == PieceStatus.OUT_ON_TRANSFER) {
            UUID blockingTransferId = jdbc.query(
                "SELECT transfer_id FROM transfer_pieces WHERE piece_id = ? AND tenant_id = ? AND outcome IS NULL LIMIT 1",
                rs -> rs.next() ? rs.getObject("transfer_id", UUID.class) : null,
                pieceId, tenantId);
            throw new PieceOutOnTransferException(blockingTransferId);
        }

        if (current != PieceStatus.AVAILABLE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Piece must be available to hold (current: " + current.db + ")");
        }

        UUID holdEventId = UUID.randomUUID();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reason", reason);
        if (note != null && !note.isBlank()) m.put("note", note);
        m.put("hold_event_id", holdEventId.toString());
        String metadata;
        try {
            metadata = mapper.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize metadata", e);
        }

        // Claim-before-call in this transaction, scoped to this hold cycle; sent after commit.
        Long claimId = shopifyInventory.claimPieceDeparture(tenantId, "hold_enter", pieceId,
            pieceId + ":" + holdEventId);

        ledger.transition(pieceId, PieceStatus.AVAILABLE, PieceStatus.ON_HOLD, "held", actorUserId,
            new TransitionContext(null, null, null, null, metadata));
        pushAfterCommit(tenantId, claimId);

        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("from",        current.db);
        auditMeta.put("to",          "on_hold");
        auditMeta.put("reason",      reason);
        auditMeta.put("holdEventId", holdEventId.toString());
        if (note != null && !note.isBlank()) auditMeta.put("note", note);
        auditService.record(actorUserId, "piece_hold", "piece", pieceId, auditMeta);

        return holdEventId;
    }

    /**
     * FR-13.x — On Hold (exit): on_hold → available. Reads back the hold_event_id from the most
     * recent 'held' piece_events row landing on on_hold for this piece, so the Shopify hold_exit
     * claim is scoped to the SAME cycle hold() opened — see hold()'s javadoc.
     *
     * Shopify: +1 via the EXISTING positive/increment path (ShopifyInventoryService.onHoldExit,
     * which reuses applyIncrementAdjustment) — NOT the negative-delta gateway. This is an
     * increment, not part of the named decrement set.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unhold(String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        record PieceRow(String status, UUID currentLocationId) {}
        PieceRow pieceRow = jdbc.query(FIND_PIECE_STATUS,
            rs -> rs.next() ? new PieceRow(rs.getString(1), rs.getObject(2, UUID.class)) : null,
            pieceId, tenantId);
        if (pieceRow == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);   // flexible labeling v1: tag it first
        PieceStatus current = PieceStatus.fromDb(pieceRow.status());
        if (current != PieceStatus.ON_HOLD) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Piece must be on_hold to unhold (current: " + current.db + ")");
        }
        UUID currentLocationId = pieceRow.currentLocationId();

        String holdEventIdRaw = jdbc.query(
            "SELECT metadata->>'hold_event_id' FROM piece_events " +
            "WHERE piece_id = ? AND tenant_id = ? AND event_type = 'held' " +
            "  AND to_status = 'on_hold'::piece_status " +
            "ORDER BY occurred_at DESC, id DESC LIMIT 1",
            rs -> rs.next() ? rs.getString(1) : null,
            pieceId, tenantId);
        if (holdEventIdRaw == null) {
            throw new IllegalStateException(
                "on_hold piece " + pieceId + " has no matching 'held' event with hold_event_id");
        }
        UUID holdEventId = UUID.fromString(holdEventIdRaw);

        // +1 ONLY when the hold's departure reached Shopify (PieceShopifyRules.departureReached — the
        // hold_enter applied, or the hold predates the seed); an unsent hold_enter is cancelled here.
        // Decided and claimed in this transaction, before the transition; sent after commit.
        Long claimId = shopifyInventory.claimPieceReturn(tenantId, "hold_exit", pieceId,
            pieceId + ":" + holdEventId);

        ledger.transition(pieceId, PieceStatus.ON_HOLD, PieceStatus.AVAILABLE, "unheld", actorUserId,
            new TransitionContext(null, null, null, null, null));
        pushAfterCommit(tenantId, claimId);

        auditService.record(actorUserId, "piece_unhold", "piece", pieceId,
            Map.of("holdEventId", holdEventId.toString()));
    }

    private static final Set<String> RESTORE_REASONS = Set.of("repaired", "mis_graded", "other");

    /**
     * D11 (approved 2026-10-10) — Back to good: damaged → available, manager+ only. Same guards as
     * adjustPiece (committed → PieceCommittedException, out_on_transfer → PieceOutOnTransferException);
     * only a damaged piece qualifies — destroyed and voided stay terminal. The piece event is 'adjusted'
     * with {reason, note, restore_event_id}; condition goes back to good. The Shopify write (reverse
     * damage move, or +1) is decided and claimed in this transaction — see
     * ShopifyInventoryService.claimPieceRestore — and sent after commit.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void restore(String pieceId, String reason, String note, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        if (!RESTORE_REASONS.contains(reason)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "reason must be one of: repaired, mis_graded, other");
        }
        if ("other".equals(reason) && (note == null || note.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "note is required when reason is 'other'");
        }

        String status = jdbc.query(FIND_PIECE_STATUS, rs -> rs.next() ? rs.getString(1) : null, pieceId, tenantId);
        if (status == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);   // flexible labeling v1: tag it first
        PieceStatus current = PieceStatus.fromDb(status);

        if (current == PieceStatus.RESERVED || current == PieceStatus.PACKED) {
            Map<String, Object> order = jdbc.query(FIND_COMMITTED_ORDER,
                rs -> rs.next()
                    ? Map.of("orderId", rs.getObject("order_id"),
                             "orderNumber", rs.getString("order_number"))
                    : null,
                pieceId, tenantId);
            throw new PieceCommittedException(
                order != null ? (UUID) order.get("orderId") : null,
                order != null ? (String) order.get("orderNumber") : null);
        }
        if (current == PieceStatus.OUT_ON_TRANSFER) {
            UUID blockingTransferId = jdbc.query(
                "SELECT transfer_id FROM transfer_pieces WHERE piece_id = ? AND tenant_id = ? AND outcome IS NULL LIMIT 1",
                rs -> rs.next() ? rs.getObject("transfer_id", UUID.class) : null,
                pieceId, tenantId);
            throw new PieceOutOnTransferException(blockingTransferId);
        }
        if (current != PieceStatus.DAMAGED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only a damaged piece can go back to good (current: " + current.db + ")");
        }
        // B3 (2026-12-01): a damaged piece a one-way move took to another location goes back to good only at the main
        // warehouse — through Bring back (whose reconcile makes Back to good's decision). Here it would become
        // 'available' at a location nothing picks from.
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT " + TransferService.movedDamagedHereSql("p") + " FROM pieces p WHERE p.id = ? AND p.tenant_id = ?",
                Boolean.class, pieceId, tenantId))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This damaged piece is at another location — bring it back to your main warehouse first (Transfers → Bring back).");
        }

        String restoreEventId = UUID.randomUUID().toString();
        Long claimId = shopifyInventory.claimPieceRestore(tenantId, pieceId, restoreEventId);

        ledger.transition(pieceId, PieceStatus.DAMAGED, PieceStatus.AVAILABLE, "adjusted", actorUserId,
            new TransitionContext(null, null, null, null,
                buildMeta(reason, note, Map.of("restore_event_id", restoreEventId))));
        jdbc.update("UPDATE pieces SET condition = 'good' WHERE id = ? AND tenant_id = ?", pieceId, tenantId);
        // A piece graded damaged on return still holds its order's 'packed' allocation (markDamaged keeps it).
        // Back on the shelf it must be free, exactly as ReturnService.restock() leaves a restocked piece: the
        // ledger transition above already cleared current_order_id; release the allocation, or
        // FulfillService.scan()'s ALREADY_RESERVED guard refuses this piece for every new order. The returned
        // order keeps showing it (OrderController.ORDER_PIECES_SQL reads its return_received event). After the
        // Shopify claim above, which is unchanged.
        jdbc.update(
            "UPDATE allocations SET status = 'released' " +
            "WHERE piece_id = ? AND tenant_id = ? AND status IN ('active','packed')",
            pieceId, tenantId);
        pushAfterCommit(tenantId, claimId);

        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("from",   "damaged");
        auditMeta.put("to",     "available");
        auditMeta.put("reason", reason);
        auditMeta.put("restoreEventId", restoreEventId);
        if (note != null && !note.isBlank()) auditMeta.put("note", note);
        auditService.record(actorUserId, "piece_restore", "piece", pieceId, auditMeta);
    }

    /** The reason recorded on a Lookup sale. The mockup has no reason picker (note only) — one code. */
    static final String SOLD_REASON = "sold_offline";

    /**
     * C1 (2026-10-25) — Sold: a piece sold outside Shopify (in person, Instagram, a bazar), available →
     * sold, event 'sold_offline' with {reason, note?, sold_event_id}. Owner / manager only (controller).
     * Same guards as the other Lookup actions: untagged → refused; reserved / packed →
     * PieceCommittedException (release it from its order first, releaseForAdjust); out_on_transfer →
     * PieceOutOnTransferException; anything but available → 409.
     *
     * Shopify: −1 at the Traced Main Warehouse, once (pushPieceSold — a named decrement), decided by
     * PieceShopifyRules.countedAtMain and claimed in THIS transaction before the transition (keyed
     * piece:sold_event_id); a "no" is recorded as a skipped claim with its reason. Sent after commit.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void markSold(String pieceId, String note, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        String status = jdbc.query(FIND_PIECE_STATUS, rs -> rs.next() ? rs.getString(1) : null, pieceId, tenantId);
        if (status == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);   // flexible labeling v1: tag it first
        PieceStatus current = PieceStatus.fromDb(status);

        if (current == PieceStatus.RESERVED || current == PieceStatus.PACKED) {
            Map<String, Object> order = jdbc.query(FIND_COMMITTED_ORDER,
                rs -> rs.next()
                    ? Map.of("orderId", rs.getObject("order_id"),
                             "orderNumber", rs.getString("order_number"))
                    : null,
                pieceId, tenantId);
            throw new PieceCommittedException(
                order != null ? (UUID) order.get("orderId") : null,
                order != null ? (String) order.get("orderNumber") : null);
        }
        if (current == PieceStatus.OUT_ON_TRANSFER) {
            UUID blockingTransferId = jdbc.query(
                "SELECT transfer_id FROM transfer_pieces WHERE piece_id = ? AND tenant_id = ? AND outcome IS NULL LIMIT 1",
                rs -> rs.next() ? rs.getObject("transfer_id", UUID.class) : null,
                pieceId, tenantId);
            throw new PieceOutOnTransferException(blockingTransferId);
        }
        if (current != PieceStatus.AVAILABLE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Piece must be available to mark sold (current: " + current.db + ")");
        }

        String soldEventId = UUID.randomUUID().toString();
        Long claimId = shopifyInventory.claimPieceDeparture(tenantId, "piece_sold", pieceId,
            pieceId + ":" + soldEventId);

        ledger.transition(pieceId, PieceStatus.AVAILABLE, PieceStatus.SOLD, "sold_offline", actorUserId,
            new TransitionContext(null, null, null, null,
                buildMeta(SOLD_REASON, note, Map.of("sold_event_id", soldEventId))));
        pushAfterCommit(tenantId, claimId);

        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("from",   "available");
        auditMeta.put("to",     "sold");
        auditMeta.put("reason", SOLD_REASON);
        auditMeta.put("soldEventId", soldEventId);
        if (note != null && !note.isBlank()) auditMeta.put("note", note);
        auditService.record(actorUserId, "piece_sold", "piece", pieceId, auditMeta);
    }

    /** The piece's latest move INTO sold was a Lookup sale (event sold_offline) — the only sale
     *  "Not sold" may reverse. A transfer's off-book sale (sold_offbook) is never reversible here. */
    static boolean isLookupSale(JdbcTemplate jdbc, UUID tenantId, String pieceId) {
        String eventType = jdbc.query(
            "SELECT event_type FROM piece_events WHERE piece_id = ? AND tenant_id = ? " +
            "  AND to_status = 'sold'::piece_status ORDER BY occurred_at DESC, id DESC LIMIT 1",
            rs -> rs.next() ? rs.getString(1) : null, pieceId, tenantId);
        return "sold_offline".equals(eventType);
    }

    /**
     * C1 — Not sold: reverses a Lookup Sold (sold → available, event 'not_sold'). Owner / manager only.
     * Refused (409) for any sold piece whose sale was not a Lookup sold_offline — a transfer's off-book
     * sale stays sold.
     *
     * Shopify: +1 ONLY when the sale's −1 actually reached Shopify — PieceShopifyRules.departureReached,
     * the same rule as Found it (the piece_sold claim applied, or the sale predates the seed); an unsent
     * piece_sold claim is cancelled here. Claimed in this transaction before the transition (keyed
     * piece:restore_event_id); sent after commit.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void markNotSold(String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        String status = jdbc.query(FIND_PIECE_STATUS, rs -> rs.next() ? rs.getString(1) : null, pieceId, tenantId);
        if (status == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }
        UntaggedPieces.refuse(jdbc, tenantId, pieceId);
        PieceStatus current = PieceStatus.fromDb(status);
        if (current != PieceStatus.SOLD) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Piece must be sold to mark it not sold (current: " + current.db + ")");
        }
        if (!isLookupSale(jdbc, tenantId, pieceId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only a piece marked sold in Lookup can be marked not sold");
        }

        String restoreEventId = UUID.randomUUID().toString();
        Long claimId = shopifyInventory.claimPieceReturn(tenantId, "piece_sold_return", pieceId,
            pieceId + ":" + restoreEventId);

        // 123ru7v2cc0 commit 2: the piece is back in stock where it is — its current location, else the main warehouse.
        ledger.transition(pieceId, PieceStatus.SOLD, PieceStatus.AVAILABLE, "not_sold", actorUserId,
            new TransitionContext(null, null, PieceEventLocation.currentOrMain(jdbc, tenantId, pieceId), null,
                buildMeta(SOLD_REASON, null, Map.of("restore_event_id", restoreEventId))));
        pushAfterCommit(tenantId, claimId);

        auditService.record(actorUserId, "piece_not_sold", "piece", pieceId,
            Map.of("from", "sold", "to", "available", "restoreEventId", restoreEventId));
    }

    /**
     * Release a reserved/packed piece from its order so it can subsequently be adjusted.
     *
     * Uses the same transition+allocation-release steps as FulfillService.unscan()
     * (active/reserved) and FulfillService.unpackPiece() (packed), but without the
     * order-level guards those methods enforce (lock ownership, cancel_requested_at).
     * Emits "unreserved" or "unpacked" event to maintain phraseKey consistency.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void releaseForAdjust(String pieceId, UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        List<Map<String, Object>> rows = jdbc.queryForList(FIND_ACTIVE_ALLOC, pieceId, tenantId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Piece has no active or packed allocation — nothing to release");
        }

        // C2 (approved 2026-10-28): a piece reserved to a Lookup exchange is freed only by that exchange's Cancel
        // exchange — releasing it here would leave the request and its replacement order holding nothing.
        Map<String, Object> exchange = com.traceability.portal.LookupExchangeService.reservedTo(jdbc, tenantId, pieceId);
        if (exchange != null) {
            throw com.traceability.portal.LookupExchangeException.reservedToExchange((String) exchange.get("reference"));
        }

        Map<String, Object> alloc = rows.get(0);
        UUID   allocId     = (UUID) alloc.get("id");
        UUID   orderId     = (UUID) alloc.get("order_id");
        String allocStatus = (String) alloc.get("alloc_status");

        boolean isActive = "active".equals(allocStatus);
        PieceStatus from      = isActive ? PieceStatus.RESERVED : PieceStatus.PACKED;
        String      eventType = isActive ? "unreserved"          : "unpacked";

        ledger.transition(pieceId, from, PieceStatus.AVAILABLE, eventType, actorUserId,
            new TransitionContext(orderId, null, null, null, null));

        jdbc.update("UPDATE allocations SET status = 'released' WHERE id = ?", allocId);

        auditService.record(actorUserId, "piece_release_for_adjust", "piece", pieceId,
            Map.of("from", from.db, "orderId", orderId.toString()));
    }

    /** A queued piece claim is sent once this transaction commits — never before, never on rollback. */
    private void pushAfterCommit(UUID tenantId, Long claimId) {
        if (claimId == null) return;
        ShopifyInventoryService.afterCommit(() -> shopifyInventory.pushPieceClaim(tenantId, claimId));
    }

    private String buildMeta(String reason, String note) {
        return buildMeta(reason, note, Map.of());
    }

    private String buildMeta(String reason, String note, Map<String, Object> extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reason", reason);
        if (note != null && !note.isBlank()) m.put("note", note);
        m.putAll(extra);
        try {
            return mapper.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize metadata", e);
        }
    }
}
