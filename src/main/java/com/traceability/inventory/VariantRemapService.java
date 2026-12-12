package com.traceability.inventory;

import com.traceability.account.AuditService;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/**
 * Variant remap (Part A, approved by Marawan 2026-12-08) — a Shopify variant was deleted and replaced by a live twin
 * with the same title (new id); Traced kept both and stock was received onto the dead one, whose every push fails
 * ("the product was deleted"). Per (dead → live) pair, this moves the dead variant's pieces IN CUSTODY onto the twin and
 * sends their arrival to Shopify on the twin:
 * <ul>
 *   <li>pieces: {@link InventoryLedger#remapVariant} (one {@code variant_remapped} event each; status unchanged).
 *       Only {@link #MOVABLE} pieces move; sold / delivered / voided / lost / … stay on the dead variant as history
 *       (their skipped departures stay skipped — the dead variant's units never reached Shopify);</li>
 *   <li>the dead variant's failed receiving claims of those receipts → {@code superseded_by_repair} (kept);</li>
 *   <li>one new {@code receiving_session} claim per (receipt, live variant, Main) — the key the arrival rule reads —
 *       delta = the receipt's moved pieces (away pieces included, approved: their transfer left them out of its −N —
 *       Part B, 2026-12-12: and their missing departure is claimed in the same transaction, a V296 transfer catch-up
 *       sent after the arrival applied, so Shopify's Main count doesn't hold pieces that are away),
 *       claimed in the remap transaction, sent once after commit through the existing increment path
 *       ({@link ShopifyInventoryService#sendRemapArrival}: activate first, positive only).</li>
 * </ul>
 * Refused, nothing written or sent, unless: the dead variant is proven deleted (a claim failed "was deleted"), the twin
 * is not, same product + title + options, no open stock take covers either, every moved piece is available at Main or
 * out on a transfer that left it out of Shopify, no moved piece has an open Shopify claim, every receipt has the dead
 * variant's never-sent receiving claim and no twin claim yet, and the twin guard holds: a FRESH Shopify read of the twin
 * at Main (on_hand − damaged) equals Traced's Main target for it ({@link MainReconcileService#targetsFor}), with nothing
 * in flight for it. Dry run by default; apply re-plans (fresh read) and re-checks under the tenant advisory lock (the
 * seed's / Main reconcile Part 1's lock). Caller: TenantContext set; no transaction open.
 */
@Service
public class VariantRemapService {

    private static final Logger log = LoggerFactory.getLogger(VariantRemapService.class);

    /** Pieces that move with the remap. Anything else in custody refuses the pair; every other status stays. */
    static final Set<String> MOVABLE = Set.of("available", "out_on_transfer");
    /** In custody but not movable by this runner — refuses the pair (finish / undo it first). */
    static final Set<String> BLOCKING = Set.of("reserved", "packed", "awaiting_pickup", "return_pending_inspection",
        "damaged", "on_hold", "plan_held", "return_in_transit");
    /** Stay on the dead variant as history. */
    static final Set<String> STAYING = Set.of("sold", "delivered", "voided", "lost", "destroyed", "with_courier",
        "transferred_out");

    static final String REASON = "shopify_variant_replaced";
    /** payload.catch_up.source of the transfer catch-up the remap claims for its away pieces (V296). */
    static final String CATCH_UP_SOURCE = "variant_remap";
    /** Proof the variant is gone from Shopify (four args: tenant, variant, tenant, variant): Shopify refused a write with "product was
     *  deleted", or Part B's nodes(ids:) read marked it (variants.shopify_deleted_at, catalog.VariantDeletion). */
    public static final String DELETED_EVIDENCE_SQL =
        "(EXISTS (SELECT 1 FROM shopify_inventory_adjustments a WHERE a.tenant_id = ? AND a.variant_id = ? " +
        "        AND a.error ILIKE '%product was deleted%') " +
        " OR EXISTS (SELECT 1 FROM variants dv WHERE dv.tenant_id = ? AND dv.id = ? AND dv.shopify_deleted_at IS NOT NULL))";

