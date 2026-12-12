package com.traceability.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.integrations.shopify.ShopifyAmbiguousException;
import com.traceability.integrations.shopify.ShopifyException;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyMainLevelInactiveException;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Issue 2 (2026-10-08; approved: model (b), sync by custody) — a transfer's send-time Shopify
 * decrement. Traced still writes ONLY to the Traced Main Warehouse (no mirroring, no new locations).
 *
 * Send (TransferService.markSent for send-and-back / bring-back, closeOneWay for a permanent move):
 * the destination's locations.shopify_sync_mode is snapshot onto the transfer; in 'remove' mode the
 * pieces that left the MAIN warehouse (transfer_pieces.from_location_id) are decremented there —
 * ONE transfer_shopify_syncs claim per transfer, ONE pushTransferOut call (−N per variant). 'leave'
 * → nothing at all. Not from the main warehouse / no main warehouse / main not linked / Shopify not
 * counting there yet (PieceShopifyRules.setup — V167 shopify_counting_source) → a 'skipped' row with
 * the reason (never a silent skip). A piece whose own arrival never reached Shopify
 * (PieceShopifyRules.arrival) is left out of the −N and listed in the claim's payload.excluded.
 *
 * Claim-before-call: {@link #claimSend} runs in the caller's transaction ('queued'); after commit
 * {@link #push} takes it queued→pending (a conditional UPDATE — the one-sender guard), makes ONE
 * attempt, and records 'pushed' | 'failed' (definitive — nothing applied) | 'failed_ambiguous'
 * (no confirmed response — NEVER sent again automatically; the void_hold_sync_failed alert asks a
 * person to verify in Shopify). {@link #sweep} sends claims still 'queued' (repair rows, a crash
 * before the async push) and re-sends 'failed' (definitive) up to {@link #MAX_ATTEMPTS}; a send
 * stuck 'pending' for 15 min becomes 'failed_ambiguous'. A retry of any step never double-applies:
 * the claim row is per transfer, and only queued/failed rows are ever (re)sent.
 *
 * The per-piece +1 when a piece comes back to the main warehouse is ShopifyInventoryService
 * .onTransferReturn (the existing increment path); {@link #RETURN_COUNTED_SQL} decides it.
 */
@Service
public class TransferShopifySync {

    private static final Logger log = LoggerFactory.getLogger(TransferShopifySync.class);
    static final int MAX_ATTEMPTS = 5;
    /** B1: the reason a piece that left damaged is left out of the send's −N (payload.excluded / a skipped claim). */
    static final String SENT_DAMAGED = "sent_damaged";

    private final JdbcTemplate         jdbc;
    private final TransactionTemplate  tx;
    private final ShopifyGateway       shopify;
    private final ShopifyTokenProvider tokenProvider;
    private final StoreRepository      storeRepository;
    private final ObjectMapper         mapper;
    private final InventoryItemIdService itemIds;
    private final TransferShopifySync  self;

    public TransferShopifySync(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyGateway shopify,
                               ShopifyTokenProvider tokenProvider, StoreRepository storeRepository,
                               ObjectMapper mapper, @Lazy TransferShopifySync self) {
        this.jdbc            = jdbc;
        this.tx              = new TransactionTemplate(txm);
        this.shopify         = shopify;
        this.tokenProvider   = tokenProvider;
        this.storeRepository = storeRepository;
        this.mapper          = mapper;
        this.itemIds         = new InventoryItemIdService(jdbc, txm, shopify);
        this.self            = self;
    }

    /**
     * THE rule (alias {@code tp_out} = the transfer_pieces row of the transfer that took the piece OUT
    /**
     * When the pieces of transfer {@code alias} left their location — THE one definition (also inlined,
     * verbatim, in scripts/ops/2026-10-08-transfer-shopify-repair.sql). A permanent move leaves when it
     * closes; a send-and-back when it is marked sent — transfers sent before V118 have no sent_at, so
     * their reconcile start, else their creation, stands in (they are past 'preparing' by then).
     */
    static String departedAtSql(String alias) {
        return "(CASE WHEN " + alias + ".transfer_mode = 'relocate_out' THEN " + alias + ".closed_at " +
               "      ELSE COALESCE(" + alias + ".sent_at, " + alias + ".reconcile_started_at, " + alias + ".created_at) END)";
    }

    /**
     * THE rule (alias {@code tp_out} = the transfer_pieces row of the transfer that took the piece OUT
     * of the main warehouse, {@code t_out} that transfer): did that departure leave Shopify's Traced
     * Main Warehouse count? Only while Shopify counts there (V167 shopify_counting_source — the same
     * gate as the send), and then: the transfer's send decrement was pushed and counted this piece, or
     * it went out before the tenant's initial seed (the seed counted only pieces at the main warehouse,
     * so it never counted this one; a tenant counting through receiving has no seed — that branch is
     * then false). Then its return gets +1; otherwise (mode 'leave', a skipped / failed / ambiguous
     * send, a piece left out because its arrival never reached Shopify) the return writes nothing.
     */
    static final String RETURN_COUNTED_SQL =
        "(shopify_counting_source(t_out.tenant_id) IS NOT NULL AND " +
        "(EXISTS (SELECT 1 FROM transfer_shopify_syncs y WHERE y.tenant_id = t_out.tenant_id " +
        "         AND y.transfer_id = t_out.id AND y.status = 'pushed' " +
        "         AND jsonb_exists(y.piece_ids, tp_out.piece_id)) " +
        " OR (SELECT MIN(seed.created_at) FROM shopify_inventory_adjustments seed " +
        "     WHERE seed.tenant_id = t_out.tenant_id AND seed.trigger_type = 'initial_seed' " +
        "       AND seed.status = 'applied') > " + pieceDepartedAtSql() + ")) ";

    /**
     * Bazar top-up (V245, approved 2026-11-27): when THIS piece left — a piece sent in a top-up batch of a bazar
     * transfer left when its batch was sent, not when the transfer was first sent ({@link #departedAtSql}).
     * Aliases {@code tp_out} / {@code t_out} as {@link #RETURN_COUNTED_SQL}.
     */
    static String pieceDepartedAtSql() {
        return "COALESCE((SELECT b.sent_at FROM transfer_send_batches b WHERE b.id = tp_out.batch_id " +
               "AND b.tenant_id = tp_out.tenant_id), " + departedAtSql("t_out") + ")";
    }

    // ── Phase A: the claim, in the send transaction ─────────────────────────────

    /**
     * Snapshots the destination's mode onto the transfer and writes its one claim row (queued, or
     * skipped with a reason; nothing in 'leave' mode). Call inside the transaction that moves the
     * transfer to sent / closed; the push is registered for after its commit.
     */
    public void claimSend(UUID tenantId, UUID transferId) {
        String mode = snapshotMode(tenantId, transferId);
        claim(tenantId, transferId, null, mode);
    }

    /**
     * Bazar top-up (V245): the claim of ONE batch sent on an already-sent bazar transfer — the same rules as
     * {@link #claimSend}, over the pieces sent in that batch only, under the transfer's EXISTING mode snapshot (never
     * taken again: the bazar's Remove / Keep choice is final at Mark sent). 'leave' → nothing. One row per batch
     * (UNIQUE batch_id); its push key carries the batch, so Shopify never folds it into the first send. Call inside
     * the transaction that sends the batch.
     */
    public void claimBatchSend(UUID tenantId, UUID transferId, UUID batchId) {
        if (batchId == null) throw new IllegalArgumentException("batchId");
        String mode = jdbc.queryForObject("SELECT shopify_sync_mode FROM transfers WHERE id = ? AND tenant_id = ?",
            String.class, transferId, tenantId);
        if (mode == null) throw new IllegalStateException("transfer " + transferId + " was never sent");
        claim(tenantId, transferId, batchId, mode);
    }

    /** Snapshots the governing mode onto the transfer (the first send only) and returns it. */
    private String snapshotMode(UUID tenantId, UUID transferId) {
        Map<String, Object> t = jdbc.queryForMap(
            "SELECT tr.transfer_mode, tr.destination_location_id, tr.source_location_id, " +
            "       dl.is_fulfillment AS dest_is_main, dl.shopify_sync_mode AS dest_mode, " +
            "       sl.shopify_sync_mode AS src_mode " +
            "FROM transfers tr JOIN locations dl ON dl.id = tr.destination_location_id " +
            "LEFT JOIN locations sl ON sl.id = tr.source_location_id " +
            "WHERE tr.id = ? AND tr.tenant_id = ?", transferId, tenantId);
        // The mode that governs this trip: the non-main end's (a bring-back's destination is main).
        String mode = Boolean.TRUE.equals(t.get("dest_is_main"))
            ? (String) t.get("src_mode") : (String) t.get("dest_mode");
        jdbc.update("UPDATE transfers SET shopify_sync_mode = ? WHERE id = ? AND tenant_id = ?",
            mode, transferId, tenantId);
        return mode;
    }

    /** The claim of the first send ({@code batchId} null) or of one top-up batch. */
    private void claim(UUID tenantId, UUID transferId, UUID batchId, String mode) {
        if ("leave".equals(mode)) return;   // Shopify unchanged: zero writes

        PieceShopifyRules.Setup setup = PieceShopifyRules.setup(jdbc, tenantId);
        if (setup.mainId() == null) { skip(tenantId, transferId, batchId, null, PieceShopifyRules.NO_MAIN_WAREHOUSE, null); return; }
        UUID mainId = setup.mainId();

        // Pieces that left the MAIN warehouse on this trip (a bring-back's never did).
        List<Map<String, Object>> leaving = jdbc.queryForList(
            "SELECT tp.piece_id, p.variant_id, tp.status_at_send FROM transfer_pieces tp JOIN pieces p ON p.id = tp.piece_id " +
            "WHERE tp.transfer_id = ? AND tp.tenant_id = ? AND tp.from_location_id = ? " +
            "  AND (tp.outcome IS NULL OR tp.outcome = 'relocated') " +
            "  AND tp.batch_id IS NOT DISTINCT FROM ? " +
            "ORDER BY tp.created_at, tp.id", transferId, tenantId, mainId, batchId);
        if (leaving.isEmpty()) { skip(tenantId, transferId, batchId, mainId, "not_from_main_warehouse", null); return; }
        // Not linked, or linked but Shopify not counting there yet (no applied seed and no applied
        // receiving claim — PieceShopifyRules.NOT_COUNTING): nothing of Traced's is in that count.
        if (setup.skipReason() != null) { skip(tenantId, transferId, batchId, mainId, setup.skipReason(), null); return; }

        Map<String, Integer> deltas = new LinkedHashMap<>();
        List<String> pieceIds = new ArrayList<>();
        List<Map<String, String>> excluded = new ArrayList<>();
        for (Map<String, Object> r : leaving) {
            String pieceId = (String) r.get("piece_id");
            // B1 (2026-12-01): a piece that left DAMAGED is not in Shopify's available count (its damage move put it in
            // the damaged bucket, or it was damaged at return inspection and never counted) — never in the −N.
            if ("damaged".equals(r.get("status_at_send"))) {
                excluded.add(Map.of("piece_id", pieceId, "variant_id", r.get("variant_id").toString(),
                    "reason", SENT_DAMAGED));
                continue;
            }
            // The same per-piece arrival rule as every Lookup departure: a piece Shopify never counted
            // at main (its receiving +1 never applied) is not taken out of that count.
            PieceShopifyRules.Verdict arrival = PieceShopifyRules.arrival(jdbc, tenantId, pieceId, setup);
            if (!arrival.write()) {
                excluded.add(Map.of("piece_id", pieceId, "variant_id", r.get("variant_id").toString(),
                    "reason", arrival.skipReason()));
                continue;
            }
            deltas.merge(r.get("variant_id").toString(), 1, Integer::sum);
            pieceIds.add(pieceId);
        }
        String payload = excluded.isEmpty() ? "{}" : json(Map.of("excluded", excluded));
        if (pieceIds.isEmpty()) {
            boolean allDamaged = excluded.stream().allMatch(e -> SENT_DAMAGED.equals(e.get("reason")));
            skip(tenantId, transferId, batchId, mainId, allDamaged ? SENT_DAMAGED : PieceShopifyRules.ARRIVAL_NOT_COUNTED,
                payload);
            return;
        }
        UUID syncId = jdbc.query(
            "INSERT INTO transfer_shopify_syncs (tenant_id, transfer_id, batch_id, location_id, status, deltas, piece_ids, payload) " +
            "VALUES (?, ?, ?, ?, 'queued', ?::jsonb, ?::jsonb, ?::jsonb) " + onConflict(batchId) + " RETURNING id",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
            tenantId, transferId, batchId, mainId, json(deltas), json(pieceIds), payload);
        if (!excluded.isEmpty()) {
            log.info("Transfer {} Shopify decrement leaves out {} piece(s) (sent damaged, or their arrival never reached Shopify)",
                transferId, excluded.size());
        }
        if (syncId != null) {
            ShopifyInventoryService.afterCommit(() -> self.push(tenantId, syncId));
        }
    }

    private void skip(UUID tenantId, UUID transferId, UUID batchId, UUID locationId, String reason, String payload) {
        log.info("Transfer {} {} Shopify decrement skipped: {}", transferId, batchId == null ? "" : "batch " + batchId, reason);
        jdbc.update(
            "INSERT INTO transfer_shopify_syncs (tenant_id, transfer_id, batch_id, location_id, status, reason, payload) " +
            "VALUES (?, ?, ?, ?, 'skipped', ?, ?::jsonb) " + onConflict(batchId),
            tenantId, transferId, batchId, locationId, reason, payload == null ? "{}" : payload);
    }

    /** V245: one claim per first send (partial unique, batch_id NULL) and one per batch. V296: send claims only. */
    private static String onConflict(UUID batchId) {
        return batchId == null ? "ON CONFLICT (transfer_id) WHERE batch_id IS NULL AND kind = 'send' DO NOTHING"
                               : "ON CONFLICT (batch_id) WHERE batch_id IS NOT NULL DO NOTHING";
    }

    /** The push's idempotency trigger id: the transfer for its first send (unchanged), {@code <transfer>:batch:<id>}
     *  for a top-up — a batch must never share the first send's key (Shopify's @idempotent would drop it). */
    static String pushTriggerId(UUID transferId, UUID batchId) {
        return batchId == null ? transferId.toString() : transferId + ":batch:" + batchId;
    }

    /** V296: a catch-up claim's own key — never the send's or another catch-up's. */
    static String catchUpTriggerId(UUID transferId, UUID syncId) {
        return transferId + ":catch_up:" + syncId;
    }

    // ── Catch-up (V296, approved by Marawan 2026-12-12) ─────────────────────────

    public static final String KIND_SEND = "send";
    public static final String KIND_CATCH_UP = "catch_up";
    /** A catch-up whose pieces came back before it was sent: nothing owed (their return wrote no +1 either). */
    static final String PIECE_RETURNED = "piece_returned";

    /**
     * Alias {@code y} = a catch-up row: it took (or may have taken) its pieces out of Shopify's count — pushed, or still
     * owed / unconfirmed. A definitely-failed row with no attempts left and a skipped row did not.
     */
    static final String CATCH_UP_LIVE_SQL =
        "(y.kind = 'catch_up' AND (y.status IN ('pushed', 'queued', 'pending', 'failed_ambiguous') " +
        " OR (y.status = 'failed' AND y.attempt_count < " + MAX_ATTEMPTS + ")))";

    /** Alias {@code y}: a catch-up row still in flight (sent nothing confirmed yet, may still send). */
    static final String CATCH_UP_IN_FLIGHT_SQL =
        "(y.kind = 'catch_up' AND (y.status IN ('queued', 'pending', 'failed_ambiguous') " +
        " OR (y.status = 'failed' AND y.attempt_count < " + MAX_ATTEMPTS + ")))";

    /** One piece's catch-up decision. {@code reason} names why not (null when eligible). */
    public record CatchUpCheck(String pieceId, String barcode, UUID transferId, UUID variantId, boolean eligible,
                               String reason) {}

    /**
     * May this piece get a departure catch-up now? THE rule (the ops endpoint's dry run and its apply, and the remap):
     * out_on_transfer on a send-and-back trip in 'remove' mode that took it out of the MAIN warehouse (not damaged),
     * the trip's send claim settled (pushed / skipped) without this piece, no catch-up already live for it, Shopify
     * counting at Main, and — unless {@code arrivalClaimedHere} (the remap claims the arrival in the same transaction;
     * the push then waits for it) — its arrival now counted at Main. Read in the caller's transaction.
     */
    public CatchUpCheck checkCatchUp(UUID tenantId, String pieceId, boolean arrivalClaimedHere) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT p.barcode, p.status::text AS status, p.variant_id, tp.transfer_id, tp.outcome, tp.batch_id, " +
            "       tp.from_location_id, tp.status_at_send, t.transfer_mode, t.status AS t_status, t.shopify_sync_mode " +
            "FROM pieces p " +
            "LEFT JOIN LATERAL (SELECT tp.* FROM transfer_pieces tp JOIN transfers t2 ON t2.id = tp.transfer_id " +
            "    AND t2.tenant_id = tp.tenant_id WHERE tp.piece_id = p.id AND tp.tenant_id = p.tenant_id " +
            "    ORDER BY t2.created_at DESC, t2.id DESC LIMIT 1) tp ON true " +
            "LEFT JOIN transfers t ON t.id = tp.transfer_id AND t.tenant_id = tp.tenant_id " +
            "WHERE p.tenant_id = ? AND p.id = ?", tenantId, pieceId);
        if (rows.isEmpty()) return new CatchUpCheck(pieceId, null, null, null, false, "piece_not_found");
        Map<String, Object> r = rows.get(0);
        String barcode = (String) r.get("barcode");
        UUID transferId = (UUID) r.get("transfer_id");
        UUID variantId = (UUID) r.get("variant_id");
        java.util.function.Function<String, CatchUpCheck> no =
            why -> new CatchUpCheck(pieceId, barcode, transferId, variantId, false, why);
        if (!"out_on_transfer".equals(r.get("status")) || transferId == null || r.get("outcome") != null) {
            return no.apply("not_out_on_transfer");
        }
        if (!"round_trip".equals(r.get("transfer_mode"))) return no.apply("not_send_and_back");
        if (!List.of("sent", "reconciling").contains(r.get("t_status"))) return no.apply("transfer_not_out");
        if (!"remove".equals(r.get("shopify_sync_mode"))) return no.apply("not_remove_mode");
        if ("damaged".equals(r.get("status_at_send"))) return no.apply(SENT_DAMAGED);
        PieceShopifyRules.Setup setup = PieceShopifyRules.setup(jdbc, tenantId);
        if (setup.mainId() == null) return no.apply(PieceShopifyRules.NO_MAIN_WAREHOUSE);
        if (setup.skipReason() != null) return no.apply(setup.skipReason());
        if (!setup.mainId().equals(r.get("from_location_id"))) return no.apply("not_from_main_warehouse");

        List<String> send = jdbc.queryForList(
            "SELECT y.status FROM transfer_shopify_syncs y WHERE y.tenant_id = ? AND y.transfer_id = ? " +
            "AND y.kind = 'send' AND y.batch_id IS NOT DISTINCT FROM ?", String.class, tenantId, transferId, r.get("batch_id"));
        if (send.isEmpty()) return no.apply("no_send_claim");
        if (!List.of("pushed", "skipped").contains(send.get(0))) return no.apply("send_claim_unsettled");
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM transfer_shopify_syncs y WHERE y.tenant_id = ? AND y.transfer_id = ? " +
                "  AND y.status = 'pushed' AND jsonb_exists(y.piece_ids, ?))",
                Boolean.class, tenantId, transferId, pieceId))) {
            return no.apply("departure_already_removed");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM transfer_shopify_syncs y WHERE y.tenant_id = ? AND y.transfer_id = ? " +
                "  AND " + CATCH_UP_LIVE_SQL + " AND jsonb_exists(y.piece_ids, ?))",
                Boolean.class, tenantId, transferId, pieceId))) {
            return no.apply("catch_up_in_flight");
        }
        if (!arrivalClaimedHere) {
            PieceShopifyRules.Verdict arrival = PieceShopifyRules.arrival(jdbc, tenantId, pieceId, setup);
            if (!arrival.write()) return no.apply(arrival.skipReason());
        }
        return new CatchUpCheck(pieceId, barcode, transferId, variantId, true, null);
    }

    /**
     * Claims ONE catch-up row per transfer for the given pieces (each must pass {@link #checkCatchUp} — checked again
     * here, under a per-transfer lock): 'queued', deltas −1 per piece per variant, piece_ids, payload.catch_up
     * {source}. Call inside the caller's transaction; nothing is sent here — the caller pushes after commit
     * ({@link #push} / {@link #pushNow}), else the sweep sends it. Returns the new row ids (empty when nothing was
     * eligible). Throws when a piece named is not eligible (the caller decides before calling).
     */
    public List<UUID> claimCatchUp(UUID tenantId, Collection<String> pieceIds, String source, boolean arrivalClaimedHere) {
        Map<UUID, List<CatchUpCheck>> byTransfer = new LinkedHashMap<>();
        for (String pieceId : new TreeSet<>(pieceIds)) {
            CatchUpCheck c = checkCatchUp(tenantId, pieceId, arrivalClaimedHere);
            if (c.transferId() != null) {
                jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?)::bigint)", rs -> null,
                    "transfer-catch-up:" + c.transferId());
                c = checkCatchUp(tenantId, pieceId, arrivalClaimedHere);   // again, under the lock
            }
            if (!c.eligible()) throw new IllegalStateException("piece " + pieceId + " not eligible: " + c.reason());
            byTransfer.computeIfAbsent(c.transferId(), k -> new ArrayList<>()).add(c);
        }
        UUID mainId = PieceShopifyRules.setup(jdbc, tenantId).mainId();
        List<UUID> ids = new ArrayList<>();
        for (Map.Entry<UUID, List<CatchUpCheck>> e : byTransfer.entrySet()) {
            Map<String, Integer> deltas = new LinkedHashMap<>();
            List<String> pieces = new ArrayList<>();
            for (CatchUpCheck c : e.getValue()) {
                deltas.merge(c.variantId().toString(), 1, Integer::sum);
                pieces.add(c.pieceId());
            }
            UUID id = jdbc.queryForObject(
                "INSERT INTO transfer_shopify_syncs (tenant_id, transfer_id, location_id, status, kind, source, deltas, " +
                "    piece_ids, payload) " +
                "VALUES (?, ?, ?, 'queued', 'catch_up', 'repair', ?::jsonb, ?::jsonb, ?::jsonb) RETURNING id",
                UUID.class, tenantId, e.getKey(), mainId, json(deltas), json(pieces),
                json(Map.of("catch_up", Map.of("source", source))));
            log.info("Transfer {} departure catch-up claimed sync={} source={} pieces={}", e.getKey(), id, source, pieces.size());
            ids.add(id);
        }
        return ids;
    }

    private enum Gate { SEND, WAIT, NOTHING }

    /**
     * Right before a catch-up row is sent (queued / failed only): each piece must still be away on that trip and its
     * arrival counted at Main. A piece whose arrival is still on its way (receiving claim queued / pending / failed
     * with attempts left / unconfirmed) → WAIT (nothing changes, no attempt spent — the sweep comes back). A piece
     * back from its trip, or whose arrival will never count → taken out (payload.excluded, deltas reduced); none left
     * → the row is skipped with the reason. In a transaction.
     */
    private Gate catchUpGate(UUID tenantId, UUID syncId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT transfer_id, deltas::text AS deltas, COALESCE(piece_ids, '[]'::jsonb)::text AS piece_ids, " +
            "       COALESCE(payload, '{}'::jsonb)::text AS payload " +
            "FROM transfer_shopify_syncs WHERE id = ? AND tenant_id = ? AND kind = 'catch_up' " +
            "  AND status IN ('queued', 'failed') AND attempt_count < ? FOR UPDATE",
            syncId, tenantId, MAX_ATTEMPTS);
        if (rows.isEmpty()) return Gate.SEND;   // the pending UPDATE decides (nothing to send)
        Map<String, Object> row = rows.get(0);
        UUID transferId = (UUID) row.get("transfer_id");
        PieceShopifyRules.Setup setup = PieceShopifyRules.setup(jdbc, tenantId);
        if (setup.skipReason() != null) return Gate.WAIT;
        try {
            List<String> pieceIds = new ArrayList<>();
            mapper.readTree((String) row.get("piece_ids")).forEach(n -> pieceIds.add(n.asText()));
            List<String> kept = new ArrayList<>();
            List<Map<String, String>> dropped = new ArrayList<>();
            Map<String, Integer> deltas = new LinkedHashMap<>();
            for (String pieceId : pieceIds) {
                Map<String, Object> pc = jdbc.queryForMap(
                    "SELECT p.variant_id::text AS variant_id, p.receipt_id, (p.status = 'out_on_transfer' AND EXISTS (" +
                    "    SELECT 1 FROM transfer_pieces tp WHERE tp.piece_id = p.id AND tp.tenant_id = p.tenant_id " +
                    "      AND tp.transfer_id = ? AND tp.outcome IS NULL)) AS away " +
                    "FROM pieces p WHERE p.id = ? AND p.tenant_id = ?", transferId, pieceId, tenantId);
                String variant = (String) pc.get("variant_id");
                if (!Boolean.TRUE.equals(pc.get("away"))) {
                    dropped.add(Map.of("piece_id", pieceId, "variant_id", variant, "reason", PIECE_RETURNED));
                    continue;
                }
                PieceShopifyRules.Verdict arrival = PieceShopifyRules.arrival(jdbc, tenantId, pieceId, setup);
                if (!arrival.write()) {
                    if (arrivalOnItsWay(tenantId, pc.get("receipt_id"), variant, setup.mainId())) return Gate.WAIT;
                    dropped.add(Map.of("piece_id", pieceId, "variant_id", variant, "reason", arrival.skipReason()));
                    continue;
                }
                kept.add(pieceId);
                deltas.merge(variant, 1, Integer::sum);
            }
            if (dropped.isEmpty()) return Gate.SEND;
            com.fasterxml.jackson.databind.node.ObjectNode payload =
                (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree((String) row.get("payload"));
            com.fasterxml.jackson.databind.node.ArrayNode excluded = payload.has("excluded") && payload.get("excluded").isArray()
                ? (com.fasterxml.jackson.databind.node.ArrayNode) payload.get("excluded") : payload.putArray("excluded");
            dropped.forEach(d -> excluded.addObject().put("piece_id", d.get("piece_id"))
                .put("variant_id", d.get("variant_id")).put("reason", d.get("reason")));
            if (kept.isEmpty()) {
                jdbc.update("UPDATE transfer_shopify_syncs SET status = 'skipped', reason = ?, deltas = '{}'::jsonb, " +
                    "piece_ids = '[]'::jsonb, payload = ?::jsonb WHERE id = ? AND tenant_id = ?",
                    dropped.get(0).get("reason"), payload.toString(), syncId, tenantId);
                log.info("Transfer {} catch-up sync={} skipped — nothing left to send ({})", transferId, syncId,
                    dropped.get(0).get("reason"));
                return Gate.NOTHING;
            }
            jdbc.update("UPDATE transfer_shopify_syncs SET deltas = ?::jsonb, piece_ids = ?::jsonb, payload = ?::jsonb " +
                "WHERE id = ? AND tenant_id = ?", json(deltas), json(kept), payload.toString(), syncId, tenantId);
            return Gate.SEND;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("unreadable catch-up claim", e);
        }
    }

    /** The piece's receiving claim at Main may still apply: queued, pending, or failed with a retry / an answer owed. */
    private boolean arrivalOnItsWay(UUID tenantId, Object receiptId, String variantId, UUID mainId) {
        if (receiptId == null) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM shopify_inventory_adjustments a WHERE a.tenant_id = ? " +
            "  AND a.trigger_type = 'receiving_session' AND a.trigger_id = ? AND a.variant_id = ?::uuid " +
            "  AND a.location_id = ? AND NOT a.legacy " +
            "  AND (a.status IN ('queued', 'pending') OR (a.status = 'failed' " +
            "       AND (a.attempt_count < " + IncrementRecoveryRules.MAX_ATTEMPTS + " OR a.failure_class = 'ambiguous'))))",
            Boolean.class, tenantId, receiptId.toString(), variantId, mainId));
    }

    // ── Phase B: the one attempt ────────────────────────────────────────────────

    @Async
    public CompletableFuture<Void> push(UUID tenantId, UUID syncId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                pushNow(tenantId, syncId);
            } catch (Exception e) {
                log.error("Transfer Shopify push failed unexpectedly sync={}", syncId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    /** queued/failed → pending (the one-sender guard), ONE pushTransferOut attempt, then the outcome. */
    void pushNow(UUID tenantId, UUID syncId) {
        // Updates are held (the store needs a reconnect, or the Traced location is inactive in Shopify): leave the
        // claim as it is (no attempt spent) — sent once the hold is gone.
        if (Boolean.TRUE.equals(tx.execute(s -> IncrementRecoveryRules.held(jdbc, tenantId)))) return;
        // V296: a catch-up is sent only once every piece's arrival counts at Main and the piece is still away.
        Gate gate = tx.execute(s -> catchUpGate(tenantId, syncId));
        if (gate != Gate.SEND) return;
        Map<String, Object> claim = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "UPDATE transfer_shopify_syncs SET status = 'pending', send_started_at = now(), " +
                "    attempt_count = attempt_count + 1 " +
                "WHERE id = ? AND tenant_id = ? AND status IN ('queued', 'failed') AND attempt_count < ? " +
                "RETURNING transfer_id, batch_id, kind, location_id, deltas::text AS deltas",
                syncId, tenantId, MAX_ATTEMPTS);
            return rows.isEmpty() ? null : rows.get(0);
        });
        if (claim == null) return;   // already sent / being sent / ambiguous / exhausted
        UUID transferId = (UUID) claim.get("transfer_id");

        Prepared p;
        try {
            p = tx.execute(s -> prepare(tenantId, (UUID) claim.get("location_id"), (String) claim.get("deltas")));
        } catch (RuntimeException e) {
            mark(tenantId, syncId, "failed", "Not sent: " + e.getMessage());
            return;
        }
        // Part D P2 (2026-11-08): never a −N onto a hidden (inactive) level, and never an activation before a −N.
        // "Send what it can" (approved by Marawan 2026-12-11, Allshades): items with no active level at the Traced
        // location are taken OUT of this claim — their deltas dropped, their pieces moved from piece_ids to
        // payload.excluded (reason main_level_inactive), so their return later adds no +1 (RETURN_COUNTED_SQL) and
        // Lookup / Main reconcile read them as never decremented — and the rest is sent in the same one attempt. The
        // claim then carries the hidden items in its error and keeps the CRITICAL alert open (ExceptionService) so a
        // person fixes them in Shopify. Every item hidden → nothing sent, skipped main_level_inactive (as before).
        // A failed check is a definite "not sent" — the sweep re-tries it.
        String partialNote = null;
        try {
            java.util.Set<String> inactive = shopify.inactiveMainLevels(p.shopDomain(), p.token(), p.locationGid(),
                p.deltas().stream().map(ShopifyGateway.InventoryDelta::inventoryItemGid).toList());
            if (inactive != null && !inactive.isEmpty()) {
                List<UUID> hidden = new ArrayList<>();
                List<ShopifyGateway.InventoryDelta> sendable = new ArrayList<>();
                for (int i = 0; i < p.deltas().size(); i++) {
                    if (inactive.contains(p.deltas().get(i).inventoryItemGid())) hidden.add(p.variantIds().get(i));
                    else sendable.add(p.deltas().get(i));
                }
                if (sendable.isEmpty()) {
                    tx.execute(s -> jdbc.update(
                        "UPDATE transfer_shopify_syncs SET status = 'skipped', reason = ?, " +
                        "    error = ? WHERE id = ? AND tenant_id = ? AND status = 'pending'",
                        ShopifyMainLevelInactiveException.REASON,
                        "Not sent — no active level at the Traced location for " + inactive, syncId, tenantId));
                    log.warn("Transfer Shopify push skipped {} transfer={} items={} — nothing sent",
                        ShopifyMainLevelInactiveException.REASON, transferId, inactive);
                    return;
                }
                int hiddenCount = hidden.size();
                partialNote = tx.execute(s -> leaveOutHidden(tenantId, syncId, hidden, hiddenCount));
                log.warn("Transfer Shopify push leaves out {} item(s) ({}) transfer={} items={} — sending the rest",
                    hidden.size(), ShopifyMainLevelInactiveException.REASON, transferId, inactive);
                p = new Prepared(p.shopDomain(), p.token(), p.locationGid(), sendable,
                    p.variantIds().stream().filter(v -> !hidden.contains(v)).toList());
            }
        } catch (RuntimeException e) {
            mark(tenantId, syncId, "failed", "Not sent: " + e.getMessage());
            return;
        }
        // A retry after a definite failure no longer sees the items an earlier attempt left out (their deltas are
        // gone): their note lives in payload.excluded_note, so the 'pushed' row (and its CRITICAL alert) still
        // names them.
        if (partialNote == null) partialNote = tx.execute(s -> storedExcludedNote(tenantId, syncId));
        String key = ShopifyGateway.idempotencyKey(tenantId, "transfer_out",
            KIND_CATCH_UP.equals(claim.get("kind")) ? catchUpTriggerId(transferId, syncId)
                : pushTriggerId(transferId, (UUID) claim.get("batch_id")), null, p.locationGid());
        try {
            shopify.pushTransferOut(p.shopDomain(), p.token(), p.deltas(), p.locationGid(),
                "traced://transfer/" + transferId, key);
            mark(tenantId, syncId, "pushed", partialNote);
        } catch (ShopifyAmbiguousException e) {
            mark(tenantId, syncId, "failed_ambiguous", e.getMessage());
            log.error("Transfer Shopify push AMBIGUOUS transfer={} — verify in Shopify, NOT re-sending: {}",
                transferId, e.getMessage());
        } catch (ShopifyException e) {
            tx.execute(s -> ShopifyLocationState.noteFailure(jdbc, tenantId, (UUID) claim.get("location_id"), e.getMessage()));
            // Definite rejection (HTTP 4xx / userErrors — ShopifyHttpGateway.pushTransferOut's only two):
            // nothing applied, the sweep may re-send.
            mark(tenantId, syncId, "failed", e.getMessage());
        } catch (RuntimeException e) {
            // Anything unexpected after the call started is unknown → ambiguous, never re-sent.
            mark(tenantId, syncId, "failed_ambiguous", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** {@code variantIds} runs parallel to {@code deltas} (the same order). */
    private record Prepared(String shopDomain, String token, String locationGid, List<ShopifyGateway.InventoryDelta> deltas,
                            List<UUID> variantIds) {}

    /** The note an earlier attempt stored when it left hidden items out (null when none). */
    private String storedExcludedNote(UUID tenantId, UUID syncId) {
        List<String> notes = jdbc.queryForList(
            "SELECT payload->>'excluded_note' FROM transfer_shopify_syncs WHERE id = ? AND tenant_id = ?",
            String.class, syncId, tenantId);
        return notes.isEmpty() ? null : notes.get(0);
    }

    /**
     * Takes the hidden variants out of a 'pending' claim before its one send: their deltas go, their pieces leave
     * piece_ids for payload.excluded (reason main_level_inactive). The note naming them is stored as
     * payload.excluded_note (added to any earlier attempt's note) and returned, so a later attempt that succeeds
     * still records it as the claim's error.
     */
    private String leaveOutHidden(UUID tenantId, UUID syncId, List<UUID> hidden, int hiddenCount) {
        List<String> names = jdbc.queryForList(
            "SELECT COALESCE(NULLIF(v.sku, ''), p.title || ' / ' || v.title) FROM variants v " +
            "JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND v.id = ANY(?) ORDER BY 1", String.class, tenantId, hidden.toArray(new UUID[0]));
        String newNote = "Sent for the other items — not sent for " + hiddenCount + " item(s) with no active " +
            "level at the Traced location: " + String.join(", ", names);
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT deltas::text AS deltas, COALESCE(piece_ids, '[]'::jsonb)::text AS piece_ids, " +
            "       COALESCE(payload, '{}'::jsonb)::text AS payload " +
            "FROM transfer_shopify_syncs WHERE id = ? AND tenant_id = ? AND status = 'pending' FOR UPDATE",
            syncId, tenantId);
        String note;
        try {
            Map<String, Integer> deltas = new LinkedHashMap<>();
            mapper.readTree((String) row.get("deltas")).fields()
                .forEachRemaining(e -> deltas.put(e.getKey(), e.getValue().asInt()));
            List<String> pieceIds = new ArrayList<>();
            mapper.readTree((String) row.get("piece_ids")).forEach(n -> pieceIds.add(n.asText()));
            com.fasterxml.jackson.databind.node.ObjectNode payload =
                (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree((String) row.get("payload"));
            com.fasterxml.jackson.databind.node.ArrayNode excluded = payload.has("excluded") && payload.get("excluded").isArray()
                ? (com.fasterxml.jackson.databind.node.ArrayNode) payload.get("excluded") : payload.putArray("excluded");

            Set<String> hiddenKeys = new java.util.HashSet<>();
            hidden.forEach(v -> hiddenKeys.add(v.toString()));
            Map<String, String> variantOf = new java.util.HashMap<>();
            if (!pieceIds.isEmpty()) {
                jdbc.query("SELECT id, variant_id::text AS variant_id FROM pieces WHERE tenant_id = ? AND id = ANY(?)",
                    rs -> { variantOf.put(rs.getString("id"), rs.getString("variant_id")); },
                    tenantId, pieceIds.toArray(new String[0]));
            }
            List<String> kept = new ArrayList<>();
            for (String pieceId : pieceIds) {
                String variant = variantOf.get(pieceId);
                if (variant != null && hiddenKeys.contains(variant)) {
                    excluded.addObject().put("piece_id", pieceId).put("variant_id", variant)
                        .put("reason", ShopifyMainLevelInactiveException.REASON);
                } else {
                    kept.add(pieceId);
                }
            }
            hiddenKeys.forEach(deltas::remove);
            String earlier = payload.hasNonNull("excluded_note") ? payload.get("excluded_note").asText() : null;
            note = earlier == null || earlier.isBlank() ? newNote : earlier + "; " + newNote;
            payload.put("excluded_note", note);
            jdbc.update("UPDATE transfer_shopify_syncs SET deltas = ?::jsonb, piece_ids = ?::jsonb, payload = ?::jsonb " +
                "WHERE id = ? AND tenant_id = ? AND status = 'pending'",
                json(deltas), json(kept), payload.toString(), syncId, tenantId);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("unreadable claim", e);
        }
        return note;
    }

    /** Everything the call needs. The GID is read off the same main-warehouse row that must be linked. */
    private Prepared prepare(UUID tenantId, UUID locationId, String deltasJson) {
        Map<String, Object> loc = jdbc.queryForMap(
            "SELECT shopify_location_id, shopify_sync_status, is_fulfillment FROM locations WHERE id = ? AND tenant_id = ?",
            locationId, tenantId);
        if (!Boolean.TRUE.equals(loc.get("is_fulfillment")) || !"linked".equals(loc.get("shopify_sync_status"))
                || loc.get("shopify_location_id") == null) {
            throw new IllegalStateException("main warehouse not linked to Shopify");
        }
        StoreRepository.Store store = storeRepository.findActiveStoreByTenant(tenantId)
            .orElseThrow(() -> new IllegalStateException("no store"));
        if (!ShopifyGateway.isScopeGranted("write_inventory", store.accessTokenScopes())) {
            throw new IllegalStateException(ShopifyGateway.scopeGrantMessage(
                store.connectionType(), "write_inventory", store.accessTokenScopes()));
        }
        String token = tokenProvider.getValidToken(store.id());
        List<ShopifyGateway.InventoryDelta> deltas = new ArrayList<>();
        List<UUID> variantIds = new ArrayList<>();
        try {
            JsonNode node = mapper.readTree(deltasJson);
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                UUID variantId = UUID.fromString(e.getKey());
                String gid = jdbc.queryForObject("SELECT external_id FROM variants WHERE id = ? AND tenant_id = ?",
                    String.class, variantId, tenantId);
                String item = itemIds.resolve(tenantId, variantId, gid, store.shopDomain(), token);
                deltas.add(new ShopifyGateway.InventoryDelta(item, -e.getValue().asInt()));
                variantIds.add(variantId);
            }
        } catch (ShopifyException e) {
            throw new IllegalStateException("inventory item lookup failed: " + e.getMessage(), e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("unreadable deltas", e);
        }
        return new Prepared(store.shopDomain(), token, (String) loc.get("shopify_location_id"), deltas, variantIds);
    }

    private void mark(UUID tenantId, UUID syncId, String status, String error) {
        tx.execute(s -> jdbc.update(
            "UPDATE transfer_shopify_syncs SET status = ?, error = ?, " +
            "    pushed_at = CASE WHEN ? = 'pushed' THEN now() ELSE pushed_at END " +
            "WHERE id = ? AND tenant_id = ?", status, error, status, syncId, tenantId));
        if (!"pushed".equals(status)) {
            log.warn("Transfer Shopify push recorded as {}: sync={} error={}", status, syncId, error);
        }
    }

    // ── Sweep (TransferShopifySweepJob, every 10 min; tests call it directly) ───

    /** Sends this tenant's queued claims (repair rows, a crash before the async push) and re-sends
     *  definitive failures; a send 'pending' for 15+ minutes may have reached Shopify → ambiguous. */
    public int sweep(UUID tenantId) {
        tx.execute(s -> jdbc.update(
            "UPDATE transfer_shopify_syncs SET status = 'failed_ambiguous', " +
            "    error = 'Send started but never confirmed — verify in Shopify' " +
            "WHERE tenant_id = ? AND status = 'pending' AND send_started_at < now() - interval '15 minutes'",
            tenantId));
        List<UUID> due = tx.execute(s -> jdbc.queryForList(
            "SELECT id FROM transfer_shopify_syncs WHERE tenant_id = ? " +
            "AND ((status = 'queued' AND created_at < now() - interval '1 minute') " +
            "  OR (status = 'failed' AND attempt_count < ?)) " +
            "ORDER BY created_at, id LIMIT 50", UUID.class, tenantId, MAX_ATTEMPTS));
        if (due == null) return 0;
        for (UUID id : due) pushNow(tenantId, id);
        return due.size();
    }

    private String json(Object o) {
        try { return mapper.writeValueAsString(o); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
