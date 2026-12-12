package com.traceability.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.integrations.shopify.ShopifyAdjustFailedException;
import com.traceability.integrations.shopify.ShopifyAmbiguousException;
import com.traceability.integrations.shopify.ShopifyException;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyMainLevelInactiveException;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * FR-17 v2 — Shopify inventory increment-only live sync.
 *
 * Entry points are @Async so they never block the calling HTTP thread.
 * TenantContext.runAs(tenantId, ...) is the OUTER wrapper inside every async method —
 * the ThreadLocal does not propagate across thread boundaries so it must be set
 * explicitly on the new thread.
 *
 * LIVE MODE: every call here issues a real Shopify mutation. There is no shadow mode
 * anymore. shopify_inventory_adjustments is now a CLAIM-before-call table, not a
 * check-then-insert audit log: a row is INSERTed with status='pending' (or reclaimed from
 * 'failed') BEFORE Shopify is ever called, gated by the UNIQUE(trigger_type, trigger_id,
 * variant_id, location_id) constraint from V48 — that INSERT, not a prior SELECT, is the
 * actual concurrency guard (see claim()). The row is then updated to 'applied' or 'failed'
 * after the Shopify call returns (see markResult()), in its own transaction so no DB
 * transaction is ever held open across the HTTP call.
 *
 * INVARIANT (never relax without explicit approval — FR-17 v2, CLAUDE.md):
 *   Traced NEVER writes absolute on_hand (inventorySetOnHandQuantities is FORBIDDEN — never
 *   called anywhere in this codebase). As of FR-21 §7 (extended 2026-08-23 for FR-13.x),
 *   decrements are sanctioned ONLY through a named, closed set of dedicated gateway methods —
 *   this class's void/hold-enter triggers below, plus stock-take write-off (a separate class,
 *   StockTakeReconciliationService/StockTakeShopifyPushJob) — never a shared decrement helper.
 *   Write shapes used here, all targeting the Traced Main Warehouse GID only:
 *     - inventoryAdjustQuantities with a POSITIVE delta (triggers 1, 2, hold_exit).
 *     - inventoryMoveQuantities available->damaged (trigger 3).
 *     - pushVoidCorrection / pushHoldEnter / pushExchangeDispatch — dedicated single-attempt
 *       NEGATIVE-delta gateway methods (FR-13.x, Step 5a; see CLAUDE.md FR-21 §7 extension for
 *       the full named set).
 *   Trigger 1: receiving session close                → +N per variant.
 *   Trigger 2: return inspection → AVAILABLE           → +1 per piece.
 *              (return_pending_inspection → damaged does nothing — no call here.)
 *   Trigger 3: a currently-sellable piece damaged      → move 1 unit available->damaged.
 *   Trigger void_correction: available->voided piece   → -1, CONDITIONAL on the piece's
 *              originating receiving increment having actually applied; skipped (not failed)
 *              otherwise — the count is already correct.
 *   Trigger hold_enter: available->on_hold piece        → -1, scoped per hold-cycle (piece_id +
 *              hold_event_id), not just piece_id — a piece can be held/released/held again.
 *   Trigger hold_exit: on_hold->available piece          → +1 via the EXISTING positive path
 *              (applyIncrementAdjustment) — not a decrement, needs no new gateway method.
 *   on_hold->damaged|lost|destroyed makes NO Shopify call — the piece already left the
 *              sellable pool at hold_enter; a second decrement here would double-count.
 *   Trigger exchange_dispatch (Step 5a, approved 2026-09-26): a replacement piece of an
 *              INTERNAL exchange order ('internal:exchange:%' + its exchanges row) first leaves
 *              Traced custody (packed/awaiting_pickup → with_courier or delivered) → -1, once per
 *              piece (trigger_id = piece_id). Those orders never exist in Shopify, so Shopify
 *              never saw the sale. If the replacement later comes back and is restocked, trigger
 *              2's +1 nets it to zero.
 *   No other courier/loss/order-driven decrement trigger — Shopify owns those.
 *
 * PIECE SYNC (Lookup adjustments ↔ Shopify, approved 2026-10-10 — supersedes the per-trigger notes
 * above for void_correction / hold_enter / hold_exit / damage_move): every per-piece Lookup write is a
 * claim on this table, decided by PieceShopifyRules (countedAtMain for a departure, departureReached
 * for a return), written 'queued' or 'skipped' + skip_reason INSIDE the adjust transaction and sent ONCE
 * after commit by pushPieceClaimNow — classified like the transfer push; failed_ambiguous is never
 * re-sent; the sweep re-sends definite failures (≤ 5 attempts). Adds piece_write_off (−1,
 * pushPieceWriteOff — the sixth named decrement), piece_write_off_return (+1, Found it), and Back to
 * good: damage_restore (move damaged → available) or damaged_restore_increment (+1). Lookup "Sold" (C1,
 * 2026-10-25): piece_sold (−1, pushPieceSold — the seventh named decrement, keyed piece:sold_event_id,
 * decided by countedAtMain) and piece_sold_return (+1, Not sold — only when the piece_sold −1 applied,
 * decided by departureReached like Found it).
 *
 * LOCATION-TARGET GUARD: the Shopify locationGid used in every mutation call is read
 * directly off the SAME location row that passed the is_fulfillment=true AND
 * shopify_sync_status='linked' checks for the triggering event — there is no code path
 * that resolves one location's eligibility and then uses a different location's GID.
 * A non-fulfillment (or unlinked) triggering location never reaches the Shopify call at all.
 */
@Service
public class ShopifyInventoryService {

    /**
     * Units of variant {@code v} Shopify restocked AT THE TRACED MAIN location for order {@code <alias>} (V212, S1b):
     * GREATEST(refund restock lines, RESTOCKED dispositions of the order's mirrored returns) — one unit returned with
     * refund AND restock in one step carries both records (dev store, 2026-11-05), so they are never summed. A restock
     * naming another Shopify location never blocks Traced's +1 at Main; one with no location still counts (V201).
     * Needs the variant aliased {@code v}. The ONE expression — the restock guards here (return inspection, Back to
     * good, Receiving of a returned unit) and ExceptionService.restocked_twice.
     */
    public static String shopifyRestockedAtMainSql(String orderAlias) {
        return "shopify_restocked_units(" + orderAlias + ".raw, " + orderAlias + ".tenant_id, " + orderAlias + ".id, " +
               "v.external_id, " + MAIN_LOCATION_GID_SQL.replace("<t>", orderAlias + ".tenant_id") + ")";
    }

    /** The tenant's Traced Main Warehouse Shopify location GID ({@code <t>} = the tenant expression), or NULL. */
    static final String MAIN_LOCATION_GID_SQL =
        "(SELECT ml.shopify_location_id FROM locations ml WHERE ml.tenant_id = <t> " +
        "   AND ml.is_fulfillment = true AND ml.shopify_location_id IS NOT NULL LIMIT 1)";

    /**
     * Units of one (order, variant) Traced already counted as returned: every restock-type claim row (applied, queued,
     * failed or skipped — a skip consumed one of Shopify's restocked units too) except the trigger being decided, plus
     * every unit of a FINALIZED Receiving line linked to that order at the main warehouse (V212) except the line being
     * decided. Parameters: tenant, order, variant, trigger_id to leave out, tenant, order, variant, receipt line to
     * leave out (NULL = none). The ONE count — both piece guards and the Receiving guard.
     */
    static final String TRACED_COUNTED_SQL =
        "(SELECT COUNT(*) FROM shopify_inventory_adjustments " +
        "  WHERE tenant_id = ? AND trigger_type IN ('return_inspection', 'damaged_restore_increment') " +
        "    AND source_order_id = ? AND variant_id = ? AND trigger_id <> ?) " +
        "+ (SELECT COALESCE(SUM(rl.quantity), 0) FROM receipt_lines rl " +
        "   JOIN receipts r ON r.id = rl.receipt_id AND r.tenant_id = rl.tenant_id " +
        "   JOIN locations l ON l.id = r.location_id AND l.tenant_id = r.tenant_id AND l.is_fulfillment " +
        "  WHERE rl.tenant_id = ? AND rl.return_order_id = ? AND rl.variant_id = ? AND r.status = 'finalized' " +
        "    AND rl.id IS DISTINCT FROM ?::uuid)";

    /** Claim status set by the initial seed (V123) — never retried, repushed or reclaimed. */
    public static final String SUPERSEDED_BY_SEED = "superseded_by_seed";

    private static final Logger log = LoggerFactory.getLogger(ShopifyInventoryService.class);

    private final JdbcTemplate         jdbc;
    private final TransactionTemplate  tx;
    private final ShopifyGateway       shopify;
    private final ShopifyTokenProvider tokenProvider;
    private final ObjectMapper         mapper;
    private final StoreRepository      storeRepository;
    private final InventoryItemIdService itemIds;

    /** The sweep sends a 'queued' piece claim only once it is this old — the after-commit push had its chance. */
    private long pieceQueuedMinAgeSeconds = 60;

    public ShopifyInventoryService(JdbcTemplate jdbc,
                                   PlatformTransactionManager txm,
                                   ShopifyGateway shopify,
                                   ShopifyTokenProvider tokenProvider,
                                   ObjectMapper mapper,
                                   StoreRepository storeRepository) {
        this.jdbc          = jdbc;
        this.tx            = new TransactionTemplate(txm);
        this.shopify       = shopify;
        this.tokenProvider = tokenProvider;
        this.mapper        = mapper;
        this.storeRepository = storeRepository;
        this.itemIds       = new InventoryItemIdService(jdbc, txm, shopify);
    }

    @Value("${traced.piece-sync.queued-min-age-seconds:60}")
    public void setPieceQueuedMinAgeSeconds(long seconds) {
        this.pieceQueuedMinAgeSeconds = seconds;
    }

    // ── Trigger 1: receiving session close ───────────────────────────────────