    /**
     * When the variant was deleted in Shopify, as far as Traced knows (four args: tenant, variant, tenant, variant): the earlier of Part
     * B's mark and the first "product was deleted" refusal. NULL = unknown.
     */
    static final String DELETED_AT_SQL =
        "SELECT LEAST((SELECT dv.shopify_deleted_at FROM variants dv WHERE dv.tenant_id = ? AND dv.id = ?), " +
        "             (SELECT min(COALESCE(a.last_attempt_at, a.created_at)) FROM shopify_inventory_adjustments a " +
        "               WHERE a.tenant_id = ? AND a.variant_id = ? AND a.error ILIKE '%product was deleted%'))";

    /**
     * A moving piece's own claim that failed only because the variant is gone (approved 2026-12-11, "supersede only"):
     * {@code failure_class = 'variant_deleted'} or Shopify's "product was deleted" refusal, on the DEAD variant. It never
     * blocks the remap and is closed {@code superseded_by_repair}, nothing re-sent, whatever its sign — the receipt's
     * +1 per moving piece already counts the piece on the live variant (re-sending a +1 would count it twice; a −1 was
     * never counted on the dead variant). Alias {@code a}; one arg: the dead variant id.
     */
    static final String REPAIRABLE_PIECE_CLAIM_SQL =
        "(a.status = 'failed' AND a.variant_id = ? " +
        " AND (a.failure_class = 'variant_deleted' OR a.error ILIKE '%product was deleted%'))";

    public record Pair(UUID deadVariantId, UUID liveVariantId) {}

    /** {@code deadApplied}: the dead variant's receiving claim APPLIED before the variant was deleted (approved
     *  2026-12-10) — the deletion wiped that +N, so the live twin gets a new claim; the applied claim stays as history. */
    public record Receipt(UUID receiptId, int delta, Long deadClaimId, boolean deadApplied) {}

    public record TwinRead(String inventoryItemGid, boolean stocked, Boolean active, Integer onHand, Integer available,
                           Integer committed, Integer damaged, String error) {}

    public record PairResult(UUID deadVariantId, UUID liveVariantId, String title, String status, String reason,
                             Map<String, Integer> moving, Map<String, Integer> staying, List<Receipt> receipts,
                             TwinRead twin, Integer twinTarget, Integer twinCompared, Integer expectedAfter,
                             int transferCatchUp, Map<String, String> sends) {}

    public record Result(UUID tenantId, String mode, String refused, List<PairResult> pairs) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final InventoryLedger ledger;
    private final ShopifyInventoryService inventory;
    private final MainReconcileService mainReconcile;
    private final ShopifyGateway shopify;
    private final ShopifyTokenProvider tokenProvider;
    private final StoreRepository storeRepository;
    private final InventoryItemIdService itemIds;
    private final AuditService audit;
    private final TransferShopifySync transferSync;

    public VariantRemapService(JdbcTemplate jdbc, PlatformTransactionManager txm, InventoryLedger ledger,
                               ShopifyInventoryService inventory, MainReconcileService mainReconcile,
                               ShopifyGateway shopify, ShopifyTokenProvider tokenProvider,
                               StoreRepository storeRepository, AuditService audit, TransferShopifySync transferSync) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.ledger = ledger;
        this.inventory = inventory;
        this.mainReconcile = mainReconcile;
        this.shopify = shopify;
        this.tokenProvider = tokenProvider;
        this.storeRepository = storeRepository;
        this.itemIds = new InventoryItemIdService(jdbc, txm, shopify);
        this.audit = audit;
        this.transferSync = transferSync;
    }

    private record MainLoc(UUID id, String gid) {}

    /** {@code catchUp}: the away pieces whose missing transfer departure the remap claims with their arrival (V296). */
    private record Plan(Pair pair, String title, String refusal, Map<String, Integer> moving,
                        Map<String, Integer> staying, List<String> pieceIds, List<Receipt> receipts,
                        TwinRead twin, Integer twinTarget, Integer twinCompared, List<String> catchUp) {
        Plan refuse(String why) {
            return new Plan(pair, title, why, moving, staying, pieceIds, receipts, twin, twinTarget, twinCompared, catchUp);
        }
    }

    /** Dry run (apply false) or apply. Pairs are explicit (dead → live); nothing is guessed. */
    public Result run(List<Pair> pairs, boolean apply, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        if (pairs == null || pairs.isEmpty()) throw new IllegalArgumentException("pairs is required");
        String mode = apply ? "apply" : "dry_run";

        StoreRepository.Store store = storeRepository.findActiveStoreByTenant(tenantId).orElse(null);
        MainLoc main = tx.execute(s -> jdbc.query(
            "SELECT id, shopify_location_id FROM locations WHERE tenant_id = ? AND is_fulfillment = true " +
            "  AND shopify_sync_status = 'linked'",
            rs -> rs.next() ? new MainLoc(rs.getObject(1, UUID.class), rs.getString(2)) : null, tenantId));
        IncrementRecoveryRules.SetupProblem hold = tx.execute(s -> IncrementRecoveryRules.holdReason(jdbc, tenantId));
        String tenantRefusal = store == null ? "no_store" : main == null ? "main_not_linked"
            : hold != null ? "held_" + hold.name().toLowerCase(Locale.ROOT) : null;
        if (tenantRefusal != null) return new Result(tenantId, mode, tenantRefusal, List.of());
        String token = tokenProvider.getValidToken(store.id());

        List<PairResult> out = new ArrayList<>();
        for (Pair pair : pairs) {
            Plan plan = plan(tenantId, store, token, main, pair);
            if (plan.refusal() != null || !apply) {
                out.add(result(plan, plan.refusal() == null ? "would_apply" : "refused", plan.refusal(), Map.of()));
                continue;
            }
            out.add(apply(tenantId, main, plan, actorUserId));
        }
        return new Result(tenantId, mode, null, out);
    }

    // ── planning (reads only) ─────────────────────────────────────────────────────────────────────────────────

    private Plan plan(UUID tenantId, StoreRepository.Store store, String token, MainLoc main, Pair pair) {
        Plan p = tx.execute(s -> planDb(tenantId, main, pair));
        if (p.refusal() != null) return p;

        // The fresh Shopify read of the twin at Main (no transaction open).
        Map<String, Object> live = tx.execute(s -> jdbc.queryForMap(
            "SELECT external_id FROM variants WHERE id = ? AND tenant_id = ?", pair.liveVariantId(), tenantId));
        TwinRead twin;
        try {
            String item = itemIds.resolve(tenantId, pair.liveVariantId(), (String) live.get("external_id"),
                store.shopDomain(), token);
            List<ShopifyGateway.MainLevel> levels = shopify.fetchMainLevels(store.shopDomain(), token, main.gid(), List.of(item));
            Set<String> inactive = shopify.inactiveMainLevels(store.shopDomain(), token, main.gid(), List.of(item));
            ShopifyGateway.MainLevel l = levels.stream().filter(x -> item.equals(x.inventoryItemGid())).findFirst()
                .orElse(new ShopifyGateway.MainLevel(item, false, 0, 0, 0, 0));
            twin = new TwinRead(item, l.stocked(), inactive == null ? null : !inactive.contains(item),
                l.onHand(), l.available(), l.committed(), l.damaged(), null);
        } catch (Exception e) {
            String why = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            twin = new TwinRead(null, false, null, null, null, null, null, why.length() > 200 ? why.substring(0, 200) : why);
            return new Plan(pair, p.title(), "twin_shopify_unread", p.moving(), p.staying(), p.pieceIds(), p.receipts(),
                twin, null, null, p.catchUp());
        }

        MainReconcileService.TargetRow target = mainReconcile.targetsFor(tenantId, store.shopDomain(), main.id(),
                main.gid(), List.of(pair.liveVariantId()), Map.of(pair.liveVariantId(), twin.committed()))
            .get(pair.liveVariantId());
        int targetNow = target == null ? 0 : target.target();
        int compared = MainReconcileRules.comparedOnHand(twin.onHand(), twin.damaged());
        Plan withTwin = new Plan(pair, p.title(), null, p.moving(), p.staying(), p.pieceIds(), p.receipts(), twin,
            targetNow, compared, p.catchUp());
        if (target != null && target.inFlight() != null) return withTwin.refuse("twin_in_flight_" + target.inFlight());
        if (compared != targetNow) return withTwin.refuse("twin_mismatch");
        return withTwin;
    }

    /** The DB checks and the moving set — in the caller's transaction (planning, and again under the lock). */
    private Plan planDb(UUID tenantId, MainLoc main, Pair pair) {
        UUID dead = pair.deadVariantId(), live = pair.liveVariantId();
        Plan none = new Plan(pair, null, null, Map.of(), Map.of(), List.of(), List.of(), null, null, null, List.of());
        if (dead == null || live == null || dead.equals(live)) return none.refuse("bad_pair");

        List<Map<String, Object>> vs = jdbc.queryForList(
            "SELECT id, product_id, title, option1, option2, option3 FROM variants WHERE tenant_id = ? AND id IN (?, ?)",
            tenantId, dead, live);
        if (vs.size() != 2) return none.refuse("variant_not_found");
        Map<String, Object> d = vs.stream().filter(v -> dead.equals(v.get("id"))).findFirst().orElseThrow();
        Map<String, Object> l = vs.stream().filter(v -> live.equals(v.get("id"))).findFirst().orElseThrow();
        String title = (String) d.get("title");
        Plan base = new Plan(pair, title, null, Map.of(), Map.of(), List.of(), List.of(), null, null, null, List.of());
        if (!Objects.equals(d.get("product_id"), l.get("product_id"))) return base.refuse("not_same_product");
        if (!Objects.equals(d.get("title"), l.get("title"))) return base.refuse("not_same_title_or_options");
        // Options are compared only when both variants have them (approved 2026-12-10: a GraphQL-imported raw leaves
        // option1..3 NULL — hs-sparkle Rove); title + same product + proven deleted stay mandatory.
        for (String k : List.of("option1", "option2", "option3")) {
            if (d.get(k) != null && l.get(k) != null && !Objects.equals(d.get(k), l.get(k))) {
                return base.refuse("not_same_title_or_options");
            }
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT " + DELETED_EVIDENCE_SQL, Boolean.class, tenantId, dead, tenantId, dead))) {
            return base.refuse("dead_not_proven_deleted");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT " + DELETED_EVIDENCE_SQL, Boolean.class, tenantId, live, tenantId, live))) {
            return base.refuse("live_also_deleted");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM stock_take_sessions s WHERE s.tenant_id = ? AND s.status = 'open' " +
                "  AND (s.scope_type = 'all' " +
                "       OR EXISTS (SELECT 1 FROM stock_take_scope_variants x WHERE x.session_id = s.id AND x.variant_id IN (?, ?)) " +
                "       OR EXISTS (SELECT 1 FROM stock_take_expected x WHERE x.session_id = s.id AND x.variant_id IN (?, ?))))",
                Boolean.class, tenantId, dead, live, dead, live))) {
            return base.refuse("open_stock_take");
        }

        List<Map<String, Object>> pieces = jdbc.queryForList(
            "SELECT p.id, p.status::text AS status, p.receipt_id, p.current_location_id FROM pieces p " +
            "WHERE p.tenant_id = ? AND p.variant_id = ? ORDER BY p.id", tenantId, dead);
        Map<String, Integer> moving = new TreeMap<>(), staying = new TreeMap<>();
        List<String> ids = new ArrayList<>();
        Map<UUID, Integer> byReceipt = new LinkedHashMap<>();
        String refusal = null;
        for (Map<String, Object> pc : pieces) {
            String st = (String) pc.get("status");
            if (MOVABLE.contains(st)) {
                moving.merge(st, 1, Integer::sum);
                ids.add((String) pc.get("id"));
                UUID r = (UUID) pc.get("receipt_id");
                if (r == null) refusal = "piece_without_receipt";
                else byReceipt.merge(r, 1, Integer::sum);
                if ("available".equals(st) && !main.id().equals(pc.get("current_location_id"))) refusal = "available_away_from_main";
            } else if (STAYING.contains(st)) {
                staying.merge(st, 1, Integer::sum);
            } else {
                staying.merge(st, 1, Integer::sum);
                refusal = BLOCKING.contains(st) ? "pieces_in_" + st : "pieces_in_unknown_status_" + st;
            }
        }
        Plan withPieces = new Plan(pair, title, null, moving, staying, ids, List.of(), null, null, null, List.of());
        if (refusal != null) return withPieces.refuse(refusal);
        if (ids.isEmpty()) return withPieces.refuse("no_pieces_to_move");

        String[] idArr = ids.toArray(new String[0]);
        // An away piece counts only when its transfer left it out of the Shopify −N (or sent no Shopify write).
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pieces p WHERE p.tenant_id = ? AND p.id = ANY(?) " +
                "  AND p.status = 'out_on_transfer' AND NOT EXISTS (" +
                "    SELECT 1 FROM transfer_pieces tp JOIN transfers t ON t.id = tp.transfer_id AND t.tenant_id = p.tenant_id " +
                "    LEFT JOIN transfer_shopify_syncs y ON y.transfer_id = t.id AND y.tenant_id = t.tenant_id " +
                "         AND y.kind = 'send' AND y.batch_id IS NOT DISTINCT FROM tp.batch_id " +
                "    WHERE tp.piece_id = p.id AND tp.outcome IS NULL AND t.status NOT IN ('closed', 'cancelled') " +
                // V296: nor a departure catch-up already taking it out
                "      AND NOT EXISTS (SELECT 1 FROM transfer_shopify_syncs y2 WHERE y2.tenant_id = t.tenant_id " +
                "          AND y2.transfer_id = t.id AND y2.kind = 'catch_up' AND y2.status <> 'skipped' " +
                "          AND jsonb_exists(y2.piece_ids, p.id)) " +
                "      AND t.transfer_type <> '" + TransferService.BAZAR_TYPE + "' " +
                "      AND (y.id IS NULL OR y.status = 'skipped' " +
                "           OR COALESCE(y.payload->'excluded', '[]'::jsonb) @> jsonb_build_array(jsonb_build_object('piece_id', p.id)))))",
                Boolean.class, tenantId, idArr))) {
            return withPieces.refuse("away_piece_departure_reached_shopify");
        }
        // No open Shopify claim on any moving piece (it would be sent against the dead item, or re-queued by an arrival)
        // — except one that failed only because the variant is gone: superseded in apply, never a blocker.
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM shopify_inventory_adjustments a WHERE a.tenant_id = ? " +
                "  AND split_part(a.trigger_id, ':', 1) = ANY(?) AND a.trigger_type <> 'receiving_session' " +
                "  AND (a.status IN ('queued', 'pending', 'failed', 'failed_ambiguous') " +
                "       OR (a.status = 'skipped' AND a.skip_reason IN " + ArrivalRevisit.REVISIT_REASONS_SQL + ")) " +
                "  AND NOT " + REPAIRABLE_PIECE_CLAIM_SQL + ")",
                Boolean.class, tenantId, idArr, dead))) {
            return withPieces.refuse("piece_shopify_claim_open");
        }

        java.time.OffsetDateTime deletedAt = jdbc.queryForObject(DELETED_AT_SQL, java.time.OffsetDateTime.class,
            tenantId, dead, tenantId, dead);
        List<Receipt> receipts = new ArrayList<>();
        for (Map.Entry<UUID, Integer> e : byReceipt.entrySet()) {
            String rid = e.getKey().toString();
            List<Map<String, Object>> deadClaims = jdbc.queryForList(
                "SELECT id, status, failure_class, applied_at FROM shopify_inventory_adjustments " +
                "WHERE tenant_id = ? AND trigger_type = 'receiving_session' " +
                "  AND trigger_id = ? AND variant_id = ? AND location_id = ?",
                tenantId, rid, dead, main.id());
            if (deadClaims.isEmpty()) return withPieces.refuse("receipt_" + rid + "_dead_claim_not_never_sent");
            Map<String, Object> dc = deadClaims.get(0);
            Long deadClaim = ((Number) dc.get("id")).longValue();
            boolean deadApplied;
            if ("failed".equals(dc.get("status"))
                    && ("never_sent".equals(dc.get("failure_class")) || "variant_deleted".equals(dc.get("failure_class")))) {
                deadApplied = false;
            } else if ("applied".equals(dc.get("status"))) {
                // Approved 2026-12-10: an increment applied to the dead variant BEFORE its deletion was wiped with it.
                // Deletion time unknown, or applied at/after it → refused (never guessed).
                Object at = dc.get("applied_at");
                if (deletedAt == null) return withPieces.refuse("receipt_" + rid + "_deletion_time_unknown");
                java.time.Instant applied = at instanceof java.sql.Timestamp ts ? ts.toInstant()
                    : at instanceof java.time.OffsetDateTime o ? o.toInstant() : null;
                if (applied == null || !applied.isBefore(deletedAt.toInstant())) {
                    return withPieces.refuse("receipt_" + rid + "_applied_after_deletion");
                }
                deadApplied = true;
            } else {
                return withPieces.refuse("receipt_" + rid + "_dead_claim_not_never_sent");
            }
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
                    "  AND trigger_type = 'receiving_session' AND trigger_id = ? AND variant_id = ? AND location_id = ?)",
                    Boolean.class, tenantId, rid, live, main.id()))) {
                return withPieces.refuse("receipt_" + rid + "_twin_claim_exists");
            }
            receipts.add(new Receipt(e.getKey(), e.getValue(), deadClaim, deadApplied));
        }
        // Part B (approved 2026-12-12): an away piece's +1 rides in the receipt's +N, so its missing transfer departure
        // is claimed in the same transaction (TransferShopifySync.claimCatchUp, sent after the arrival applied) — net 0
        // in Shopify while it is away. A piece the catch-up rule refuses (e.g. its trip doesn't remove from Shopify)
        // keeps today's behaviour.
        List<String> catchUp = new ArrayList<>();
        for (String id : ids) {
            if (transferSync.checkCatchUp(tenantId, id, true).eligible()) catchUp.add(id);
        }
        return new Plan(pair, title, null, moving, staying, ids, receipts, null, null, null, catchUp);
    }

    // ── apply ─────────────────────────────────────────────────────────────────────────────────────────────────────

    private PairResult apply(UUID tenantId, MainLoc main, Plan plan, UUID actorUserId) {
        Pair pair = plan.pair();
        List<UUID> catchUpSyncs = new ArrayList<>();
        String refused = tx.execute(s -> {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?)::bigint)", rs -> null, tenantId.toString());
            Plan again = planDb(tenantId, main, pair);
            if (again.refusal() != null) { s.setRollbackOnly(); return again.refusal(); }
            if (!again.pieceIds().equals(plan.pieceIds()) || !again.receipts().equals(plan.receipts())
                    || !again.catchUp().equals(plan.catchUp())) {
                s.setRollbackOnly();
                return "changed_since_plan";
            }
            // The moving pieces' own claims that failed only because the variant is gone → closed, nothing re-sent.
            List<Long> pieceClaims = jdbc.queryForList(
                "UPDATE shopify_inventory_adjustments a SET status = 'superseded_by_repair', superseded_at = now(), " +
                "  next_attempt_at = NULL, payload = COALESCE(a.payload, '{}'::jsonb) || jsonb_build_object(" +
                "    'superseded_by_repair', jsonb_build_object('reason', ?::text, 'to_variant', ?::text)) " +
                "WHERE a.tenant_id = ? AND split_part(a.trigger_id, ':', 1) = ANY(?) " +
                "  AND a.trigger_type <> 'receiving_session' AND " + REPAIRABLE_PIECE_CLAIM_SQL + " RETURNING a.id",
                Long.class, REASON, pair.liveVariantId().toString(), tenantId,
                plan.pieceIds().toArray(new String[0]), pair.deadVariantId());
            for (String pieceId : plan.pieceIds()) {
                ledger.remapVariant(pieceId, pair.deadVariantId(), pair.liveVariantId(), REASON, actorUserId);
            }
            if (!moveTransferLines(tenantId, pair)) { s.setRollbackOnly(); return "transfer_line_changed"; }
            for (Receipt r : plan.receipts()) {
                // An applied dead claim (wiped by the deletion) stays as it is — history; only the twin claim is new.
                int superseded = r.deadApplied() ? 1 : jdbc.update(
                    "UPDATE shopify_inventory_adjustments SET status = 'superseded_by_repair', superseded_at = now(), " +
                    "  next_attempt_at = NULL, payload = COALESCE(payload, '{}'::jsonb) || jsonb_build_object(" +
                    "    'superseded_by_repair', jsonb_build_object('reason', ?::text, 'to_variant', ?::text)) " +
                    "WHERE tenant_id = ? AND id = ? AND status = 'failed'",
                    REASON, pair.liveVariantId().toString(), tenantId, r.deadClaimId());
                if (superseded != 1) { s.setRollbackOnly(); return "dead_claim_changed"; }
                if (!inventory.claimRemapArrival(r.receiptId(), pair.liveVariantId(), main.id(), r.delta(),
                        pair.deadVariantId())) {
                    s.setRollbackOnly();
                    return "twin_claim_exists";
                }
            }
            List<UUID> catchUpIds = plan.catchUp().isEmpty() ? List.of()
                : transferSync.claimCatchUp(tenantId, plan.catchUp(), CATCH_UP_SOURCE, true);
            catchUpSyncs.addAll(catchUpIds);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("from_variant", pair.deadVariantId().toString());
            meta.put("to_variant", pair.liveVariantId().toString());
            meta.put("pieces", plan.pieceIds().size());
            meta.put("moving", plan.moving());
            meta.put("receipts", plan.receipts().stream().map(r -> Map.of("receipt", r.receiptId().toString(),
                "delta", r.delta(), r.deadApplied() ? "wiped_applied_claim" : "superseded_claim", r.deadClaimId())).toList());
            meta.put("superseded_piece_claims", pieceClaims);
            meta.put("transfer_catch_up", Map.of("pieces", plan.catchUp(), "syncs", catchUpIds.stream().map(UUID::toString).toList()));
            meta.put("twin_target_before", plan.twinTarget());
            meta.put("twin_on_hand_compared", plan.twinCompared());
            audit.record(actorUserId, "variant_remap", "variant", pair.liveVariantId().toString(), meta);
            return null;
        });
        if (refused != null) return result(plan, "refused", refused, Map.of());

        // After commit — no transaction open during the Shopify calls; one send per receipt claim.
        Map<String, String> sends = new LinkedHashMap<>();
        for (Receipt r : plan.receipts()) {
            String status;
            try {
                status = inventory.sendRemapArrival(r.receiptId(), pair.liveVariantId(), main.id());
            } catch (Exception e) {
                log.warn("Variant remap: arrival send failed tenant={} receipt={} variant={} — the retry job sends it: {}",
                    tenantId, r.receiptId(), pair.liveVariantId(), e.getClass().getSimpleName());
                status = "not_sent_now";
            }
            sends.put(r.receiptId().toString(), status);
        }
        // Then the away pieces' departure catch-up — its push waits until their arrival applied (else the sweep sends it).
        for (UUID syncId : catchUpSyncs) {
            String status;
            try {
                transferSync.pushNow(tenantId, syncId);
                status = tx.execute(s -> jdbc.queryForObject(
                    "SELECT status FROM transfer_shopify_syncs WHERE id = ? AND tenant_id = ?", String.class, syncId, tenantId));
            } catch (Exception e) {
                log.warn("Variant remap: transfer catch-up push failed tenant={} sync={} — the sweep sends it: {}",
                    tenantId, syncId, e.getClass().getSimpleName());
                status = "not_sent_now";
            }
            sends.put("transfer_catch_up:" + syncId, status);
        }
        log.info("Variant remap applied tenant={} from={} to={} pieces={} sends={}",
            tenantId, pair.deadVariantId(), pair.liveVariantId(), plan.pieceIds().size(), sends);
        return result(plan, "applied", null, sends);
    }

    /**
     * A moved piece out on a transfer: its transfer row points at a line of the DEAD variant, and the scan-back bumps
     * the line of the piece's (now live) variant — so the piece's qty_out moves to the live variant's line (created if
     * absent, the same get-or-create as the send) and its transfer row points there; the dead line goes once nothing is
     * on it (as removing a piece from a transfer does). In the remap transaction, after the pieces moved.
     */
    private boolean moveTransferLines(UUID tenantId, Pair pair) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT tp.id, tp.transfer_id, tp.line_id FROM transfer_pieces tp " +
            "JOIN pieces p ON p.id = tp.piece_id AND p.tenant_id = tp.tenant_id " +
            "JOIN transfer_lines tl ON tl.id = tp.line_id AND tl.tenant_id = tp.tenant_id " +
            "WHERE tp.tenant_id = ? AND tp.outcome IS NULL AND p.variant_id = ? AND p.status = 'out_on_transfer' " +
            "  AND tl.variant_id = ? ORDER BY tp.id FOR UPDATE OF tp",
            tenantId, pair.liveVariantId(), pair.deadVariantId());
        Set<UUID> oldLines = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) {
            UUID transferId = (UUID) r.get("transfer_id"), oldLine = (UUID) r.get("line_id");
            UUID newLine = jdbc.query(
                "INSERT INTO transfer_lines (id, tenant_id, transfer_id, variant_id) VALUES (gen_random_uuid(), ?, ?, ?) " +
                "ON CONFLICT (transfer_id, variant_id) DO UPDATE SET transfer_id = EXCLUDED.transfer_id RETURNING id",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId, transferId, pair.liveVariantId());
            if (jdbc.update("UPDATE transfer_lines SET qty_out = qty_out - 1 WHERE id = ? AND tenant_id = ? AND qty_out > 0",
                    oldLine, tenantId) != 1) return false;
            jdbc.update("UPDATE transfer_lines SET qty_out = qty_out + 1 WHERE id = ? AND tenant_id = ?", newLine, tenantId);
            jdbc.update("UPDATE transfer_pieces SET line_id = ? WHERE id = ? AND tenant_id = ?", newLine, r.get("id"), tenantId);
            oldLines.add(oldLine);
        }
        for (UUID line : oldLines) {
            jdbc.update("DELETE FROM transfer_lines tl WHERE tl.id = ? AND tl.tenant_id = ? AND tl.qty_out = 0 " +
                "AND tl.qty_returned_good = 0 AND tl.qty_condemned = 0 AND tl.qty_sold = 0 AND tl.qty_lost = 0 " +
                "AND NOT EXISTS (SELECT 1 FROM transfer_pieces tp WHERE tp.line_id = tl.id)", line, tenantId);
        }
        return true;
    }

    private static PairResult result(Plan p, String status, String reason, Map<String, String> sends) {
        int delta = p.receipts().stream().mapToInt(Receipt::delta).sum();
        Integer after = p.twinTarget() == null ? null : p.twinTarget() + delta - p.catchUp().size();
        return new PairResult(p.pair().deadVariantId(), p.pair().liveVariantId(), p.title(), status, reason,
            p.moving(), p.staying(), p.receipts(), p.twin(), p.twinTarget(), p.twinCompared(), after, p.catchUp().size(), sends);
    }
}