    /**
     * Called once ReceivingService.finalize()'s transaction has committed (registered through
     * {@link #afterCommit}) — the claim this creates never predates its pieces, which the initial
     * seed's claim cutoff relies on.
     * variantDeltaMap: variantId → total units received in this session.
     */
    @Async
    public CompletableFuture<Void> onReceivingSessionClose(UUID tenantId, UUID sessionId,
                                                           UUID locationId, Map<UUID, Integer> variantDeltaMap) {
        TenantContext.runAs(tenantId, () -> {
            try {
                processReceivingSession(sessionId, locationId, variantDeltaMap);
            } catch (Exception e) {
                log.error("Shopify inventory sync failed: trigger=receiving_session session={}", sessionId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    // ── Trigger 2: return inspection → AVAILABLE ────────────────────────────

    /**
     * Called once ReturnService.restock()'s transaction has committed ({@link #afterCommit}) —
     * piece transitioned to AVAILABLE.
     * Damaged pieces are NOT routed here (guard is in ReturnService.markDamaged()).
     */
    @Async
    public CompletableFuture<Void> onReturnInspectionAvailable(UUID tenantId, String pieceId, UUID locationId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                processReturnInspection(pieceId, locationId);
            } catch (Exception e) {
                log.error("Shopify inventory sync failed: trigger=return_inspection piece={}", pieceId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    // ── Piece sync (Lookup adjustments ↔ Shopify, 2026-10-10, D3/D7) ─────────

    /**
     * Claim-before-call for a piece LEAVING the sellable pool — void_correction (−1), hold_enter (−1),
     * damage_move (available → damaged). Runs in the CALLER's transaction (the one that writes the
     * piece event), before the transition: PieceShopifyRules.countedAtMain decides, and the claim row
     * is written 'queued' (send it after commit — see {@link #pushPieceClaim}) or 'skipped' with its
     * reason. Returns the claim id to push, or null when nothing is to be sent.
     */
    public Long claimPieceDeparture(UUID tenantId, String triggerType, String pieceId, String triggerId) {
        if (!PieceShopifyRules.DEPARTURE_TRIGGERS.contains(triggerType)) {
            throw new IllegalArgumentException("not a piece departure trigger: " + triggerType);
        }
        PieceShopifyRules.Verdict v = PieceShopifyRules.countedAtMain(jdbc, tenantId, pieceId);
        int delta = "damage_move".equals(triggerType) ? 0 : -1;
        return insertPieceClaim(tenantId, pieceId, v, delta, triggerType, triggerId);
    }

    /**
     * Claim-before-call for a piece coming BACK to available — hold_exit (+1). Same transaction rule
     * as {@link #claimPieceDeparture}, called before the transition: PieceShopifyRules.departureReached
     * decides (and cancels the departure claim if it was never sent).
     */
    public Long claimPieceReturn(UUID tenantId, String triggerType, String pieceId, String triggerId) {
        if (!"hold_exit".equals(triggerType) && !"piece_write_off_return".equals(triggerType)
                && !"piece_sold_return".equals(triggerType)) {
            throw new IllegalArgumentException("not a piece return trigger: " + triggerType);
        }
        PieceShopifyRules.Verdict v = PieceShopifyRules.departureReached(jdbc, tenantId, pieceId);
        return insertPieceClaim(tenantId, pieceId, v, 1, triggerType, triggerId);
    }

    /**
     * Back to good (D11) — damaged → available, claimed in the caller's transaction before the
     * transition, keyed piece:restore_event_id. departureReached decides the write:
     *   the damage move applied → damage_restore (move damaged → available, on_hand unchanged);
     *   the damage never reached Shopify's available count — damaged at return inspection (never
     *   restocked), or damaged before the seed, or after a hold whose −1 applied → +1
     *   (damaged_restore_increment); return-inspection damage goes through the same Shopify-refund
     *   double-count guard as a restock;
     *   anything else → a skipped row (failed / skipped damage move: Shopify still counts it).
     */
    public Long claimPieceRestore(UUID tenantId, String pieceId, String restoreEventId) {
        String triggerId = pieceId + ":" + restoreEventId;
        PieceShopifyRules.Verdict v = PieceShopifyRules.departureReached(jdbc, tenantId, pieceId);
        if (v.write() && "damage_move".equals(v.via())) {
            return insertPieceClaim(tenantId, pieceId, v, 0, "damage_restore", triggerId);
        }
        if (v.write() && "inspection".equals(v.via())) {
            return claimInspectionRestore(tenantId, pieceId, v, triggerId);
        }
        // Not written: the skipped row is a damaged_restore_increment (the +1 Back to good would have sent).
        return insertPieceClaim(tenantId, pieceId, v, 1, "damaged_restore_increment", triggerId);
    }

    /**
     * Case (a) — a piece damaged at return inspection: Shopify never counted it back, so Back to good is
     * +1 — unless the merchant already restocked it through a Shopify refund. The SAME guard as a
     * restock (processReturnInspection): per (order, variant) advisory lock; while the order's refund
     * restocks of the variant outnumber the units Traced already counted for it (restocks and earlier
     * inspection restores), record 'skipped_shopify_restocked' and send nothing. A refund restock that
     * arrives after Traced's +1 raises restocked_twice (ExceptionService counts both trigger types).
     */
    private Long claimInspectionRestore(UUID tenantId, String pieceId, PieceShopifyRules.Verdict v, String triggerId) {
        UUID variantId = jdbc.queryForObject(
            "SELECT variant_id FROM pieces WHERE id = ? AND tenant_id = ?", UUID.class, pieceId, tenantId);
        // The order it came back from: the piece's current order, else its latest event naming one.
        // S3c: a shadow order's restock is counted on its ORIGINAL order (ShopifyShadowOrders.restockOrderId).
        UUID orderId = ShopifyShadowOrders.restockOrderId(jdbc, tenantId, jdbc.query(
            "SELECT COALESCE(p.current_order_id, (SELECT e.order_id FROM piece_events e " +
            "    WHERE e.piece_id = p.id AND e.tenant_id = p.tenant_id AND e.order_id IS NOT NULL " +
            "    ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1)) " +
            "FROM pieces p WHERE p.id = ? AND p.tenant_id = ?",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, pieceId, tenantId));
        if (orderId != null) {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> null, "restock:" + tenantId + ":" + orderId + ":" + variantId);
            Map<String, Object> counts = jdbc.queryForMap(
                "SELECT COALESCE((SELECT " + shopifyRestockedAtMainSql("o") + " " +
                "                 FROM orders o, variants v " +
                "                 WHERE o.id = ? AND o.tenant_id = ? AND v.id = ? AND v.tenant_id = ?), 0) AS shopify_units, " +
                "       " + TRACED_COUNTED_SQL + " AS traced_units",
                orderId, tenantId, variantId, tenantId, tenantId, orderId, variantId, triggerId,
                tenantId, orderId, variantId, null);
            long shopifyUnits = ((Number) counts.get("shopify_units")).longValue();
            long tracedUnits  = ((Number) counts.get("traced_units")).longValue();
            if (shopifyUnits > tracedUnits) {
                if (isReviewFixtureVariant(tenantId, variantId, "damaged_restore_increment", triggerId)) return null;
                jdbc.update(
                    "INSERT INTO shopify_inventory_adjustments " +
                    "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, " +
                    " skip_reason, error, source_order_id) " +
                    "VALUES (?, ?, ?, ?, 1, 'damaged_restore_increment', ?, ?::jsonb, 'skipped_shopify_restocked', ?, ?, ?) " +
                    "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO NOTHING",
                    tenantId, UUID.randomUUID(), variantId, v.locationId(), triggerId,
                    mapper.createObjectNode().put("piece_id", pieceId).put("delta", 1).put("via", "inspection").toString(),
                    PieceShopifyRules.SHOPIFY_RESTOCKED,
                    "Already restocked in Shopify by a refund or a return (" + shopifyUnits + " unit(s) restocked, "
                        + tracedUnits + " counted by Traced before this one) — nothing sent", orderId);
                log.info("Back to good +1 skipped — the merchant already restocked this unit in Shopify (refund or return) " +
                         "(piece={} order={} variant={})", pieceId, orderId, variantId);
                return null;
            }
        }
        Long id = insertPieceClaim(tenantId, pieceId, v, 1, "damaged_restore_increment", triggerId);
        if (orderId != null) {
            jdbc.update("UPDATE shopify_inventory_adjustments SET source_order_id = ? " +
                "WHERE tenant_id = ? AND trigger_type = 'damaged_restore_increment' AND trigger_id = ?",
                orderId, tenantId, triggerId);
        }
        return id;
    }

    /**
     * A stock-take write-off left out of the session's push because its arrival hadn't reached Shopify (drift fix,
     * 2026-10-30): its own piece_write_off claim, 'skipped' with that reason, keyed piece:stock_take:session — in the
     * finalize transaction. ArrivalRevisit flips it to 'queued' once the arrival applies (pushPieceWriteOff then).
     */
    public void claimStockTakeWriteOffSkip(UUID tenantId, String pieceId, UUID sessionId, PieceShopifyRules.Verdict arrival) {
        if (arrival.write()) throw new IllegalArgumentException("only a skipped arrival is claimed here");
        insertPieceClaim(tenantId, pieceId, arrival, -1, "piece_write_off",
            PieceShopifyRules.stockTakeWriteOffKey(pieceId, sessionId));
    }

    /** Sends one piece claim after its transaction committed (registered via {@link #afterCommit}). */
    @Async
    public CompletableFuture<Void> pushPieceClaim(UUID tenantId, long claimId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                pushPieceClaimNow(tenantId, claimId, false);
            } catch (Exception e) {
                log.error("Shopify piece sync push failed unexpectedly claim={}", claimId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    // ── Trigger 4: a piece found in a stock take (+1) ───────────────────────────

    /**
     * Called once stock-take finalize's lost → available transition has committed
     * ({@link #afterCommit}) — only for a piece whose earlier stock-take write-off was pushed to
     * Shopify (StockTakeReconciliationService decides; see foundIncrementEligible there). +1 at the
     * Traced location through the same claim path as every increment (approved 2026-10-01 as the
     * fourth increment trigger). trigger_id = piece + session, so a piece found again in a later
     * count claims its own row.
     */
    @Async
    public CompletableFuture<Void> onStockTakeFound(UUID tenantId, String pieceId, UUID sessionId, UUID locationId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                UUID variantId = resolveVariantForPiece(pieceId);
                if (variantId == null) {
                    log.warn("Shopify inventory sync: piece not found piece={}", pieceId);
                    return;
                }
                applyIncrementAdjustment(UUID.randomUUID(), variantId, locationId, 1,
                    "stock_take_found", pieceId + ":" + sessionId, "correction");
            } catch (Exception e) {
                log.error("Shopify inventory sync failed: trigger=stock_take_found piece={}", pieceId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    // ── Trigger: a piece back at the main warehouse from a transfer (+1) — Issue 2 ──

    /**
     * Called once TransferService.reconcileScanBack()'s "came back good" transition has committed:
     * the piece is available at the main warehouse again. +1 there through the existing increment
     * path (trigger 'transfer_return', key piece_id:transfer_id) — ONLY when its departure left
     * Shopify's count (TransferShopifySync.RETURN_COUNTED_SQL: the outbound transfer's decrement was
     * pushed for it, or it left before the initial seed). Mode 'leave', a skipped / failed / ambiguous
     * send → Shopify still counts it → no write.
     */
    @Async
    public CompletableFuture<Void> onTransferReturn(UUID tenantId, String pieceId, UUID transferId, UUID locationId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                processTransferReturn(pieceId, transferId, locationId);
            } catch (Exception e) {
                log.error("Shopify inventory sync failed: trigger=transfer_return piece={}", pieceId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    private void processTransferReturn(String pieceId, UUID transferId, UUID locationId) {
        UUID tenantId = TenantContext.require();
        // The transfer that took the piece OUT of the main warehouse: this round trip itself, or —
        // for a bring-back — the latest permanent move that relocated it.
        Boolean counted = tx.execute(st -> jdbc.query(
            "SELECT " + TransferShopifySync.RETURN_COUNTED_SQL + " AS counted " +
            "FROM transfers t_in " +
            "JOIN transfer_pieces tp_out ON tp_out.piece_id = ? AND tp_out.tenant_id = t_in.tenant_id " +
            "JOIN transfers t_out ON t_out.id = tp_out.transfer_id " +
            "WHERE t_in.id = ? AND t_in.tenant_id = ? " +
            "  AND ((t_in.transfer_mode = 'round_trip' AND t_out.id = t_in.id) " +
            "    OR (t_in.transfer_mode = 'relocate_return' AND t_out.transfer_mode = 'relocate_out' " +
            "        AND tp_out.outcome = 'relocated' AND t_out.created_at <= t_in.created_at)) " +
            "  AND (tp_out.from_location_id IS NULL OR tp_out.from_location_id = ?) " +
            "ORDER BY t_out.created_at DESC, t_out.id DESC LIMIT 1",
            rs -> rs.next() && rs.getBoolean("counted"),
            pieceId, transferId, tenantId, locationId));
        if (!Boolean.TRUE.equals(counted)) {
            log.info("Transfer return +1 not needed — Shopify still counts piece {} (transfer {})", pieceId, transferId);
            return;
        }
        UUID variantId = resolveVariantForPiece(pieceId);
        if (variantId == null) return;
        applyIncrementAdjustment(UUID.randomUUID(), variantId, locationId, 1,
            "transfer_return", pieceId + ":" + transferId, "movement_received");
    }

    // ── Trigger: a plan-held piece released after an upgrade (+1) — Kashier S7b ──

    /**
     * Called after the restore transaction that moved a piece plan_held → available has committed, ONLY for a piece
     * whose hold reached Shopify (PlanHoldShopifySync.releaseVerdict PUSHED — decided in that transaction): +1 at the
     * Traced Main Warehouse through the existing increment path (trigger 'plan_release', key piece_id:keep_run_id,
     * retried by IncrementRetryJob). Approved 2026-12-05 (Q11).
     */
    @Async
    public CompletableFuture<Void> onPlanRelease(UUID tenantId, String pieceId, UUID keepRunId, UUID locationId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                UUID variantId = resolveVariantForPiece(pieceId);
                if (variantId == null || locationId == null) return;
                applyIncrementAdjustment(UUID.randomUUID(), variantId, locationId, 1,
                    "plan_release", pieceId + ":" + keepRunId, "correction");
            } catch (Exception e) {
                log.error("Shopify inventory sync failed: trigger=plan_release piece={}", pieceId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    // ── Trigger: Step 5a exchange dispatch (named decrement set — CLAUDE.md) ──

    /**
     * True for the first move of a piece out of Traced custody: packed / awaiting_pickup →
     * with_courier (pickup handover, or Bosta "picked up") or straight to delivered (Bosta
     * reported the doorstep swap before any pickup event). The two writers
     * (PickupSessionService.closeSession, BostaWebhookJob.applyMappedState) call this only
     * after a ledger transition actually happened — never on their "already there" branches.
     */
    public static boolean leavesCustody(PieceStatus from, PieceStatus to) {
        return (from == PieceStatus.PACKED || from == PieceStatus.AWAITING_PICKUP)
            && (to == PieceStatus.WITH_COURIER || to == PieceStatus.DELIVERED);
    }

    /**
     * Runs {@code action} once the current transaction commits, or right away when no
     * transaction is active (the ledger's own transaction has already committed). A rolled-back
     * transition never reaches Shopify.
     */
    public static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else {
            action.run();
        }
    }

    /**
     * Step 5a — called (after commit) when a piece first leaves Traced custody. Decrements
     * Shopify by 1 only when the piece is the replacement of an internal exchange order:
     * allocated (active/packed) to an order with external_id 'internal:exchange:%' that an
     * exchanges row names as its outbound_order_id (Bosta) or an exchange request names as its
     * replacement_order_id (generic, G4b amendment 2026-10-21), and the piece's current location is a
     * fulfillment location. Anything else — a Shopify order, a demo order, an internal order no one
     * names — is a silent no-op.
     */
    @Async
    public CompletableFuture<Void> onExchangeReplacementDispatched(UUID tenantId, String pieceId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                processExchangeDispatch(pieceId, null);
            } catch (Exception e) {
                log.error("Shopify inventory sync failed: trigger=exchange_dispatch piece={}", pieceId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    private record DispatchRow(UUID variantId, UUID locationId) {}

    /** R4c — optional (unit tests build this service without it). */
    private com.traceability.portal.ShopifyExchangeHoldDispatch exchangeHoldDispatch;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setExchangeHoldDispatch(com.traceability.portal.ShopifyExchangeHoldDispatch d) {
        this.exchangeHoldDispatch = d;
    }

    /** {@code storedLocationId}: the re-push path passes the location of the original attempt. */
    private void processExchangeDispatch(String pieceId, UUID storedLocationId) {
        UUID tenantId = TenantContext.require();
        UUID batchId = UUID.randomUUID();

        // The live trigger needs the piece's current allocation (active/packed). A re-push may
        // run after the replacement came back and was restocked (allocation released) — the
        // original departure still happened, so any allocation to the internal order counts.
        String allocationStatuses = storedLocationId == null ? "('active', 'packed')" : "('active', 'packed', 'released')";
        DispatchRow row = tx.execute(status -> jdbc.query(
            "SELECT p.variant_id, p.current_location_id FROM pieces p " +
            "WHERE p.id = ? AND p.tenant_id = ? " +
            "  AND EXISTS (SELECT 1 FROM allocations a " +
            "              JOIN order_items oi ON oi.id = a.order_item_id " +
            "              JOIN orders o ON o.id = oi.order_id AND o.tenant_id = p.tenant_id " +
            "              WHERE a.piece_id = p.id AND a.status IN " + allocationStatuses +
            "                AND o.external_id LIKE 'internal:exchange:%' " +
            // G4b amendment (approved 2026-10-21): the internal order must be NAMED as a replacement — by an
            // exchanges row (Bosta, unchanged) or by an exchange request's replacement_order_id (generic). Never
            // the bare prefix: a stray internal order no one names never decrements.
            "                AND (EXISTS (SELECT 1 FROM exchanges e WHERE e.outbound_order_id = o.id AND e.tenant_id = o.tenant_id) " +
            "                  OR EXISTS (SELECT 1 FROM return_requests rr WHERE rr.replacement_order_id = o.id " +
            "                               AND rr.tenant_id = o.tenant_id AND rr.type = 'exchange')))",
            rs -> rs.next() ? new DispatchRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)) : null,
            pieceId, tenantId));
        if (row == null) return;   // not an internal exchange replacement — nothing to do

        // R4c: a held exchange's replacement left — its exchange line is fulfilled in Shopify (live path only).
        if (storedLocationId == null && exchangeHoldDispatch != null) {
            try {
                exchangeHoldDispatch.onLeft(tenantId, pieceId);
            } catch (RuntimeException e) {
                log.warn("R4 exchange dispatch nudge failed piece={} cause={}", pieceId, e.getClass().getSimpleName());
            }
        }

        UUID locationId = storedLocationId != null ? storedLocationId : row.locationId();
        if (locationId == null || !isFulfillmentLocation(tenantId, locationId, "exchange_dispatch", pieceId)) {
            return;
        }

        ObjectNode initialPayload = mapper.createObjectNode().put("reason", "exchange_dispatch").put("delta", -1);

        // Finding 2 (2026-11-04): the replacement of a Shopify-native exchange — Shopify already counts the unit on
        // its own exchange line, so a −1 here would take it out twice. Recorded 'skipped', never sent, no alert.
        // Checked first, so the reason is this one and not an arrival / hold outcome.
        if (Boolean.TRUE.equals(tx.execute(st ->
                ShopifyNativeExchange.isReplacement(jdbc, tenantId, pieceId, storedLocationId != null)))) {
            tx.execute(st -> jdbc.update(
                "INSERT INTO shopify_inventory_adjustments " +
                "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, skip_reason) " +
                "VALUES (?, ?, ?, ?, -1, 'exchange_dispatch', ?, ?::jsonb, 'skipped', ?) " +
                "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO UPDATE " +
                "  SET status = 'skipped', skip_reason = EXCLUDED.skip_reason " +
                // Only a claim that was never sent: held (queued), definitely rejected (failed), or skipped for an
                // arrival that a later +N would revisit. Never applied / pending / failed_ambiguous.
                "  WHERE shopify_inventory_adjustments.status IN ('queued', 'failed') " +
                "     OR (shopify_inventory_adjustments.status = 'skipped' " +
                "         AND shopify_inventory_adjustments.skip_reason IN " + ArrivalRevisit.REVISIT_REASONS_SQL + ")",
                tenantId, batchId, row.variantId(), locationId, pieceId, initialPayload.toString(),
                ShopifyNativeExchange.SKIP_REASON));
            log.info("Shopify inventory: exchange_dispatch skipped ({}) piece={}", ShopifyNativeExchange.SKIP_REASON, pieceId);
            return;
        }

        // R4 (approved 2026-12-08): the replacement of an exchange whose unit Shopify holds on the return's exchange
        // line at Main — Traced fulfils that line in Shopify (the eleventh named stock write), which takes the unit out;
        // a −1 here would take it out twice. Recorded 'skipped', never sent, live path and re-push alike.
        if (Boolean.TRUE.equals(tx.execute(st -> com.traceability.portal.ShopifyExchangeHoldRules.isHoldReplacementPiece(
                jdbc, tenantId, pieceId, storedLocationId != null)))) {
            recordExchangeLineSkip(tenantId, batchId, row.variantId(), locationId, pieceId, initialPayload);
            return;
        }

        // Drift fix (2026-10-30): the same arrival rule as every piece departure — a replacement whose receiving +N
        // has not reached Shopify is not counted there, so a −1 now would push Shopify below the true count. Skipped
        // as arrival_unconfirmed / arrival_not_counted; ArrivalRevisit flips it to 'queued' once that +N applies.
        if (storedLocationId == null) {
            String arrivalSkip = tx.execute(st -> {
                PieceShopifyRules.Setup s = PieceShopifyRules.setup(jdbc, tenantId);
                if (s.skipReason() != null || !s.mainId().equals(locationId)) return null;
                PieceShopifyRules.Verdict v = PieceShopifyRules.arrival(jdbc, tenantId, pieceId, s);
                return v.write() ? null : v.skipReason();
            });
            if (arrivalSkip != null) {
                if (isReviewFixtureVariant(tenantId, row.variantId(), "exchange_dispatch", pieceId)) return;
                tx.execute(st -> jdbc.update(
                    "INSERT INTO shopify_inventory_adjustments " +
                    "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, skip_reason) " +
                    "VALUES (?, ?, ?, ?, -1, 'exchange_dispatch', ?, ?::jsonb, 'skipped', ?) " +
                    "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO NOTHING",
                    tenantId, batchId, row.variantId(), locationId, pieceId, initialPayload.toString(), arrivalSkip));
                log.info("Shopify inventory: exchange_dispatch skipped ({}) piece={}", arrivalSkip, pieceId);
                return;
            }
        }

        // Updates are held (the store needs a reconnect, or the Traced location is inactive in Shopify): hold the
        // decrement — a 'queued' claim, nothing sent, no attempt used. ShopifyReconnectResumeJob sends it once the
        // hold is gone (resumeHeldExchangeDispatches). A person's re-push is told the fix first.
        IncrementRecoveryRules.SetupProblem hold = tx.execute(st -> IncrementRecoveryRules.holdReason(jdbc, tenantId));
        if (hold != null) {
            if (storedLocationId != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, hold.fixEn);
            }
            if (isReviewFixtureVariant(tenantId, row.variantId(), "exchange_dispatch", pieceId)) return;
            tx.execute(st -> jdbc.update(
                "INSERT INTO shopify_inventory_adjustments " +
                "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status) " +
                "VALUES (?, ?, ?, ?, -1, 'exchange_dispatch', ?, ?::jsonb, 'queued') " +
                "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO NOTHING",
                tenantId, batchId, row.variantId(), locationId, pieceId, initialPayload.toString()));
            log.info("Shopify inventory: exchange_dispatch held ({}) piece={}", hold, pieceId);
            return;
        }

        if (!claim(tenantId, batchId, row.variantId(), locationId, -1, "exchange_dispatch", pieceId, initialPayload)) {
            log.debug("Shopify inventory: exchange_dispatch already claimed, skipping duplicate call piece={}", pieceId);
            return;
        }
        sendExchangeDispatch(tenantId, pieceId, row.variantId(), locationId);
    }

    /** R4: the exchange_dispatch claim of a held exchange line — skipped, same overwrite rule as the native skip. */
    /**
     * R4e — a held exchange whose hold was DROPPED before Shopify ever held its line (the store lost a scope / the
     * switch went off before the create): an exchange_dispatch already recorded skipped {@code shopify_exchange_line}
     * for its replacement is owed after all — the claim becomes 'failed' (a definite, never-sent state), so the existing
     * re-push and the void_hold_sync_failed alert take it from there. Caller's transaction; never sends anything.
     */
    public static int reopenExchangeLineSkips(JdbcTemplate jdbc, UUID tenantId, UUID requestId) {
        return jdbc.update(
            "UPDATE shopify_inventory_adjustments a SET status = 'failed', skip_reason = NULL, " +
            "    error = 'exchange hold dropped before Shopify held the line — the -1 is owed' " +
            "WHERE a.tenant_id = ? AND a.trigger_type = 'exchange_dispatch' AND a.status = 'skipped' " +
            "  AND a.skip_reason = ? AND a.trigger_id IN (SELECT al.piece_id FROM return_requests rr " +
            "      JOIN order_items oi ON oi.tenant_id = rr.tenant_id AND oi.order_id = " +
            "          COALESCE(rr.replacement_order_id, (SELECT x.outbound_order_id FROM exchanges x WHERE x.tenant_id = rr.tenant_id " +
            "              AND x.return_request_id = rr.id AND x.outbound_order_id IS NOT NULL ORDER BY x.created_at DESC LIMIT 1)) " +
            "      JOIN allocations al ON al.order_item_id = oi.id AND al.tenant_id = oi.tenant_id " +
            "      WHERE rr.id = ? AND rr.tenant_id = ?)",
            tenantId, com.traceability.portal.ShopifyExchangeHoldRules.SKIP_REASON, requestId, tenantId);
    }

    private void recordExchangeLineSkip(UUID tenantId, UUID batchId, UUID variantId, UUID locationId, String pieceId,
                                        ObjectNode payload) {
        tx.execute(st -> jdbc.update(
            "INSERT INTO shopify_inventory_adjustments " +
            "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, skip_reason) " +
            "VALUES (?, ?, ?, ?, -1, 'exchange_dispatch', ?, ?::jsonb, 'skipped', ?) " +
            "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO UPDATE " +
            "  SET status = 'skipped', skip_reason = EXCLUDED.skip_reason " +
            "  WHERE shopify_inventory_adjustments.status IN ('queued', 'failed') " +
            "     OR (shopify_inventory_adjustments.status = 'skipped' " +
            "         AND shopify_inventory_adjustments.skip_reason IN " + ArrivalRevisit.REVISIT_REASONS_SQL + ")",
            tenantId, batchId, variantId, locationId, pieceId, payload.toString(),
            com.traceability.portal.ShopifyExchangeHoldRules.SKIP_REASON));
        log.info("Shopify inventory: exchange_dispatch skipped ({}) piece={}",
                 com.traceability.portal.ShopifyExchangeHoldRules.SKIP_REASON, pieceId);
    }

    /**
     * Sends exchange_dispatch claims held while the store needed a reconnect ('queued'), once it is connected again:
     * each goes queued → pending through a conditional UPDATE (the one-sender guard — a claim is sent exactly once,
     * even by two overlapping sweeps), then the same single attempt as a live dispatch.
     */
    public int resumeHeldExchangeDispatches(UUID tenantId) {
        if (Boolean.TRUE.equals(tx.execute(st -> IncrementRecoveryRules.held(jdbc, tenantId)))) return 0;
        List<Map<String, Object>> held = tx.execute(st -> jdbc.queryForList(
            "SELECT id, trigger_id, variant_id, location_id FROM shopify_inventory_adjustments " +
            "WHERE tenant_id = ? AND trigger_type = 'exchange_dispatch' AND status = 'queued' " +
            "ORDER BY created_at, id LIMIT 50", tenantId));
        int sent = 0;
        for (Map<String, Object> h : held == null ? List.<Map<String, Object>>of() : held) {
            long id = ((Number) h.get("id")).longValue();
            Integer taken = tx.execute(st -> jdbc.update(
                "UPDATE shopify_inventory_adjustments SET status = 'pending' WHERE id = ? AND tenant_id = ? AND status = 'queued'",
                id, tenantId));
            if (taken == null || taken == 0) continue;
            sendExchangeDispatch(tenantId, (String) h.get("trigger_id"), (UUID) h.get("variant_id"), (UUID) h.get("location_id"));
            sent++;
        }
        return sent;
    }

    /** The claimed ('pending') exchange_dispatch claim's one attempt: preconditions, the −1, the outcome. */
    private void sendExchangeDispatch(UUID tenantId, String pieceId, UUID variantId, UUID locationId) {
        // Finding 2 backstop: a claim queued before the fix (held for a reconnect) or flipped to queued by
        // ArrivalRevisit is checked again right before the call — a Shopify-native exchange is never sent.
        if (Boolean.TRUE.equals(tx.execute(st -> ShopifyNativeExchange.isReplacement(jdbc, tenantId, pieceId, true)))) {
            tx.execute(st -> jdbc.update(
                "UPDATE shopify_inventory_adjustments SET status = 'skipped', skip_reason = ? " +
                "WHERE tenant_id = ? AND trigger_type = 'exchange_dispatch' AND trigger_id = ? " +
                "  AND variant_id = ? AND location_id = ? AND status = 'pending'",
                ShopifyNativeExchange.SKIP_REASON, tenantId, pieceId, variantId, locationId));
            log.info("Shopify inventory: exchange_dispatch skipped before send ({}) piece={}",
                     ShopifyNativeExchange.SKIP_REASON, pieceId);
            return;
        }
        // R4 backstop: a claim queued / flipped before the hold row existed is never sent for a held exchange line.
        if (Boolean.TRUE.equals(tx.execute(st -> com.traceability.portal.ShopifyExchangeHoldRules.isHoldReplacementPiece(
                jdbc, tenantId, pieceId, true)))) {
            tx.execute(st -> jdbc.update(
                "UPDATE shopify_inventory_adjustments SET status = 'skipped', skip_reason = ? " +
                "WHERE tenant_id = ? AND trigger_type = 'exchange_dispatch' AND trigger_id = ? " +
                "  AND variant_id = ? AND location_id = ? AND status = 'pending'",
                com.traceability.portal.ShopifyExchangeHoldRules.SKIP_REASON, tenantId, pieceId, variantId, locationId));
            log.info("Shopify inventory: exchange_dispatch skipped before send ({}) piece={}",
                     com.traceability.portal.ShopifyExchangeHoldRules.SKIP_REASON, pieceId);
            return;
        }
        Preconditions p = resolvePreconditions(tenantId, variantId, locationId, "exchange_dispatch", pieceId);
        if (p.error() != null) {
            markResult(tenantId, "exchange_dispatch", pieceId, variantId, locationId,
                       p.shopifyInventoryItemId(), p.shopifyLocationId(), "failed", p.error());
            return;
        }

        // Part D P2 (2026-11-08): never a −1 onto a hidden (inactive) level. Inactive / missing → nothing sent,
        // skipped main_level_inactive (CRITICAL void_hold_sync_failed; a person checks Shopify — never an activation
        // before a −N). A failed check is a definite "not sent" ('failed', re-pushable).
        try {
            java.util.Set<String> inactive = shopify.inactiveMainLevels(p.shopDomain(), p.token(),
                p.shopifyLocationId(), List.of(p.shopifyInventoryItemId()));
            if (inactive != null && inactive.contains(p.shopifyInventoryItemId())) {
                tx.execute(st -> jdbc.update(
                    "UPDATE shopify_inventory_adjustments SET status = 'skipped', skip_reason = ?, error = NULL, " +
                    "    shopify_inventory_item_id = COALESCE(?, shopify_inventory_item_id), " +
                    "    shopify_location_id = COALESCE(?, shopify_location_id) " +
                    "WHERE tenant_id = ? AND trigger_type = 'exchange_dispatch' AND trigger_id = ? " +
                    "  AND variant_id = ? AND location_id = ? AND status = 'pending'",
                    ShopifyMainLevelInactiveException.REASON, p.shopifyInventoryItemId(), p.shopifyLocationId(),
                    tenantId, pieceId, variantId, locationId));
                log.warn("Shopify inventory: exchange_dispatch skipped ({}) piece={} — nothing sent",
                         ShopifyMainLevelInactiveException.REASON, pieceId);
                return;
            }
        } catch (Exception e) {
            markResult(tenantId, "exchange_dispatch", pieceId, variantId, locationId,
                       p.shopifyInventoryItemId(), p.shopifyLocationId(), "failed", "Not sent: " + messageOf(e));
            return;
        }

        String status;
        String error = null;
        try {
            String idempotencyKey = ShopifyGateway.idempotencyKey(
                tenantId, "exchange_dispatch", pieceId, variantId, locationId);
            shopify.pushExchangeDispatch(p.shopDomain(), p.token(), p.shopifyInventoryItemId(),
                                          p.shopifyLocationId(), -1, "traced://piece/" + pieceId, idempotencyKey);
            status = "applied";
        } catch (ShopifyAmbiguousException e) {
            // P1 (2026-11-08): no confirmed answer — the −1 may have landed. 'failed_ambiguous' is never re-sent:
            // the manual re-push refuses it and claim() only re-claims 'failed', so a later dispatch signal for the
            // same piece can't send it again either. A person checks Shopify (void_hold_sync_failed).
            status = "failed_ambiguous";
            error = messageOf(e);
            log.error("Shopify inventory exchange dispatch AMBIGUOUS: piece={} variant={} — verify in Shopify, NOT re-sending: {}",
                      pieceId, variantId, error);
        } catch (ShopifyException | IllegalArgumentException e) {
            // A definite failure (Shopify answered and did not apply it / refused before any call): re-sendable.
            status = "failed";
            error = messageOf(e);
            log.warn("Shopify inventory exchange dispatch failed: piece={} variant={} error={}",
                     pieceId, variantId, error);
        } catch (RuntimeException e) {
            // Anything unexpected once the call may have started — assume it may have landed.
            status = "failed_ambiguous";
            error = e.getClass().getSimpleName() + ": " + messageOf(e);
            log.error("Shopify inventory exchange dispatch AMBIGUOUS (unexpected): piece={} variant={} error={}",
                      pieceId, variantId, error);
        }

        markResult(tenantId, "exchange_dispatch", pieceId, variantId, locationId,
                   p.shopifyInventoryItemId(), p.shopifyLocationId(), status, error);
    }

    // ── Piece sync engine ────────────────────────────────────────────────────

    /** Writes a piece claim — 'queued' when the verdict says send, 'skipped' + reason otherwise.
     *  ON CONFLICT DO NOTHING: a repeat of the same trigger never claims twice. */
    private Long insertPieceClaim(UUID tenantId, String pieceId, PieceShopifyRules.Verdict v, int delta,
                                  String triggerType, String triggerId) {
        UUID variantId = jdbc.queryForObject(
            "SELECT variant_id FROM pieces WHERE id = ? AND tenant_id = ?", UUID.class, pieceId, tenantId);
        if (isReviewFixtureVariant(tenantId, variantId, triggerType, triggerId)) return null;
        ObjectNode payload = mapper.createObjectNode().put("piece_id", pieceId).put("delta", delta);
        if (delta == 0) payload.put("moveQuantity", 1);
        if (v.via() != null) payload.put("via", v.via());
        List<Long> ids = jdbc.query(
            "INSERT INTO shopify_inventory_adjustments " +
            "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, skip_reason) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?) " +
            "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO NOTHING RETURNING id",
            (rs, i) -> rs.getLong(1),
            tenantId, UUID.randomUUID(), variantId, v.locationId(), delta, triggerType, triggerId,
            payload.toString(), v.write() ? "queued" : "skipped", v.skipReason());
        if (ids.isEmpty()) {
            log.debug("Shopify piece sync: {} {} already claimed", triggerType, triggerId);
            return null;
        }
        if (!v.write()) {
            log.info("Shopify piece sync skipped: trigger={} triggerId={} reason={}", triggerType, triggerId, v.skipReason());
            return null;
        }
        return ids.get(0);
    }

    /**
     * ONE attempt for one piece claim: queued / failed → pending (a conditional UPDATE — the
     * one-sender guard; failed only while attempts remain, unless {@code manual}), preconditions,
     * the call, the outcome — classified exactly like the transfer push (TransferShopifySync):
     *   applied | failed (definite — ShopifyException, or never sent) | failed_ambiguous (no confirmed
     *   answer — ShopifyAmbiguousException or anything unexpected after the call started; NEVER sent
     *   again, by the sweep or by hand). Legacy claims (before piece_sync_cutoff()) are never sent.
     */
    public void pushPieceClaimNow(UUID tenantId, long claimId, boolean manual) {
        // Updates are held (the store needs a reconnect, or the Traced location is inactive in Shopify): send nothing
        // and spend no attempt — the claim stays queued / failed and the sweep sends it once the hold is gone. A
        // person's re-send is told why.
        IncrementRecoveryRules.SetupProblem hold = tx.execute(st -> IncrementRecoveryRules.holdReason(jdbc, tenantId));
        if (hold != null) {
            if (manual) throw new ResponseStatusException(HttpStatus.CONFLICT, hold.fixEn);
            return;
        }
        Map<String, Object> c = tx.execute(st -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "UPDATE shopify_inventory_adjustments sia SET status = 'pending', send_started_at = now(), " +
                "    attempt_count = attempt_count + 1, first_attempt_at = COALESCE(first_attempt_at, now()), " +
                "    last_attempt_at = now() " +
                "WHERE sia.id = ? AND sia.tenant_id = ? AND sia.trigger_type IN " + PieceShopifyRules.PIECE_TRIGGERS_SQL +
                "  AND " + PieceShopifyRules.LIVE_SQL +
                "  AND (sia.status = 'queued' OR (sia.status = 'failed' AND (sia.attempt_count < ? OR ?) " +
                "       AND sia.failure_class IS DISTINCT FROM 'variant_deleted')) " +
                "RETURNING trigger_type, trigger_id, variant_id, location_id, attempt_count",
                claimId, tenantId, PieceShopifyRules.MAX_ATTEMPTS, manual);
            return rows.isEmpty() ? null : rows.get(0);
        });
        if (c == null) return;   // sent / being sent / ambiguous / exhausted / legacy
        String triggerType = (String) c.get("trigger_type");
        String triggerId   = (String) c.get("trigger_id");
        UUID variantId     = (UUID) c.get("variant_id");
        UUID locationId    = (UUID) c.get("location_id");
        int attempt        = ((Number) c.get("attempt_count")).intValue();
        String pieceId     = triggerId.split(":", 2)[0];
        if (!PieceShopifyRules.PIECE_TRIGGERS.contains(triggerType)) return;

        Preconditions p;
        try {
            p = resolvePreconditions(tenantId, variantId, locationId, triggerType, triggerId);
        } catch (RuntimeException e) {
            markPieceResult(tenantId, claimId, "failed", "Not sent: " + messageOf(e), "never_sent", null, null);
            return;
        }
        if (p.error() != null) {
            markPieceResult(tenantId, claimId, "failed", "Not sent: " + p.error(), "never_sent",
                p.shopifyInventoryItemId(), p.shopifyLocationId());
            return;
        }
        // The claim key for the first attempt; after a definite rejection (nothing applied) a fresh key
        // per attempt, so Shopify never replays the rejected answer (IncrementRecoveryRules.retryKey).
        String key = attempt <= 1
            ? ShopifyGateway.idempotencyKey(tenantId, triggerType, triggerId, variantId, locationId)
            : IncrementRecoveryRules.retryKey(tenantId, triggerType, triggerId, variantId, locationId, attempt);
        String ref = "traced://piece/" + pieceId;

        boolean increment = "hold_exit".equals(triggerType) || "piece_write_off_return".equals(triggerType)
            || "damaged_restore_increment".equals(triggerType) || "piece_sold_return".equals(triggerType);
        if (increment) {
            // Lazy activation (no quantity), a FRESH key every time (Part D P2) — if it fails, the +1 was never
            // sent: definite.
            try {
                shopify.activateInventoryItem(p.shopDomain(), p.token(), p.shopifyInventoryItemId(), p.shopifyLocationId(),
                    ShopifyCatalogActivationService.freshActivationKey());
            } catch (Exception e) {
                markPieceResult(tenantId, claimId, "failed", "Not sent — activation at the Traced location failed: "
                    + messageOf(e), "never_sent", p.shopifyInventoryItemId(), p.shopifyLocationId());
                return;
            }
        }
        // Part D P2 (2026-11-08): the inactive-level guard — never a write onto a hidden level. An increment checks
        // again AFTER its activation: still inactive → never_sent (re-sent by the sweep, alert raised). A decrement /
        // move sends nothing and is skipped main_level_inactive (CRITICAL alert; a person checks Shopify) — never an
        // activation before a −N.
        java.util.Set<String> inactive;
        try {
            inactive = shopify.inactiveMainLevels(p.shopDomain(), p.token(), p.shopifyLocationId(),
                List.of(p.shopifyInventoryItemId()));
        } catch (Exception e) {
            markPieceResult(tenantId, claimId, "failed", "Not sent: " + messageOf(e), "never_sent",
                p.shopifyInventoryItemId(), p.shopifyLocationId());
            return;
        }
        if (inactive != null && inactive.contains(p.shopifyInventoryItemId())) {
            if (increment) {
                markPieceResult(tenantId, claimId, "failed",
                    new ShopifyMainLevelInactiveException("+1 (still inactive after activation)").getMessage(),
                    "never_sent", p.shopifyInventoryItemId(), p.shopifyLocationId());
            } else {
                markPieceSkipped(tenantId, claimId, ShopifyMainLevelInactiveException.REASON,
                    p.shopifyInventoryItemId(), p.shopifyLocationId());
            }
            return;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode response = null;
            switch (triggerType) {
                case "void_correction" -> shopify.pushVoidCorrection(p.shopDomain(), p.token(),
                    p.shopifyInventoryItemId(), p.shopifyLocationId(), -1, ref, key);
                case "hold_enter" -> shopify.pushHoldEnter(p.shopDomain(), p.token(),
                    p.shopifyInventoryItemId(), p.shopifyLocationId(), -1, ref, key);
                case "damage_move" -> response = shopify.moveAvailableToDamaged(p.shopDomain(), p.token(),
                    p.shopifyInventoryItemId(), p.shopifyLocationId(), 1, "damaged", ref, key);
                case "piece_write_off" -> shopify.pushPieceWriteOff(p.shopDomain(), p.token(),
                    p.shopifyInventoryItemId(), p.shopifyLocationId(), -1, ref, key);
                // C1 (2026-10-25): Lookup Sold — the seventh named decrement; this is its one caller.
                case "piece_sold" -> shopify.pushPieceSold(p.shopDomain(), p.token(),
                    p.shopifyInventoryItemId(), p.shopifyLocationId(), -1, ref, key);
                case "damage_restore" -> response = shopify.moveDamagedToAvailable(p.shopDomain(), p.token(),
                    p.shopifyInventoryItemId(), p.shopifyLocationId(), 1, "correction", ref, key);
                case "hold_exit", "piece_write_off_return", "damaged_restore_increment", "piece_sold_return" ->
                    shopify.pushPieceIncrement(p.shopDomain(), p.token(),
                        p.shopifyInventoryItemId(), p.shopifyLocationId(), 1, "correction", ref, key);
                default -> throw new IllegalArgumentException("no Shopify call for piece trigger " + triggerType);
            }
            markPieceResult(tenantId, claimId, "applied", null, null, p.shopifyInventoryItemId(), p.shopifyLocationId());
            if (response != null && !response.isMissingNode() && !response.isNull()) {
                String body = response.toString();
                tx.execute(st -> jdbc.update("UPDATE shopify_inventory_adjustments SET shopify_response = ?::jsonb " +
                    "WHERE id = ? AND tenant_id = ? AND status = 'applied'", body, claimId, tenantId));
            }
        } catch (ShopifyMainLevelInactiveException e) {
            // The damage move's own read found no active level (backstop of the check above): nothing sent.
            markPieceSkipped(tenantId, claimId, ShopifyMainLevelInactiveException.REASON,
                p.shopifyInventoryItemId(), p.shopifyLocationId());
        } catch (ShopifyAmbiguousException e) {
            markPieceResult(tenantId, claimId, "failed_ambiguous", messageOf(e), "ambiguous",
                p.shopifyInventoryItemId(), p.shopifyLocationId());
            log.error("Shopify piece sync AMBIGUOUS trigger={} triggerId={} — verify in Shopify, NOT re-sending: {}",
                triggerType, triggerId, messageOf(e));
        } catch (ShopifyException e) {
            markPieceResult(tenantId, claimId, "failed", messageOf(e), "rejected",
                p.shopifyInventoryItemId(), p.shopifyLocationId());
        } catch (IllegalArgumentException e) {
            markPieceResult(tenantId, claimId, "failed", "Not sent: " + messageOf(e), "never_sent",
                p.shopifyInventoryItemId(), p.shopifyLocationId());
        } catch (RuntimeException e) {
            markPieceResult(tenantId, claimId, "failed_ambiguous", e.getClass().getSimpleName() + ": " + messageOf(e),
                "ambiguous", p.shopifyInventoryItemId(), p.shopifyLocationId());
        }
    }

    private static String messageOf(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /** The outcome of one attempt. A failure is recorded only over 'pending' (the seed may have
     *  superseded the claim mid-flight); a success is always recorded — it is the truth. */
    /** Part D P2: a sent-nothing skip of a claim this attempt holds ('pending'). */
    private void markPieceSkipped(UUID tenantId, long claimId, String skipReason,
                                  String shopifyInventoryItemId, String shopifyLocationId) {
        tx.execute(st -> jdbc.update(
            "UPDATE shopify_inventory_adjustments SET status = 'skipped', skip_reason = ?, error = NULL, " +
            "    shopify_inventory_item_id = COALESCE(?, shopify_inventory_item_id), " +
            "    shopify_location_id = COALESCE(?, shopify_location_id) " +
            "WHERE id = ? AND tenant_id = ? AND status = 'pending'",
            skipReason, shopifyInventoryItemId, shopifyLocationId, claimId, tenantId));
        log.warn("Shopify piece sync skipped {} (nothing sent — check the item's level at the Traced location): claim={}",
                 skipReason, claimId);
    }

    /** markIncrementResult's UPDATE arguments, in placeholder order (the failure class is bound twice, or three
     *  times when a next attempt is computed). */
    private static Object[] incrementResultArgs(String status, String error, String itemId, String locId, String cls,
                                                boolean nextAttempt, String sentKey, Integer sentBaseline, UUID tenantId,
                                                String triggerType, String triggerId, UUID variantId, UUID locationId) {
        List<Object> a = new java.util.ArrayList<>(java.util.Arrays.asList(status, error, itemId, locId, cls, cls));
        a.addAll(java.util.Arrays.asList(sentKey, sentBaseline, sentKey, sentKey, sentKey));
        if (nextAttempt) a.add(cls);
        a.addAll(java.util.Arrays.asList(status, tenantId, triggerType, triggerId, variantId, locationId));
        return a.toArray();
    }

    /**
     * Deleted variants, Part B: a definite failure (never_sent / rejected) on a variant confirmed deleted in Shopify is
     * recorded as 'variant_deleted' — never retried, raises only shopify_variant_deleted (catalog.VariantDeletion).
     * SQL over the row being updated (shopify_inventory_adjustments, unaliased).
     */
    static final String ON_DELETED_VARIANT_SQL =
        "EXISTS (SELECT 1 FROM variants dv WHERE dv.id = shopify_inventory_adjustments.variant_id AND dv.tenant_id = shopify_inventory_adjustments.tenant_id AND dv.shopify_deleted_at IS NOT NULL)";

    private void markPieceResult(UUID tenantId, long claimId, String status, String error, String failureClass,
                                 String shopifyInventoryItemId, String shopifyLocationId) {
        if (!"applied".equals(status) && ShopifyLocationState.fromError(error) != null) {
            tx.execute(st -> ShopifyLocationState.noteFailure(jdbc, tenantId, jdbc.queryForObject(
                "SELECT location_id FROM shopify_inventory_adjustments WHERE id = ? AND tenant_id = ?",
                UUID.class, claimId, tenantId), error));
        }
        Integer n = tx.execute(st -> jdbc.update(
            "UPDATE shopify_inventory_adjustments SET status = ?, error = ?, " +
            "    failure_class = CASE WHEN ?::text = 'failed' AND ?::text IN ('never_sent', 'rejected') AND " + ON_DELETED_VARIANT_SQL +
            "                         THEN 'variant_deleted' ELSE ?::text END, " +
            "    shopify_inventory_item_id = COALESCE(?, shopify_inventory_item_id), " +
            "    shopify_location_id = COALESCE(?, shopify_location_id), " +
            "    applied_at = CASE WHEN ? = 'applied' THEN now() ELSE applied_at END " +
            "WHERE id = ? AND tenant_id = ? AND (status = 'pending' OR ? = 'applied')",
            status, error, status, failureClass, failureClass, shopifyInventoryItemId, shopifyLocationId, status,
            claimId, tenantId, status));
        if (!"applied".equals(status)) {
            log.warn("Shopify piece sync recorded as {}: claim={} error={}", status, claimId, error);
        } else if (n != null && n > 0) {
            log.info("Shopify piece sync applied: claim={}", claimId);
        }
    }

    /**
     * The piece-sync sweep (PieceShopifySweepJob, every 10 min; tests call it directly): a claim
     * 'pending' for 15+ minutes may have reached Shopify → failed_ambiguous (never re-sent); then
     * sends this tenant's queued claims (a crash before the after-commit push) and re-sends definite
     * failures while attempts remain. Legacy claims (before piece_sync_cutoff()) are never touched.
     */
    public int sweepPieceClaims(UUID tenantId) {
        // Drift fix backstop (2026-10-30): skipped departures whose arrival has applied since (a crash right after the
        // +N committed, or an arrival applied by any other path) — flipped to 'queued' here, sent below / by the resume.
        List<ArrivalRevisit.Flipped> revisited = tx.execute(st -> ArrivalRevisit.backstop(jdbc, tenantId));
        if (revisited != null) sendRevisited(tenantId, revisited);
        tx.execute(st -> jdbc.update(
            "UPDATE shopify_inventory_adjustments sia SET status = 'failed_ambiguous', failure_class = 'ambiguous', " +
            "    error = 'Send started but never confirmed — verify in Shopify' " +
            "WHERE sia.tenant_id = ? AND sia.status = 'pending' AND sia.trigger_type IN " + PieceShopifyRules.PIECE_TRIGGERS_SQL +
            "  AND " + PieceShopifyRules.LIVE_SQL + " AND sia.send_started_at < now() - interval '15 minutes'",
            tenantId));
        List<Long> due = tx.execute(st -> jdbc.queryForList(
            "SELECT sia.id FROM shopify_inventory_adjustments sia " +
            "WHERE sia.tenant_id = ? AND sia.trigger_type IN " + PieceShopifyRules.PIECE_TRIGGERS_SQL +
            "  AND " + PieceShopifyRules.LIVE_SQL +
            "  AND ((sia.status = 'queued' AND sia.created_at < now() - ? * interval '1 second') " +
            "    OR (sia.status = 'failed' AND sia.attempt_count < ?)) " +
            "ORDER BY sia.created_at, sia.id LIMIT 50", Long.class, tenantId, pieceQueuedMinAgeSeconds,
            PieceShopifyRules.MAX_ATTEMPTS));
        if (due == null) return 0;
        for (Long id : due) pushPieceClaimNow(tenantId, id, false);
        return due.size();
    }

    // ── Manual repush (exceptions center) ────────────────────────────────────

    /**
     * A person re-sends ONE failed claim after seeing the void_hold_sync_failed alert. Piece claims
     * (PieceShopifyRules.PIECE_TRIGGERS): only a DEFINITE failure ('failed') of a live claim is ever
     * re-sent — 'failed_ambiguous' is refused (Shopify may already hold it; a person checks Shopify),
     * and a legacy claim (before piece sync existed) is reconciled by hand. exchange_dispatch keeps its
     * Step 5a path (same claim key → same idempotency key).
     *
     * @throws ResponseStatusException 400 unknown trigger type; 404 no such claim; 409 not re-sendable
     */
    public void repushFailedVoidOrHold(String triggerType, String triggerId) {
        UUID tenantId = TenantContext.require();
        boolean piece = PieceShopifyRules.PIECE_TRIGGERS.contains(triggerType);
        if (!piece && !"exchange_dispatch".equals(triggerType)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "triggerType must be a piece sync trigger or exchange_dispatch");
        }

        record FailedRow(long id, UUID locationId, String status, boolean live) {}
        FailedRow row = tx.execute(status ->
            jdbc.query(
                "SELECT id, location_id, status, created_at >= piece_sync_cutoff() AS live " +
                "FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ?",
                rs -> rs.next() ? new FailedRow(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3),
                                                 rs.getBoolean(4)) : null,
                tenantId, triggerType, triggerId));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "No adjustment found for " + triggerType + "/" + triggerId);
        }
        if ("failed_ambiguous".equals(row.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Shopify never confirmed this update — it may already be applied. Check Shopify and fix it there; " +
                "it is never re-sent.");
        }
        if (!"failed".equals(row.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Adjustment is not in 'failed' status (current: " + row.status() + ")");
        }
        if (!piece) {
            // Same claim key → same deterministic idempotency key as the failed attempt.
            processExchangeDispatch(triggerId, row.locationId());
            return;
        }
        if (!row.live()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Recorded before automatic piece sync — reconcile it in Shopify by hand");
        }
        pushPieceClaimNow(tenantId, row.id(), true);
    }

    // ── Receiving session processing ─────────────────────────────────────────

    private void processReceivingSession(UUID sessionId, UUID locationId, Map<UUID, Integer> variantDeltaMap) {
        UUID batchId = UUID.randomUUID();
        for (Map.Entry<UUID, Integer> entry : variantDeltaMap.entrySet()) {
            applyIncrementAdjustment(batchId, entry.getKey(), locationId, entry.getValue(),
                                      "receiving_session", sessionId.toString(), "received");
        }
    }

    // ── Variant remap (Part A, approved 2026-12-08) ─────────────────────────────────────────────────────────

    /** The first error of a remap arrival claim, before its single send (never shown as a Shopify answer). */
    static final String REMAP_NOT_SENT_YET = "variant_remap: queued, not sent yet";

    /**
     * Variant remap — CLAIM, in the caller's transaction (the one that moves the pieces): the receipt's arrival on the
     * LIVE variant, as a {@code receiving_session} claim keyed (receipt, live variant, Main) — the key
     * {@link PieceShopifyRules} and {@link ArrivalRevisit} already read, so the moved pieces' later departures behave as
     * for any receipt. Written {@code failed} / never_sent, due a little later: the after-commit
     * {@link #sendRemapArrival} reclaims it (failed → pending, the one-sender guard) and sends it once; if that never
     * runs (a crash after commit), the increment retry job sends it through the same claim. Positive only. Returns
     * false when a claim with that key already exists (nothing written — the caller refuses the pair).
     */
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean claimRemapArrival(UUID receiptId, UUID liveVariantId, UUID mainLocationId, int delta,
                                     UUID fromVariantId) {
        UUID tenantId = TenantContext.require();
        if (delta <= 0) throw new IllegalArgumentException("remap arrival delta must be positive: " + delta);
        ObjectNode payload = mapper.createObjectNode().put("reason", "received").put("delta", delta);
        payload.putObject("variant_remap").put("from_variant", fromVariantId.toString())
            .put("to_variant", liveVariantId.toString());
        return jdbc.update(
            "INSERT INTO shopify_inventory_adjustments " +
            "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, " +
            " failure_class, error, next_attempt_at) " +
            "VALUES (?, ?, ?, ?, ?, 'receiving_session', ?, ?::jsonb, 'failed', 'never_sent', ?, now() + interval '2 minutes') " +
            "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO NOTHING",
            tenantId, UUID.randomUUID(), liveVariantId, mainLocationId, delta, receiptId.toString(),
            payload.toString(), REMAP_NOT_SENT_YET) == 1;
    }

    /**
     * Variant remap — SEND, after the remap transaction committed (no transaction open): reclaims the claim made by
     * {@link #claimRemapArrival} only while it was never attempted (failed → pending; the retry job reclaims the same
     * way, so only one of them sends) and makes ONE increment attempt through the existing path (activate first,
     * positive adjust, fresh baseline, outcome + ArrivalRevisit recorded by markIncrementResult). Returns the claim's
     * status afterwards ('applied', 'failed', or the status someone else left it in).
     */
    public String sendRemapArrival(UUID receiptId, UUID liveVariantId, UUID mainLocationId) {
        UUID tenantId = TenantContext.require();
        String triggerId = receiptId.toString();
        Integer delta = tx.execute(st -> jdbc.query(
            "UPDATE shopify_inventory_adjustments SET status = 'pending' " +
            "WHERE tenant_id = ? AND trigger_type = 'receiving_session' AND trigger_id = ? AND variant_id = ? " +
            "  AND location_id = ? AND status = 'failed' AND attempt_count = 0 AND error = ? RETURNING delta",
            rs -> rs.next() ? rs.getInt(1) : null,
            tenantId, triggerId, liveVariantId, mainLocationId, REMAP_NOT_SENT_YET));
        if (delta != null) {
            attemptIncrement(tenantId, liveVariantId, mainLocationId, delta, "receiving_session", triggerId, "received",
                ShopifyGateway.idempotencyKey(tenantId, "receiving_session", triggerId, liveVariantId, mainLocationId),
                null, false);
        }
        return tx.execute(st -> jdbc.query(
            "SELECT status FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = 'receiving_session' " +
            "  AND trigger_id = ? AND variant_id = ? AND location_id = ?",
            rs -> rs.next() ? rs.getString(1) : null, tenantId, triggerId, liveVariantId, mainLocationId));
    }

    /**
     * S1b (V212) — the Receiving guard for a returned unit (a Receiving line linked to the return it brings back).
     * Decided in the finalize transaction, under the same per (order, variant) restock lock as the piece guards: of the
     * line's {@code quantity}, how many units Shopify already restocked at Main for that order and Traced hasn't counted
     * yet (other restock claims, earlier finalized Receiving lines of the order, and {@code earlierInThisReceipt} —
     * lines of this receipt already decided). Those units are not sent to Shopify again. Only for a receipt at the
     * main warehouse (anything else never reaches Shopify). Never a decrement.
     */
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public int receivingShopifyRestockedUnits(UUID orderId, UUID variantId, UUID locationId, int quantity,
                                              int earlierInThisReceipt) {
        UUID tenantId = TenantContext.require();
        if (orderId == null || quantity <= 0) return 0;
        // S3c: a shadow order's restock is counted on its ORIGINAL order (ShopifyShadowOrders.restockOrderId).
        orderId = ShopifyShadowOrders.restockOrderId(jdbc, tenantId, orderId);
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM locations WHERE id = ? AND tenant_id = ? AND is_fulfillment)",
                Boolean.class, locationId, tenantId))) return 0;
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
            rs -> null, "restock:" + tenantId + ":" + orderId + ":" + variantId);
        Map<String, Object> counts = jdbc.queryForMap(
            "SELECT COALESCE((SELECT " + shopifyRestockedAtMainSql("o") + " " +
            "                 FROM orders o, variants v " +
            "                 WHERE o.id = ? AND o.tenant_id = ? AND v.id = ? AND v.tenant_id = ?), 0) AS shopify_units, " +
            "       " + TRACED_COUNTED_SQL + " AS traced_units",
            orderId, tenantId, variantId, tenantId, tenantId, orderId, variantId, "",
            tenantId, orderId, variantId, null);
        long open = ((Number) counts.get("shopify_units")).longValue()
                  - ((Number) counts.get("traced_units")).longValue() - earlierInThisReceipt;
        return (int) Math.max(0, Math.min(quantity, open));
    }

    /**
     * S1b — a receipt + variant whose WHOLE Receiving +N was Shopify-restocked units: the receiving claim row is
     * recorded as 'skipped_shopify_restocked' (delta = the units), nothing is sent. PieceShopifyRules.arrival counts
     * such a claim as Shopify-counted (Shopify's own restock counted those units), so the pieces' later departures
     * still remove them. In the caller's (finalize) transaction; idempotent on the claim key.
     */
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void recordReceivingShopifyRestocked(UUID sessionId, UUID locationId, UUID variantId, int units) {
        UUID tenantId = TenantContext.require();
        jdbc.update(
            "INSERT INTO shopify_inventory_adjustments " +
            "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, error) " +
            "VALUES (?, ?, ?, ?, ?, 'receiving_session', ?, ?::jsonb, 'skipped_shopify_restocked', ?) " +
            "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO NOTHING",
            tenantId, UUID.randomUUID(), variantId, locationId, units, sessionId.toString(),
            mapper.createObjectNode().put("reason", "received").put("delta", units).toString(),
            "Already restocked in Shopify by a refund or a return (" + units + " returned unit(s)) — nothing sent");
        log.info("Receiving +{} skipped — Shopify already restocked these returned units (session={} variant={})",
                 units, sessionId, variantId);
    }

    // ── Return inspection processing ─────────────────────────────────────────

    /**
     * Trigger 2 (+1 per restock). Three things beyond a plain increment (2026-10-08):
     *   - key: trigger_id = piece_id + ':' + restock_event_id (from the piece's newest 'restocked'
     *     event), so a piece returned and restocked again claims its own row — like hold_enter.
     *     A piece with no such event (a claim made before V151) keeps the bare piece_id.
     *   - a non-fulfillment restock location is recorded ('skipped_not_fulfillment_location',
     *     WARN), never a silent, row-less skip.
     *   - the double-count guard: while the order's Shopify refunds restocked more units of this
     *     variant than Traced restocks already counted for the order, this unit was restocked by
     *     the merchant in Shopify — record 'skipped_shopify_restocked', send nothing. Decided and
     *     claimed in ONE transaction under a per (order, variant) advisory lock, so two concurrent
     *     restocks of the same order can't both read the same count.
     */
    private void processReturnInspection(String pieceId, UUID locationId) {
        UUID tenantId = TenantContext.require();
        UUID variantId = resolveVariantForPiece(pieceId);
        if (variantId == null) {
            log.warn("Shopify inventory sync: piece not found piece={}", pieceId);
            return;
        }
        RestockEvent ev = tx.execute(st -> jdbc.query(
            "SELECT metadata->>'restock_event_id' AS restock_event_id, metadata->>'order_id' AS order_id " +
            "FROM piece_events WHERE piece_id = ? AND tenant_id = ? AND event_type = 'restocked' " +
            "ORDER BY occurred_at DESC, id DESC LIMIT 1",
            rs -> rs.next() ? new RestockEvent(rs.getString("restock_event_id"), rs.getString("order_id")) : null,
            pieceId, tenantId));
        String restockEventId = ev == null ? null : ev.restockEventId();
        // S3c: a shadow order's restock is counted on its ORIGINAL order (ShopifyShadowOrders.restockOrderId).
        UUID orderId = ev == null || ev.orderId() == null ? null
            : tx.execute(st -> ShopifyShadowOrders.restockOrderId(jdbc, tenantId, UUID.fromString(ev.orderId())));
        String triggerId = restockEventId != null ? pieceId + ":" + restockEventId : pieceId;
        UUID batchId = UUID.randomUUID();

        if (!isFulfillmentLocation(tenantId, locationId, "return_inspection", triggerId)) {
            log.warn("Shopify restock +1 NOT sent: location {} is not the main warehouse (piece={} triggerId={})",
                     locationId, pieceId, triggerId);
            if (locationId != null) {
                recordRestockSkip(tenantId, batchId, variantId, locationId, triggerId, orderId,
                                  "skipped_not_fulfillment_location",
                                  "Restocked into a location that isn't the main warehouse — nothing sent to Shopify");
            }
            return;
        }

        ObjectNode payload = mapper.createObjectNode().put("reason", "restock").put("delta", 1);
        if (orderId != null) payload.put("order_id", orderId.toString());
        String outcome = tx.execute(st -> {
            if (orderId != null) {
                jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                    rs -> null, "restock:" + tenantId + ":" + orderId + ":" + variantId);
                Map<String, Object> counts = jdbc.queryForMap(
                    "SELECT COALESCE((SELECT " + shopifyRestockedAtMainSql("o") + " " +
                    "                 FROM orders o, variants v " +
                    "                 WHERE o.id = ? AND o.tenant_id = ? AND v.id = ? AND v.tenant_id = ?), 0) AS shopify_units, " +
                    "       " + TRACED_COUNTED_SQL + " AS traced_units",
                    orderId, tenantId, variantId, tenantId, tenantId, orderId, variantId, triggerId,
                    tenantId, orderId, variantId, null);
                long shopifyUnits = ((Number) counts.get("shopify_units")).longValue();
                long tracedUnits  = ((Number) counts.get("traced_units")).longValue();
                if (shopifyUnits > tracedUnits) {
                    insertRestockSkipRow(tenantId, batchId, variantId, locationId, triggerId, orderId,
                        "skipped_shopify_restocked",
                        "Already restocked in Shopify by a refund or a return (" + shopifyUnits + " unit(s) restocked, "
                            + tracedUnits + " counted by Traced before this one) — nothing sent");
                    return "skipped";
                }
            }
            return claimInCurrentTx(tenantId, batchId, variantId, locationId, 1,
                                    "return_inspection", triggerId, payload, orderId) ? "claimed" : "not_claimed";
        });

        if ("skipped".equals(outcome)) {
            log.info("Shopify restock +1 skipped — the merchant already restocked this unit in Shopify (refund or return) " +
                     "(piece={} order={} variant={})", pieceId, orderId, variantId);
            return;
        }
        if (!"claimed".equals(outcome)) {
            log.debug("Shopify inventory: restock already claimed, skipping duplicate call triggerId={}", triggerId);
            return;
        }
        attemptIncrement(tenantId, variantId, locationId, 1, "return_inspection", triggerId, "restock",
            ShopifyGateway.idempotencyKey(tenantId, "return_inspection", triggerId, variantId, locationId), null, false);
    }

    private record RestockEvent(String restockEventId, String orderId) {}

    private void recordRestockSkip(UUID tenantId, UUID batchId, UUID variantId, UUID locationId,
                                   String triggerId, UUID orderId, String status, String reason) {
        tx.execute(st -> {
            insertRestockSkipRow(tenantId, batchId, variantId, locationId, triggerId, orderId, status, reason);
            return null;
        });
    }

    /** A recorded, terminal "nothing was sent" restock claim. ON CONFLICT DO NOTHING — a repeat of
     *  the same restock trigger never rewrites an existing row. */
    private void insertRestockSkipRow(UUID tenantId, UUID batchId, UUID variantId, UUID locationId,
                                      String triggerId, UUID orderId, String status, String reason) {
        jdbc.update(
            "INSERT INTO shopify_inventory_adjustments " +
            "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, error, source_order_id) " +
            "VALUES (?, ?, ?, ?, 1, 'return_inspection', ?, ?::jsonb, ?, ?, ?) " +
            "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO NOTHING",
            tenantId, batchId, variantId, locationId, triggerId,
            mapper.createObjectNode().put("reason", "restock").put("delta", 1).toString(),
            status, reason, orderId);
    }

    private UUID resolveVariantForPiece(String pieceId) {
        return tx.execute(status ->
            jdbc.query(
                "SELECT variant_id FROM pieces WHERE id = ? AND tenant_id = ?",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
                pieceId, TenantContext.require()));
    }

    // ── Shared preconditions ─────────────────────────────────────────────────

    /**
     * Everything needed to actually call Shopify for one (variant, location) pair, or the
     * combined error if any precondition failed. shopifyLocationId is read off the SAME
     * location row validated by isFulfillment()/the linked-status check below — this is the
     * only path in the class that produces a Shopify locationGid, so it is structurally
     * impossible to emit a write against a different location's GID.
     */
    private record Preconditions(
        String shopDomain, String token, String shopifyInventoryItemId,
        String shopifyLocationId, String error) {}

    private Preconditions resolvePreconditions(UUID tenantId, UUID variantId, UUID locationId,
                                                String triggerType, String triggerId) {
        String locationError = null;
        String shopifyLocationId = null;

        try {
            Map<String, Object> locRow = tx.execute(status ->
                jdbc.query(
                    "SELECT shopify_location_id, shopify_sync_status, shopify_location_state " +
                    "FROM locations WHERE id = ? AND tenant_id = ?",
                    rs -> rs.next() ?
                        Map.of("shopify_location_id", rs.getString(1) != null ? rs.getString(1) : "",
                               "shopify_sync_status",  rs.getString(2) != null ? rs.getString(2) : "",
                               "shopify_location_state", rs.getString(3) != null ? rs.getString(3) : "") :
                        null,
                    locationId, tenantId));

            if (locRow == null) {
                locationError = "Location not found: " + locationId;
            } else if (!"linked".equals(locRow.get("shopify_sync_status"))) {
                locationError = "Location not linked to Shopify (status=" + locRow.get("shopify_sync_status") + ")";
            } else if (!ShopifyLocationState.ACTIVE.equals(locRow.get("shopify_location_state"))) {
                // Held (V196): the Traced location is inactive / deleted in Shopify — nothing is sent.
                locationError = "Held — the Traced location is " + locRow.get("shopify_location_state") + " in Shopify";
            } else {
                shopifyLocationId = (String) locRow.get("shopify_location_id");
            }
        } catch (Exception e) {
            locationError = "Location lookup error: " + e.getMessage();
            log.warn("Shopify inventory: location lookup failed location={}", locationId, e);
        }

        String shopifyInventoryItemId = null;
        String variantError = null;
        String shopDomain = null;
        String token = null;

        try {
            String variantGid = tx.execute(status ->
                jdbc.query(
                    "SELECT external_id FROM variants WHERE id = ? AND tenant_id = ?",
                    rs -> rs.next() ? rs.getString(1) : null,
                    variantId, tenantId));

            if (variantGid == null || variantGid.isBlank()) {
                variantError = "Variant has no Shopify GID: " + variantId;
            } else {
                // FR-3.1 follow-up — StoreRepository.findActiveStoreByTenant() is the single
                // canonical pick (never a disconnected row) shared by every job/service, so a
                // disconnect-then-switch tenant's stale old row can never beat the real one
                // here. Fixes the same class of bug the 2026-07-31 read_products scope-check
                // investigation diagnosed (an unordered/under-ordered pick reading a stale
                // store's possibly-empty scopes/token instead of the real one).
                StoreRepository.Store store = storeRepository.findActiveStoreByTenant(tenantId).orElse(null);

                if (store == null) {
                    variantError = "No store found for tenant";
                } else if (!ShopifyGateway.isScopeGranted("read_products", store.accessTokenScopes())) {
                    // TEMPORARY DIAGNOSTIC (2026-07-31) — tracing a live bug where the DB
                    // confirms correct scopes for tenant ab9af168 but this check still fails.
                    // Logs the ThreadLocal tenant alongside the tenantId parameter used for the
                    // query above (a divergence here would mean the wrong tenant is active on
                    // this thread despite the caller believing it's ab9af168), the exact store
                    // row read (id/shop_domain/raw scopes string, not just the parsed boolean),
                    // and the claim row's created_at to distinguish a fresh trigger from a
                    // retry of an older, possibly pre-reconnect claim. Remove once root-caused.
                    UUID threadLocalTenantId = TenantContext.get();
                    Instant claimRowCreatedAt = tx.execute(status ->
                        jdbc.query(
                            "SELECT created_at FROM shopify_inventory_adjustments " +
                            "WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ? " +
                            "  AND variant_id = ? AND location_id = ?",
                            rs -> rs.next() ? rs.getObject(1, java.time.OffsetDateTime.class).toInstant() : null,
                            tenantId, triggerType, triggerId, variantId, locationId));
                    log.warn("SCOPE-CHECK-DIAG read_products denied: paramTenantId={} " +
                             "threadLocalTenantId={} (MATCH={}) resolvedStore[id={}, shopDomain={}, " +
                             "rawAccessTokenScopes='{}'] claimRow[triggerType={}, triggerId={}, " +
                             "createdAt={}] now={}",
                        tenantId, threadLocalTenantId, tenantId.equals(threadLocalTenantId),
                        store.id(), store.shopDomain(), store.accessTokenScopes(),
                        triggerType, triggerId, claimRowCreatedAt, Instant.now());

                    variantError = ShopifyGateway.scopeGrantMessage(
                        store.connectionType(), "read_products", store.accessTokenScopes());
                } else if (!ShopifyGateway.isScopeGranted("write_inventory", store.accessTokenScopes())) {
                    variantError = ShopifyGateway.scopeGrantMessage(
                        store.connectionType(), "write_inventory", store.accessTokenScopes());
                } else {
                    shopDomain = store.shopDomain();
                    token = tokenProvider.getValidToken(store.id());
                    shopifyInventoryItemId = itemIds.resolve(tenantId, variantId, variantGid, shopDomain, token);
                }
            }
        } catch (ShopifyException e) {
            variantError = "Shopify API error resolving inventoryItem: " + e.getMessage();
            log.warn("Shopify inventory: inventoryItem resolution failed variant={} error={}", variantId, e.getMessage());
        } catch (Exception e) {
            variantError = "Variant resolution error: " + e.getMessage();
            log.warn("Shopify inventory: variant resolution error variant={}", variantId, e);
        }

        String errorMsg = null;
        if (locationError != null && variantError != null) {
            errorMsg = locationError + "; " + variantError;
        } else if (locationError != null) {
            errorMsg = locationError;
        } else if (variantError != null) {
            errorMsg = variantError;
        }

        return new Preconditions(shopDomain, token, shopifyInventoryItemId, shopifyLocationId, errorMsg);
    }

    // ── Trigger 1 & 2 core: positive-delta adjust ────────────────────────────

    private void applyIncrementAdjustment(UUID batchId, UUID variantId, UUID locationId,
                                          int delta, String triggerType, String triggerId, String reason) {
        UUID tenantId = TenantContext.require();

        if (!isFulfillmentLocation(tenantId, locationId, triggerType, triggerId)) {
            return;
        }

        // Claim BEFORE resolving preconditions or calling Shopify — see claim() for why a
        // prior SELECT check is not sufficient under concurrency.
        ObjectNode initialPayload = mapper.createObjectNode().put("reason", reason).put("delta", delta);
        if (!claim(tenantId, batchId, variantId, locationId, delta, triggerType, triggerId, initialPayload)) {
            log.debug("Shopify inventory: trigger already claimed, skipping duplicate call " +
                      "trigger={} triggerId={} variant={}", triggerType, triggerId, variantId);
            return;
        }

        attemptIncrement(tenantId, variantId, locationId, delta, triggerType, triggerId, reason,
            ShopifyGateway.idempotencyKey(tenantId, triggerType, triggerId, variantId, locationId), null, false);
    }

    /**
     * One increment attempt after a successful claim: preconditions, lazy activation, the adjust —
     * every outcome recorded with its failure class (Part D). keyToSend is the idempotency key for
     * this attempt; resendBaseline is used (identical resend) when resend is true, otherwise the
     * gateway reads a fresh baseline.
     */
    private void attemptIncrement(UUID tenantId, UUID variantId, UUID locationId, int delta,
                                  String triggerType, String triggerId, String reason,
                                  String keyToSend, Integer resendBaseline, boolean resend) {
        Preconditions p = resolvePreconditions(tenantId, variantId, locationId, triggerType, triggerId);

        if (p.error() != null) {
            markIncrementResult(tenantId, triggerType, triggerId, variantId, locationId,
                p.shopifyInventoryItemId(), p.shopifyLocationId(), "failed", p.error(),
                ShopifyAdjustFailedException.FailureClass.NEVER_SENT, null, null);
            return;
        }

        // Lazy activation: only ACTIVE products' variants are activated at connect, so a draft or
        // archived variant may reach its first increment without an inventory level at the Traced
        // location. Ensure it first — inventoryActivate carries no quantity (it only creates the
        // level at 0, "already active" tolerated). Part D P2 (2026-11-08): a FRESH key every time —
        // the old catalog key never re-activates a level that was deactivated since (Shopify answers
        // "A previous request with this idempotency key failed"). If it fails, the adjust is NOT sent and
        // the claim is 'failed' (the adjust never reached Shopify, so a later retry is safe). A level
        // still inactive after it: a first send's own baseline read finds no active level and sends
        // nothing (ShopifyMainLevelInactiveException → never_sent); a recovery check is checked below.
        try {
            shopify.activateInventoryItem(p.shopDomain(), p.token(), p.shopifyInventoryItemId(),
                p.shopifyLocationId(), ShopifyCatalogActivationService.freshActivationKey());
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            log.warn("Shopify inventory: activation before increment failed — adjust not sent " +
                     "trigger={} triggerId={} variant={} error={}", triggerType, triggerId, variantId, msg);
            markIncrementResult(tenantId, triggerType, triggerId, variantId, locationId,
                p.shopifyInventoryItemId(), p.shopifyLocationId(), "failed",
                "Activation at the Traced location failed (adjust not sent): " + msg,
                ShopifyAdjustFailedException.FailureClass.NEVER_SENT, null, null);
            return;
        }

        if (resend) {
            // Part D P2: the recovery check carries the stored baseline and does no read of its own — check the
            // level first. Inactive (or the check failed) → nothing re-sent; the claim stays AMBIGUOUS (the first
            // send's fate is still unknown), kept with its key and baseline, re-checked on its next pass.
            String notSent = null;
            try {
                java.util.Set<String> inactive = shopify.inactiveMainLevels(p.shopDomain(), p.token(),
                    p.shopifyLocationId(), List.of(p.shopifyInventoryItemId()));
                if (inactive != null && inactive.contains(p.shopifyInventoryItemId())) {
                    notSent = new ShopifyMainLevelInactiveException("Recovery check").getMessage();
                }
            } catch (Exception e) {
                notSent = "Recovery check not sent: " + messageOf(e);
            }
            if (notSent != null) {
                log.warn("Shopify inventory: recovery check not sent trigger={} triggerId={} variant={}: {}",
                         triggerType, triggerId, variantId, notSent);
                markIncrementResult(tenantId, triggerType, triggerId, variantId, locationId,
                    p.shopifyInventoryItemId(), p.shopifyLocationId(), "failed", notSent,
                    ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, null, null);
                return;
            }
        }

        try {
            if (resend) {
                shopify.resendInventoryAdjustment(p.shopDomain(), p.token(), p.shopifyInventoryItemId(),
                    p.shopifyLocationId(), delta, reason, keyToSend, resendBaseline);
            } else {
                shopify.adjustInventoryQuantities(p.shopDomain(), p.token(), p.shopifyInventoryItemId(),
                    p.shopifyLocationId(), delta, reason, keyToSend);
            }
            markIncrementResult(tenantId, triggerType, triggerId, variantId, locationId,
                p.shopifyInventoryItemId(), p.shopifyLocationId(), "applied", null, null, null, keyToSend);
        } catch (Exception e) {
            String error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            ShopifyAdjustFailedException.FailureClass cls;
            Integer sentBaseline = null;
            String sentKey = keyToSend;
            if (e instanceof ShopifyAdjustFailedException f) {
                cls = f.failureClass();
                sentBaseline = f.changeFromQuantity();
            } else if (e instanceof IllegalArgumentException) {
                cls = ShopifyAdjustFailedException.FailureClass.NEVER_SENT;   // rejected before any call
            } else if (e instanceof ShopifyException) {
                cls = ShopifyAdjustFailedException.FailureClass.REJECTED;
            } else {
                cls = ShopifyAdjustFailedException.FailureClass.AMBIGUOUS;    // unknown — assume it may have landed
            }
            // A recovery check (the identical re-send of an ambiguous claim) says nothing definite about the
            // FIRST send — whatever it answers, the claim stays ambiguous (P1, 2026-11-08; the gateway already
            // classifies so, this also covers any other exception). probeStale: it answered without replaying a
            // success (STALE / an idempotency code / an error) — never sent again automatically, a person checks.
            boolean probeStale = false;
            if (resend) {
                cls = ShopifyAdjustFailedException.FailureClass.AMBIGUOUS;
                probeStale = e instanceof ShopifyAdjustFailedException f && f.probeStale();
            }
            if (cls == ShopifyAdjustFailedException.FailureClass.NEVER_SENT) sentKey = null;
            if (resend && sentBaseline == null) sentBaseline = resendBaseline;
            log.warn("Shopify inventory adjust failed: trigger={} triggerId={} variant={} class={} probeStale={} error={}",
                     triggerType, triggerId, variantId, cls.db(), probeStale, error);
            markIncrementResult(tenantId, triggerType, triggerId, variantId, locationId,
                p.shopifyInventoryItemId(), p.shopifyLocationId(), "failed", error, cls, sentBaseline, sentKey,
                probeStale);
        }
    }

    // ── Failed-increment recovery (Part D) ──────────────────────────────────────

    public record RetryResult(int due, int attempted, int applied, int skippedAmbiguousExpired,
                              IncrementRecoveryRules.SetupProblem blockedBy) {}

    private record FailedClaim(UUID variantId, UUID locationId, int delta, String triggerType, String triggerId,
                               String failureClass, Integer changeFromQuantity, String sentKey,
                               int attemptCount, boolean ambiguousExpired, boolean olderThanConfirm, boolean legacy,
                               boolean probeStale) {}

    private static final String FAILED_CLAIM_COLUMNS =
        "SELECT sia.variant_id, sia.location_id, sia.delta, sia.trigger_type, sia.trigger_id, sia.failure_class, " +
        "       sia.change_from_quantity, sia.sent_idempotency_key, sia.attempt_count, " +
        "       COALESCE(" + IncrementRecoveryRules.AMBIGUOUS_EXPIRED_SQL + ", false) AS ambiguous_expired, " +
        "       COALESCE(sia.first_attempt_at, sia.created_at) < now() - interval '" +
                IncrementRecoveryRules.CONFIRM_AFTER_HOURS + " hours' AS older_than_confirm, sia.legacy, " +
        "       COALESCE(" + IncrementRecoveryRules.PROBE_STALE_SQL + ", false) AS probe_stale " +
        "FROM shopify_inventory_adjustments sia ";

    private static FailedClaim failedClaim(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new FailedClaim(rs.getObject("variant_id", UUID.class), rs.getObject("location_id", UUID.class),
            rs.getInt("delta"), rs.getString("trigger_type"), rs.getString("trigger_id"), rs.getString("failure_class"),
            (Integer) rs.getObject("change_from_quantity"), rs.getString("sent_idempotency_key"),
            rs.getInt("attempt_count"), rs.getBoolean("ambiguous_expired"), rs.getBoolean("older_than_confirm"),
            rs.getBoolean("legacy"), rs.getBoolean("probe_stale"));
    }

    /**
     * The retry job's per-tenant pass (TenantContext set by the caller): every failed, non-legacy
     * increment claim whose next attempt is due. A tenant-level setup problem blocks the whole pass —
     * no attempt is spent (the inventory_increment_sync_failed exception names the fix). Each retry
     * goes through the existing claim (failed → pending) and resends the claim's ORIGINAL positive
     * delta — never recomputed — to the Traced location:
     *   never_sent → same key, fresh baseline;
     *   rejected   → new key (claim key + attempt number), fresh baseline;
     *   ambiguous  → identical resend (same key, same sent baseline) while the key is < 20 h old;
     *                after that, no retry (alert only).
     */
    public RetryResult retryDueIncrements() {
        UUID tenantId = TenantContext.require();
        List<FailedClaim> due = tx.execute(st -> jdbc.query(
            FAILED_CLAIM_COLUMNS + "WHERE sia.tenant_id = ? AND " + IncrementRecoveryRules.DUE_SQL +
            " ORDER BY sia.next_attempt_at LIMIT 200",
            (rs, i) -> failedClaim(rs), tenantId));
        if (due == null || due.isEmpty()) return new RetryResult(0, 0, 0, 0, null);

        IncrementRecoveryRules.SetupProblem blocked = tx.execute(st -> IncrementRecoveryRules.setupProblem(jdbc, tenantId));
        if (blocked != null) {
            log.info("Increment retry: tenant={} {} due claim(s) blocked by {} — no attempt spent",
                tenantId, due.size(), blocked);
            return new RetryResult(due.size(), 0, 0, 0, blocked);
        }

        int attempted = 0, applied = 0, expired = 0;
        for (FailedClaim c : due) {
            if (c.ambiguousExpired()) {
                // Too late to resend identically — stop scheduling; the detector alerts.
                tx.execute(st -> jdbc.update(
                    "UPDATE shopify_inventory_adjustments SET next_attempt_at = NULL " +
                    "WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ? AND variant_id = ? AND location_id = ?",
                    tenantId, c.triggerType(), c.triggerId(), c.variantId(), c.locationId()));
                expired++;
                continue;
            }
            if (retryClaim(tenantId, c, false)) {
                attempted++;
                String status = tx.execute(st -> jdbc.queryForObject(
                    "SELECT status FROM shopify_inventory_adjustments " +
                    "WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ? AND variant_id = ? AND location_id = ?",
                    String.class, tenantId, c.triggerType(), c.triggerId(), c.variantId(), c.locationId()));
                if ("applied".equals(status)) applied++;
            }
        }
        return new RetryResult(due.size(), attempted, applied, expired, null);
    }

    /** Reclaims (failed → pending, the existing claim path) and attempts one retry; false when the
     *  claim was not reclaimable (someone else holds it, or it's no longer failed). */
    private boolean retryClaim(UUID tenantId, FailedClaim c, boolean manual) {
        ObjectNode payload = mapper.createObjectNode()
            .put("reason", reasonFor(c.triggerType())).put("delta", c.delta())
            .put("retryAttempt", c.attemptCount() + 1).put("manual", manual);
        if (!claim(tenantId, UUID.randomUUID(), c.variantId(), c.locationId(), c.delta(),
                   c.triggerType(), c.triggerId(), payload)) {
            return false;
        }
        int attemptNo = c.attemptCount() + 1;
        String claimKey = ShopifyGateway.idempotencyKey(tenantId, c.triggerType(), c.triggerId(), c.variantId(), c.locationId());
        ShopifyAdjustFailedException.FailureClass cls = ShopifyAdjustFailedException.FailureClass.fromDb(c.failureClass());

        // A probeStale claim is never re-checked: its identical re-send already came back without replaying a
        // success. It reaches here only through the confirmed manual repush, which sends it as a NEW send below.
        if (cls == ShopifyAdjustFailedException.FailureClass.AMBIGUOUS && !c.ambiguousExpired() && !c.probeStale()
                && c.sentKey() != null) {
            attemptIncrement(tenantId, c.variantId(), c.locationId(), c.delta(), c.triggerType(), c.triggerId(),
                reasonFor(c.triggerType()), c.sentKey(), c.changeFromQuantity(), true);
        } else if (cls == ShopifyAdjustFailedException.FailureClass.NEVER_SENT) {
            // Nothing ever reached Shopify under the key this claim last used — the same key is safe.
            attemptIncrement(tenantId, c.variantId(), c.locationId(), c.delta(), c.triggerType(), c.triggerId(),
                reasonFor(c.triggerType()), c.sentKey() != null ? c.sentKey() : claimKey, null, false);
        } else {
            // rejected — and, only through the confirmed manual repush, an expired ambiguous claim:
            // a NEW key, fresh baseline, the original delta.
            attemptIncrement(tenantId, c.variantId(), c.locationId(), c.delta(), c.triggerType(), c.triggerId(),
                reasonFor(c.triggerType()),
                IncrementRecoveryRules.retryKey(tenantId, c.triggerType(), c.triggerId(), c.variantId(), c.locationId(), attemptNo),
                null, false);
        }
        return true;
    }

    private static String reasonFor(String triggerType) {
        return switch (triggerType) {
            case "receiving_session" -> "received";
            case "stock_take_found" -> "correction";
            case "transfer_return" -> "movement_received";
            case "plan_release" -> "correction";
            default -> "restock";
        };
    }

    /**
     * Manual repush of one failed increment claim (receiving_session / return_inspection / hold_exit).
     * Legacy claims are NOT repushable (409 LEGACY_NOT_REPUSHABLE) — they are reconciled by hand and
     * cleared by resolving the exception. Requires confirmOld when the claim's first attempt is more
     * than 24 h old, or when it is ambiguous past the identical-resend window (the person has checked
     * Shopify). 404 no such claim, 409 not failed / legacy / needs confirmation / setup problem.
     */
    public void repushFailedIncrement(String triggerType, String triggerId, UUID variantId, boolean confirmOld) {
        UUID tenantId = TenantContext.require();
        if (!IncrementRecoveryRules.INCREMENT_TRIGGERS.contains(triggerType)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "triggerType must be receiving_session, return_inspection, hold_exit, stock_take_found, transfer_return or plan_release");
        }
        List<FailedClaim> rows = tx.execute(st -> jdbc.query(
            FAILED_CLAIM_COLUMNS + "WHERE sia.tenant_id = ? AND sia.trigger_type = ? AND sia.trigger_id = ? " +
            "  AND sia.variant_id = ? AND sia.status = 'failed'",
            (rs, i) -> failedClaim(rs), tenantId, triggerType, triggerId, variantId));
        if (rows == null || rows.isEmpty()) {
            Integer exists = tx.execute(st -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = ? " +
                "AND trigger_id = ? AND variant_id = ?", Integer.class, tenantId, triggerType, triggerId, variantId));
            if (exists == null || exists == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No adjustment found for " + triggerType + "/" + triggerId);
            }
            Integer superseded = tx.execute(st -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = ? " +
                "AND trigger_id = ? AND variant_id = ? AND status = '" + SUPERSEDED_BY_SEED + "'",
                Integer.class, tenantId, triggerType, triggerId, variantId));
            if (superseded != null && superseded > 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "SUPERSEDED_BY_SEED: the stock seed already pushed this variant's current quantity to Shopify " +
                    "— sending this update again would count those units twice");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Adjustment is not in 'failed' status");
        }
        FailedClaim c = rows.get(0);
        if (c.legacy()) {
            // The pre-recovery backlog is reconciled by hand, never replayed: Shopify may have been
            // corrected since, and the seed pushes CURRENT stock — a replay would double count.
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "LEGACY_NOT_REPUSHABLE: this update failed before automatic recovery existed — reconcile it " +
                "manually in Shopify and resolve the exception; it is never replayed");
        }
        if ((c.olderThanConfirm() || c.ambiguousExpired() || c.probeStale()) && !confirmOld) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "CONFIRMATION_REQUIRED: this update is more than 24 hours old (or its first send may have landed) — " +
                "check the variant's quantity in Shopify, then confirm to send it");
        }
        IncrementRecoveryRules.SetupProblem blocked = tx.execute(st -> IncrementRecoveryRules.setupProblem(jdbc, tenantId));
        if (blocked != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, blocked.fixEn);
        }
        // A manual resend of an expired-ambiguous claim is a deliberate NEW send after the person's check.
        // Same for a probeStale claim (its recovery check came back stale): the person confirmed it didn't land.
        FailedClaim toSend = c.ambiguousExpired() || c.probeStale()
            ? new FailedClaim(c.variantId(), c.locationId(), c.delta(), c.triggerType(), c.triggerId(), "rejected",
                c.changeFromQuantity(), c.sentKey(), c.attemptCount(), true, c.olderThanConfirm(), false, c.probeStale())
            : c;
        if (!retryClaim(tenantId, toSend, true)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Adjustment is already being retried");
        }
    }

    // ── The Traced location in Shopify (V196, 2026-10-30) ───────────────────────

    /** An increment that failed because of the Traced location: Shopify's activation answer while it was
     *  deactivated / deleted, or Traced's own hold while it was flagged (alias sia). */
    public static final String LOCATION_FAILURE_SQL =
        "(sia.error ILIKE '%because the location was deactivated%' OR sia.error ILIKE '%because the location wasn''t found%' " +
        " OR sia.error ILIKE '%because the location was not found%' OR sia.error LIKE 'Held — the Traced location%')";

    /** Exhausted live claims (attempts used up, nothing ever sent) that failed because of the location (alias sia). */
    static final String LOCATION_EXHAUSTED_SQL =
        "sia.status = 'failed' AND sia.failure_class = 'never_sent' AND " + LOCATION_FAILURE_SQL +
        " AND ((" + IncrementRecoveryRules.FAILED_LIVE_SQL + " AND sia.attempt_count >= " + IncrementRecoveryRules.MAX_ATTEMPTS + ") " +
        "   OR (sia.trigger_type IN " + PieceShopifyRules.PIECE_TRIGGERS_SQL + " AND " + PieceShopifyRules.LIVE_SQL +
        "       AND sia.attempt_count >= " + PieceShopifyRules.MAX_ATTEMPTS + "))";

    /**
     * The Traced location is active again (ShopifyLocationCheckService): every failed live increment that still has
     * attempts is made due now, so the next retry pass sends each once through its claim (failed → pending). Piece
     * claims, transfers, held stock-take pushes and exchange dispatches are picked up by their own senders, which
     * waited on the hold. Returns how many increments were released.
     */
    public int releaseHeldIncrements(UUID tenantId) {
        Integer n = tx.execute(st -> jdbc.update(
            "UPDATE shopify_inventory_adjustments sia SET next_attempt_at = now() " +
            "WHERE sia.tenant_id = ? AND " + IncrementRecoveryRules.FAILED_LIVE_SQL +
            "  AND sia.attempt_count BETWEEN 1 AND " + (IncrementRecoveryRules.MAX_ATTEMPTS - 1), tenantId));
        return n == null ? 0 : n;
    }

    /**
     * The hold is gone: sends this tenant's queued piece claims now, whatever their age (the sweep leaves claims under a
     * minute old to their own after-commit push — a held claim's push already returned). pushPieceClaimNow's conditional
     * UPDATE is the one-sender guard, so an overlap with that push or the sweep sends nothing twice.
     */
    public int releaseHeldPieceClaims(UUID tenantId) {
        List<Long> queued = tx.execute(st -> jdbc.queryForList(
            "SELECT sia.id FROM shopify_inventory_adjustments sia WHERE sia.tenant_id = ? AND sia.status = 'queued' " +
            "  AND sia.trigger_type IN " + PieceShopifyRules.PIECE_TRIGGERS_SQL + " AND " + PieceShopifyRules.LIVE_SQL +
            " ORDER BY sia.created_at, sia.id LIMIT 200", Long.class, tenantId));
        if (queued == null) return 0;
        for (Long id : queued) pushPieceClaimNow(tenantId, id, false);
        return queued.size();
    }

    public record ResendResult(int increments, int pieces, int applied) {}

    /**
     * Owner's "Re-send failed updates" (Settings › Connections): the claims that used up their attempts while the
     * Traced location was inactive / deleted — nothing of them ever reached Shopify (never_sent), so each goes out
     * once more through the NORMAL path: increments through retryClaim (the same claim key), piece claims through
     * pushPieceClaimNow. A re-sent +N that applies triggers the arrival revisit (ArrivalRevisit), so the decrements
     * owed for its units are sent too. Refused (409) while updates are still held.
     */
    public ResendResult resendLocationFailures() {
        UUID tenantId = TenantContext.require();
        IncrementRecoveryRules.SetupProblem hold = tx.execute(st -> IncrementRecoveryRules.holdReason(jdbc, tenantId));
        if (hold != null) throw new ResponseStatusException(HttpStatus.CONFLICT, hold.fixEn);
        IncrementRecoveryRules.SetupProblem blocked = tx.execute(st -> IncrementRecoveryRules.setupProblem(jdbc, tenantId));
        if (blocked != null) throw new ResponseStatusException(HttpStatus.CONFLICT, blocked.fixEn);

        List<FailedClaim> increments = tx.execute(st -> jdbc.query(
            FAILED_CLAIM_COLUMNS + "WHERE sia.tenant_id = ? AND " + LOCATION_EXHAUSTED_SQL +
            "  AND sia.trigger_type IN " + IncrementRecoveryRules.INCREMENT_TRIGGERS_SQL +
            " ORDER BY sia.created_at, sia.id", (rs, i) -> failedClaim(rs), tenantId));
        int applied = 0;
        for (FailedClaim c : increments == null ? List.<FailedClaim>of() : increments) {
            if (retryClaim(tenantId, c, true) && "applied".equals(claimStatus(tenantId, c))) applied++;
        }
        List<Long> pieces = tx.execute(st -> jdbc.queryForList(
            "SELECT sia.id FROM shopify_inventory_adjustments sia WHERE sia.tenant_id = ? AND " + LOCATION_EXHAUSTED_SQL +
            "  AND sia.trigger_type IN " + PieceShopifyRules.PIECE_TRIGGERS_SQL + " ORDER BY sia.created_at, sia.id",
            Long.class, tenantId));
        for (Long id : pieces == null ? List.<Long>of() : pieces) {
            pushPieceClaimNow(tenantId, id, true);
            if ("applied".equals(tx.execute(st -> jdbc.queryForObject(
                    "SELECT status FROM shopify_inventory_adjustments WHERE id = ? AND tenant_id = ?", String.class, id, tenantId)))) {
                applied++;
            }
        }
        int incrementCount = increments == null ? 0 : increments.size();
        int pieceCount = pieces == null ? 0 : pieces.size();
        log.info("Shopify inventory: re-sent {} increment(s) and {} piece update(s) that failed on the Traced location " +
            "tenant={} applied={}", incrementCount, pieceCount, tenantId, applied);
        return new ResendResult(incrementCount, pieceCount, applied);
    }

    /** How many claims {@link #resendLocationFailures} would re-send now (Connections card). */
    public int countLocationFailures(UUID tenantId) {
        Integer n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM shopify_inventory_adjustments sia WHERE sia.tenant_id = ? AND " + LOCATION_EXHAUSTED_SQL,
            Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    private String claimStatus(UUID tenantId, FailedClaim c) {
        return tx.execute(st -> jdbc.queryForObject(
            "SELECT status FROM shopify_inventory_adjustments " +
            "WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ? AND variant_id = ? AND location_id = ?",
            String.class, tenantId, c.triggerType(), c.triggerId(), c.variantId(), c.locationId()));
    }

    // ── Shared guards / persistence ──────────────────────────────────────────

    /** Only is_fulfillment=true locations ever reach a Shopify call — any other location
     *  (showroom/branch/junk) is skipped entirely, not even a 'failed' row. */
    private boolean isFulfillmentLocation(UUID tenantId, UUID locationId, String triggerType, String triggerId) {
        Boolean isFulfillment = tx.execute(status ->
            jdbc.query(
                "SELECT is_fulfillment FROM locations WHERE id = ? AND tenant_id = ?",
                rs -> rs.next() ? rs.getBoolean(1) : null,
                locationId, tenantId));

        if (isFulfillment == null || !isFulfillment) {
            log.info("Shopify inventory sync skipped: location is not a fulfillment location " +
                      "trigger={} triggerId={} location={}", triggerType, triggerId, locationId);
            return false;
        }
        return true;
    }

    /**
     * Atomically claims the right to call Shopify for this exact (trigger, variant, location) —
     * claim-before-call, not check-before-call. A prior plain SELECT-then-INSERT has a race
     * window: two concurrent callers (a JobRunr retry overlapping the original, a duplicate
     * webhook) can both pass a SELECT before either has written a row, and both would then
     * call Shopify. Here the INSERT itself, gated by the V48 UNIQUE(trigger_type, trigger_id,
     * variant_id, location_id) constraint, IS the guard: only one of two concurrent INSERTs
     * for the same key can create the row (the loser blocks on the unique index until the
     * winner's transaction commits, then re-evaluates its own ON CONFLICT clause against the
     * now-committed row).
     *
     * ON CONFLICT DO UPDATE ... WHERE status = 'failed' — a prior FAILURE is reclaimable
     * (nothing was actually applied by it), but a prior 'pending' (in-flight, possibly on
     * another node right now) or 'applied' (already succeeded) row is not: the WHERE clause
     * fails to match, the DO UPDATE doesn't fire, and jdbc.update() reports 0 affected rows —
     * exactly the signal the caller needs to skip without ever touching Shopify.
     *
     * The claim is committed in its own short transaction (does not span the Shopify HTTP
     * call that follows) — see markResult() for the corresponding follow-up write.
     *
     * Known limitation: if the process crashes after a successful claim but before
     * markResult() runs, the row is stuck at 'pending' forever (the WHERE clause only
     * reclaims 'failed'). These triggers are fire-and-forget calls from a single synchronous
     * call site each (receiving close, restock, damage) with no external retry mechanism
     * today, so this is an accepted, documented edge case rather than a silent bug — it needs
     * a stale-pending sweep only if/when these triggers grow a retry path.
     */
    private boolean claim(UUID tenantId, UUID batchId, UUID variantId, UUID locationId, int delta,
                          String triggerType, String triggerId, ObjectNode initialPayload) {
        return Boolean.TRUE.equals(tx.execute(status -> claimInCurrentTx(
            tenantId, batchId, variantId, locationId, delta, triggerType, triggerId, initialPayload, null)));
    }

    /** {@link #claim}'s body, on the caller's transaction — the restock path runs it under its
     *  per (order, variant) lock, in the same transaction as the double-count guard's read.
     *  sourceOrderId is set on the INSERT only (a reclaim never changes it). */
    private boolean claimInCurrentTx(UUID tenantId, UUID batchId, UUID variantId, UUID locationId, int delta,
                                     String triggerType, String triggerId, ObjectNode initialPayload,
                                     UUID sourceOrderId) {
        // Review mode S4 (V130): a simulated-courier tenant's own fixture variants (seeded, not from
        // Shopify — external_id isn't a gid://shopify/ id) are never synced: no claim row, so no
        // Shopify call and no failed claim / alert. Its real Shopify variants (the reviewer's store)
        // sync exactly as for any tenant. Callers treat "not claimed" as "nothing to do".
        if (isReviewFixtureVariant(tenantId, variantId, triggerType, triggerId)) return false;

        String payloadJsonTmp;
        try { payloadJsonTmp = mapper.writeValueAsString(initialPayload); }
        catch (Exception e) { payloadJsonTmp = "{}"; }

        int rows = jdbc.update(
            "INSERT INTO shopify_inventory_adjustments " +
            "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, source_order_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, 'pending', ?) " +
            "ON CONFLICT (trigger_type, trigger_id, variant_id, location_id) DO UPDATE " +
            "  SET status = 'pending', batch_id = EXCLUDED.batch_id, payload = EXCLUDED.payload " +
            "  WHERE shopify_inventory_adjustments.status = 'failed'",
            tenantId, batchId, variantId, locationId, delta, triggerType, triggerId, payloadJsonTmp, sourceOrderId);

        return rows > 0;
    }

    private boolean isReviewFixtureVariant(UUID tenantId, UUID variantId, String triggerType, String triggerId) {
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM tenant_courier_simulation WHERE tenant_id = ?) " +
                "   AND EXISTS (SELECT 1 FROM variants WHERE id = ? AND tenant_id = ? " +
                "                 AND external_id NOT LIKE 'gid://shopify/%')",
                Boolean.class, tenantId, variantId, tenantId))) {
            log.info("Review mode: skipped Shopify inventory claim for non-Shopify variant {} " +
                     "(trigger={} triggerId={})", variantId, triggerType, triggerId);
            return true;
        }
        return false;
    }

    /** markResult() for an increment attempt (Part D): also records the failure class, the baseline
     *  and key that were SENT (null when nothing was sent), and the attempt bookkeeping + backoff. */
    private void markIncrementResult(UUID tenantId, String triggerType, String triggerId,
                                     UUID variantId, UUID locationId,
                                     String shopifyInventoryItemId, String shopifyLocationId,
                                     String status, String error,
                                     ShopifyAdjustFailedException.FailureClass failureClass,
                                     Integer sentBaseline, String sentKey) {
        markIncrementResult(tenantId, triggerType, triggerId, variantId, locationId, shopifyInventoryItemId,
            shopifyLocationId, status, error, failureClass, sentBaseline, sentKey, false);
    }

    /** probeStale: a recovery check came back without replaying a success — no next attempt is scheduled and the
     *  claim's payload is marked (IncrementRecoveryRules.PROBE_STALE_SQL), so the gave-up alert fires. */
    private void markIncrementResult(UUID tenantId, String triggerType, String triggerId,
                                     UUID variantId, UUID locationId,
                                     String shopifyInventoryItemId, String shopifyLocationId,
                                     String status, String error,
                                     ShopifyAdjustFailedException.FailureClass failureClass,
                                     Integer sentBaseline, String sentKey, boolean probeStale) {
        boolean failed = "failed".equals(status);
        boolean markProbeStale = failed && probeStale;
        List<ArrivalRevisit.Flipped> revisited = new java.util.ArrayList<>();
        Boolean recorded = tx.execute(txStatus -> {
            // The seed may have superseded this claim while its attempt was in flight (it was 'pending').
            // A late failure never brings it back to 'failed' (that would re-arm a retry the seed made
            // redundant); a late success is recorded as the truth, loudly, because Shopify may now count
            // those units twice.
            Map<String, Object> current = jdbc.query(
                "SELECT status, delta FROM shopify_inventory_adjustments " +
                "WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ? AND variant_id = ? AND location_id = ? " +
                "FOR UPDATE",
                rs -> rs.next() ? Map.<String, Object>of("status", rs.getString(1), "delta", rs.getInt(2)) : null,
                tenantId, triggerType, triggerId, variantId, locationId);
            if (current != null && SUPERSEDED_BY_SEED.equals(current.get("status"))) {
                if (failed) {
                    log.info("Shopify inventory: late failure ignored — claim already superseded by the seed " +
                             "trigger={} triggerId={} variant={}", triggerType, triggerId, variantId);
                    return false;
                }
                log.warn("Shopify inventory: applied after superseded by seed — possible double count of {} units " +
                         "for variant {} (trigger={} triggerId={} location={})",
                         current.get("delta"), variantId, triggerType, triggerId, locationId);
            }
            if (failed) ShopifyLocationState.noteFailure(jdbc, tenantId, locationId, error);
            boolean updated = jdbc.update(
                "UPDATE shopify_inventory_adjustments SET " +
                "  status = ?, error = ?, " +
                "  shopify_inventory_item_id = COALESCE(?, shopify_inventory_item_id), " +
                "  shopify_location_id = COALESCE(?, shopify_location_id), " +
                "  failure_class = CASE WHEN ?::text IN ('never_sent', 'rejected') AND " + ON_DELETED_VARIANT_SQL +
                "                       THEN 'variant_deleted' ELSE ?::text END, " +
                "  change_from_quantity = CASE WHEN ?::text IS NOT NULL THEN ?::int ELSE change_from_quantity END, " +
                "  sent_key_first_at = CASE WHEN ?::text IS NOT NULL AND ?::text IS DISTINCT FROM sent_idempotency_key " +
                "                           THEN now() ELSE sent_key_first_at END, " +
                "  sent_idempotency_key = COALESCE(?::text, sent_idempotency_key), " +
                "  first_attempt_at = COALESCE(first_attempt_at, now()), " +
                "  last_attempt_at = now(), " +
                "  next_attempt_at = " + (failed && !markProbeStale
                    ? "CASE WHEN ?::text IN ('never_sent', 'rejected') AND " + ON_DELETED_VARIANT_SQL + " THEN NULL ELSE "
                      + IncrementRecoveryRules.NEXT_ATTEMPT_AFTER_FAILURE_SQL + " END" : "NULL") + ", " +
                (markProbeStale ? "  payload = COALESCE(payload, '{}'::jsonb) || jsonb_build_object('" +
                    IncrementRecoveryRules.PROBE_STALE_KEY + "', true), " : "") +
                "  attempt_count = attempt_count + 1, " +
                "  applied_at = CASE WHEN ? = 'applied' THEN now() ELSE applied_at END " +
                "WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ? " +
                "  AND variant_id = ? AND location_id = ?",
                incrementResultArgs(status, error, shopifyInventoryItemId, shopifyLocationId,
                    failed && failureClass != null ? failureClass.db() : null, failed && !markProbeStale,
                    sentKey, sentBaseline, tenantId, triggerType, triggerId, variantId, locationId)) > 0;
            // Drift fix (2026-10-30): this receipt's units are in Shopify's count now — the departures skipped while
            // they weren't (and still away) are owed. Flipped to 'queued' in THIS transaction (ArrivalRevisit).
            if (updated && "applied".equals(status) && "receiving_session".equals(triggerType)) {
                revisited.addAll(ArrivalRevisit.afterArrival(jdbc, tenantId, triggerId, variantId));
            }
            return updated;
        });
        sendRevisited(tenantId, revisited);

        if (failed && Boolean.TRUE.equals(recorded)) {
            log.warn("Shopify inventory adjustment recorded as failed: trigger={} triggerId={} variant={} class={} error={}",
                     triggerType, triggerId, variantId, failureClass == null ? null : failureClass.db(), error);
        }
    }

    /** Sends what an arrival revisit flipped to 'queued' (after its transaction committed) through each trigger's own
     *  sender — the same one-sender guards as the sweep, so an overlap with it sends nothing twice. */
    private void sendRevisited(UUID tenantId, List<ArrivalRevisit.Flipped> revisited) {
        if (revisited.isEmpty()) return;
        log.info("Shopify inventory: {} skipped departure(s) owed now that their arrival applied tenant={}",
            revisited.size(), tenantId);
        boolean exchange = false;
        for (ArrivalRevisit.Flipped f : revisited) {
            if ("exchange_dispatch".equals(f.triggerType())) { exchange = true; continue; }
            try {
                pushPieceClaimNow(tenantId, f.id(), false);
            } catch (Exception e) {
                log.warn("Shopify inventory: revisited claim {} not sent now — the sweep sends it: {}", f.id(), e.getMessage());
            }
        }
        if (exchange) resumeHeldExchangeDispatches(tenantId);
    }

    /** Follow-up write after the Shopify call (or after a precondition failure) — a plain
     *  UPDATE by the same unique key the claim used, run in its own short transaction after
     *  the HTTP call has already returned. shopifyInventoryItemId/shopifyLocationId are
     *  COALESCEd so a later call never blanks out a value a concurrent/prior call resolved. */
    private void markResult(UUID tenantId, String triggerType, String triggerId,
                            UUID variantId, UUID locationId,
                            String shopifyInventoryItemId, String shopifyLocationId,
                            String status, String error) {
        tx.execute(txStatus -> {
            if ("failed".equals(status)) ShopifyLocationState.noteFailure(jdbc, tenantId, locationId, error);
            jdbc.update(
                "UPDATE shopify_inventory_adjustments SET " +
                "  status = ?, error = ?, " +
                "  shopify_inventory_item_id = COALESCE(?, shopify_inventory_item_id), " +
                "  shopify_location_id = COALESCE(?, shopify_location_id) " +
                "WHERE tenant_id = ? AND trigger_type = ? AND trigger_id = ? " +
                "  AND variant_id = ? AND location_id = ?",
                status, error, shopifyInventoryItemId, shopifyLocationId,
                tenantId, triggerType, triggerId, variantId, locationId);
            return null;
        });

        if ("failed".equals(status)) {
            log.warn("Shopify inventory adjustment recorded as failed: trigger={} triggerId={} variant={} error={}",
                     triggerType, triggerId, variantId, error);
        }
    }
}
