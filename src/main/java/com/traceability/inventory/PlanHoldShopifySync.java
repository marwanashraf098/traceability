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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Kashier S7b (approved by Marawan 2026-12-05, Q11) — the Shopify side of a plan hold. The keep step
 * (billing.keep.PlanKeep) moves sellable pieces {@code available → plan_held}; the units Shopify counts at the Traced
 * Main Warehouse leave its "available" there: ONE {@code plan_hold_shopify_syncs} claim per keep run, ONE
 * {@link ShopifyGateway#pushPlanHold} call (−N per variant, the TENTH named decrement, Main location only).
 *
 * <p>Classification exactly like {@link TransferShopifySync}: claim-before-call ({@link #claim} in the keep transaction,
 * 'queued' or 'skipped' + reason — never a silent skip), after commit {@link #push} takes it queued → pending (the
 * one-sender guard), ONE attempt → 'pushed' | 'failed' (definite: HTTP 4xx, userErrors, THROTTLED-only with no data —
 * the sweep re-sends up to {@link #MAX_ATTEMPTS}) | 'failed_ambiguous' (anything else — NEVER re-sent; the CRITICAL
 * void_hold_sync_failed alert asks a person to verify). Pending 15 min → failed_ambiguous.
 *
 * <p>Which held pieces are in the −N: {@link PieceShopifyRules#countedAtMain} — the same rule as every Lookup departure
 * (main linked and Shopify counting there; the piece's arrival counted; a piece away from main only while its move
 * didn't already take it out). The rest are listed in {@code payload.excluded} with their reason.
 *
 * <p>{@code TRACED_BILLING_PLAN_HOLD_SHOPIFY_ENABLED=false} (default): the claim is recorded 'skipped' reason
 * {@link #SHOPIFY_HOLD_OFF} — holds change Traced only.
 *
 * <p>Release (an upgrade): {@link #releaseVerdict} — the +1 ({@code plan_release}, the existing increment path) only for
 * a piece whose hold claim was 'pushed' WITH that piece. An unsent claim (queued, or failed — definitely not applied)
 * is closed 'skipped' {@link #RELEASED_BEFORE_SENT} so its −N never goes out; a claim sent with no outcome (pending,
 * failed_ambiguous) → no +1 (the alert is already raised by the claim itself).
 */
@Service
public class PlanHoldShopifySync {

    private static final Logger log = LoggerFactory.getLogger(PlanHoldShopifySync.class);
    public static final int MAX_ATTEMPTS = 5;
    public static final String SHOPIFY_HOLD_OFF = "shopify_hold_off";
    public static final String RELEASED_BEFORE_SENT = "released_before_sent";
    public static final String NOTHING_COUNTED = "nothing_counted_at_main";

    private final JdbcTemplate         jdbc;
    private final TransactionTemplate  tx;
    private final ShopifyGateway       shopify;
    private final ShopifyTokenProvider tokenProvider;
    private final StoreRepository      storeRepository;
    private final ObjectMapper         mapper;
    private final InventoryItemIdService itemIds;
    private final PlanHoldShopifySync  self;
    private boolean enabled;

    public PlanHoldShopifySync(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyGateway shopify,
                               ShopifyTokenProvider tokenProvider, StoreRepository storeRepository,
                               ObjectMapper mapper, @Lazy PlanHoldShopifySync self,
                               @Value("${traced.billing.keep.plan-hold-shopify-enabled:false}") boolean enabled) {
        this.jdbc            = jdbc;
        this.tx              = new TransactionTemplate(txm);
        this.shopify         = shopify;
        this.tokenProvider   = tokenProvider;
        this.storeRepository = storeRepository;
        this.mapper          = mapper;
        this.itemIds         = new InventoryItemIdService(jdbc, txm, shopify);
        this.self            = self;
        this.enabled         = enabled;
    }

    /** Tests only. */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    // ── Phase A: the claim, in the keep transaction ─────────────────────────────

    /**
     * Writes the run's one claim row for the pieces it just moved to plan_held ({@code heldPieceIds}; empty → nothing).
     * Runs on {@code callerJdbc} (the keep transaction, tenant context set); the push is registered for after commit.
     */
    public void claim(JdbcTemplate callerJdbc, UUID tenantId, UUID keepRunId, List<String> heldPieceIds) {
        if (heldPieceIds.isEmpty()) return;
        PieceShopifyRules.Setup setup = PieceShopifyRules.setup(callerJdbc, tenantId);
        UUID mainId = setup.mainId();
        if (!enabled) { skip(callerJdbc, tenantId, keepRunId, mainId, SHOPIFY_HOLD_OFF, null); return; }
        if (mainId == null || setup.skipReason() != null) {
            skip(callerJdbc, tenantId, keepRunId, mainId,
                setup.skipReason() == null ? PieceShopifyRules.NO_MAIN_WAREHOUSE : setup.skipReason(), null);
            return;
        }
        Map<String, Integer> deltas = new LinkedHashMap<>();
        List<String> pieceIds = new ArrayList<>();
        List<Map<String, String>> excluded = new ArrayList<>();
        for (String pieceId : heldPieceIds) {
            UUID variantId = callerJdbc.queryForObject("SELECT variant_id FROM pieces WHERE id = ? AND tenant_id = ?",
                UUID.class, pieceId, tenantId);
            PieceShopifyRules.Verdict v = PieceShopifyRules.countedAtMain(callerJdbc, tenantId, pieceId);
            if (!v.write()) {
                excluded.add(Map.of("piece_id", pieceId, "variant_id", String.valueOf(variantId), "reason", v.skipReason()));
                continue;
            }
            deltas.merge(variantId.toString(), 1, Integer::sum);
            pieceIds.add(pieceId);
        }
        String payload = excluded.isEmpty() ? "{}" : json(Map.of("excluded", excluded));
        if (pieceIds.isEmpty()) { skip(callerJdbc, tenantId, keepRunId, mainId, NOTHING_COUNTED, payload); return; }
        UUID syncId = callerJdbc.query(
            "INSERT INTO plan_hold_shopify_syncs (tenant_id, keep_run_id, location_id, status, deltas, piece_ids, payload) " +
            "VALUES (?, ?, ?, 'queued', ?::jsonb, ?::jsonb, ?::jsonb) ON CONFLICT (keep_run_id) DO NOTHING RETURNING id",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
            tenantId, keepRunId, mainId, json(deltas), json(pieceIds), payload);
        log.info("Plan hold Shopify claim tenant={} run={} pieces={} excluded={}", tenantId, keepRunId, pieceIds.size(),
            excluded.size());
        if (syncId != null) ShopifyInventoryService.afterCommit(() -> self.push(tenantId, syncId));
    }

    private void skip(JdbcTemplate callerJdbc, UUID tenantId, UUID keepRunId, UUID locationId, String reason, String payload) {
        log.info("Plan hold Shopify decrement skipped tenant={} run={}: {}", tenantId, keepRunId, reason);
        callerJdbc.update(
            "INSERT INTO plan_hold_shopify_syncs (tenant_id, keep_run_id, location_id, status, reason, payload) " +
            "VALUES (?, ?, ?, 'skipped', ?, ?::jsonb) ON CONFLICT (keep_run_id) DO NOTHING",
            tenantId, keepRunId, locationId, reason, payload == null ? "{}" : payload);
    }

    // ── Phase B: the one attempt ────────────────────────────────────────────────

    @Async
    public CompletableFuture<Void> push(UUID tenantId, UUID syncId) {
        TenantContext.runAs(tenantId, () -> {
            try {
                pushNow(tenantId, syncId);
            } catch (Exception e) {
                log.error("Plan hold Shopify push failed unexpectedly sync={}", syncId, e);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    /** queued/failed → pending (the one-sender guard), ONE pushPlanHold attempt, then the outcome. */
    void pushNow(UUID tenantId, UUID syncId) {
        if (Boolean.TRUE.equals(tx.execute(s -> IncrementRecoveryRules.held(jdbc, tenantId)))) return;
        Map<String, Object> claim = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "UPDATE plan_hold_shopify_syncs SET status = 'pending', send_started_at = now(), " +
                "    attempt_count = attempt_count + 1 " +
                "WHERE id = ? AND tenant_id = ? AND status IN ('queued', 'failed') AND attempt_count < ? " +
                "RETURNING keep_run_id, location_id, deltas::text AS deltas",
                syncId, tenantId, MAX_ATTEMPTS);
            return rows.isEmpty() ? null : rows.get(0);
        });
        if (claim == null) return;
        UUID runId = (UUID) claim.get("keep_run_id");

        Prepared p;
        try {
            p = tx.execute(s -> prepare(tenantId, (UUID) claim.get("location_id"), (String) claim.get("deltas")));
        } catch (RuntimeException e) {
            mark(tenantId, syncId, "failed", "Not sent: " + e.getMessage());
            return;
        }
        // Part D P2: never a −N onto a hidden (inactive) level — the whole push is refused, nothing sent.
        try {
            Set<String> inactive = shopify.inactiveMainLevels(p.shopDomain(), p.token(), p.locationGid(),
                p.deltas().stream().map(ShopifyGateway.InventoryDelta::inventoryItemGid).toList());
            if (inactive != null && !inactive.isEmpty()) {
                tx.execute(s -> jdbc.update(
                    "UPDATE plan_hold_shopify_syncs SET status = 'skipped', reason = ?, error = ? " +
                    "WHERE id = ? AND tenant_id = ? AND status = 'pending'",
                    ShopifyMainLevelInactiveException.REASON,
                    "Not sent — no active level at the Traced location for " + inactive, syncId, tenantId));
                log.warn("Plan hold Shopify push skipped {} run={} items={} — nothing sent",
                    ShopifyMainLevelInactiveException.REASON, runId, inactive);
                return;
            }
        } catch (RuntimeException e) {
            mark(tenantId, syncId, "failed", "Not sent: " + e.getMessage());
            return;
        }
        String key = ShopifyGateway.idempotencyKey(tenantId, "plan_hold", runId.toString(), null, p.locationGid());
        try {
            shopify.pushPlanHold(p.shopDomain(), p.token(), p.deltas(), p.locationGid(),
                "traced://plan-hold/" + runId, key);
            mark(tenantId, syncId, "pushed", null);
        } catch (ShopifyAmbiguousException e) {
            mark(tenantId, syncId, "failed_ambiguous", e.getMessage());
            log.error("Plan hold Shopify push AMBIGUOUS run={} — verify in Shopify, NOT re-sending: {}", runId,
                e.getMessage());
        } catch (ShopifyException e) {
            tx.execute(s -> ShopifyLocationState.noteFailure(jdbc, tenantId, (UUID) claim.get("location_id"), e.getMessage()));
            mark(tenantId, syncId, "failed", e.getMessage());
        } catch (RuntimeException e) {
            mark(tenantId, syncId, "failed_ambiguous", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private record Prepared(String shopDomain, String token, String locationGid, List<ShopifyGateway.InventoryDelta> deltas) {}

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
        try {
            JsonNode node = mapper.readTree(deltasJson);
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                UUID variantId = UUID.fromString(e.getKey());
                String gid = jdbc.queryForObject("SELECT external_id FROM variants WHERE id = ? AND tenant_id = ?",
                    String.class, variantId, tenantId);
                String item = itemIds.resolve(tenantId, variantId, gid, store.shopDomain(), token);
                deltas.add(new ShopifyGateway.InventoryDelta(item, -e.getValue().asInt()));
            }
        } catch (ShopifyException e) {
            throw new IllegalStateException("inventory item lookup failed: " + e.getMessage(), e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("unreadable deltas", e);
        }
        return new Prepared(store.shopDomain(), token, (String) loc.get("shopify_location_id"), deltas);
    }

    private void mark(UUID tenantId, UUID syncId, String status, String error) {
        tx.execute(s -> jdbc.update(
            "UPDATE plan_hold_shopify_syncs SET status = ?, error = ?, " +
            "    pushed_at = CASE WHEN ? = 'pushed' THEN now() ELSE pushed_at END " +
            "WHERE id = ? AND tenant_id = ?", status, error, status, syncId, tenantId));
        if (!"pushed".equals(status)) log.warn("Plan hold Shopify push recorded as {}: sync={} error={}", status, syncId, error);
    }

    // ── Sweep (PlanHoldShopifySweepJob, every 10 min; tests call it directly) ──

    public int sweep(UUID tenantId) {
        tx.execute(s -> jdbc.update(
            "UPDATE plan_hold_shopify_syncs SET status = 'failed_ambiguous', " +
            "    error = 'Send started but never confirmed — verify in Shopify' " +
            "WHERE tenant_id = ? AND status = 'pending' AND send_started_at < now() - interval '15 minutes'",
            tenantId));
        List<UUID> due = tx.execute(s -> jdbc.queryForList(
            "SELECT id FROM plan_hold_shopify_syncs WHERE tenant_id = ? " +
            "AND ((status = 'queued' AND created_at < now() - interval '1 minute') " +
            "  OR (status = 'failed' AND attempt_count < ?)) " +
            "ORDER BY created_at, id LIMIT 50", UUID.class, tenantId, MAX_ATTEMPTS));
        if (due == null) return 0;
        for (UUID id : due) pushNow(tenantId, id);
        return due.size();
    }

    // ── Release ────────────────────────────────────────────────────────────────

    public enum Release { PUSHED, NOT_COUNTED, AMBIGUOUS }

    /**
     * THE release rule, inside the restore transaction (caller's jdbc, tenant context): the hold of {@code pieceId} by
     * {@code keepRunId} reached Shopify → PUSHED (the +1 is owed); its claim was never sent (queued, or failed — nothing
     * applied) → the claim is closed 'skipped' {@link #RELEASED_BEFORE_SENT} (its −N never goes out) and NOT_COUNTED;
     * sent with no outcome → AMBIGUOUS (no +1; the claim's own alert stands); anything else → NOT_COUNTED.
     */
    public static Release releaseVerdict(JdbcTemplate callerJdbc, UUID tenantId, UUID keepRunId, String pieceId) {
        if (keepRunId == null) return Release.NOT_COUNTED;
        List<Map<String, Object>> rows = callerJdbc.queryForList(
            "SELECT id, status, jsonb_exists(piece_ids, ?) AS has_piece FROM plan_hold_shopify_syncs " +
            "WHERE tenant_id = ? AND keep_run_id = ? FOR UPDATE", pieceId, tenantId, keepRunId);
        if (rows.isEmpty()) return Release.NOT_COUNTED;
        Map<String, Object> r = rows.get(0);
        String status = (String) r.get("status");
        boolean hasPiece = Boolean.TRUE.equals(r.get("has_piece"));
        if (!hasPiece) return Release.NOT_COUNTED;
        return switch (status) {
            case "pushed" -> Release.PUSHED;
            case "queued", "failed" -> {
                callerJdbc.update("UPDATE plan_hold_shopify_syncs SET status = 'skipped', reason = ? " +
                    "WHERE id = ? AND tenant_id = ? AND status IN ('queued', 'failed')",
                    RELEASED_BEFORE_SENT, r.get("id"), tenantId);
                yield Release.NOT_COUNTED;
            }
            case "pending", "failed_ambiguous" -> Release.AMBIGUOUS;
            default -> Release.NOT_COUNTED;
        };
    }

    /**
     * For Main reconcile: TRUE when this plan-held piece's hold took it out of Shopify's count (claim 'pushed' with the
     * piece). Aliases {@code p} (pieces). A held piece whose hold never reached Shopify is still, for Shopify, an
     * available piece.
     */
    public static String holdPushedSql(String p) {
        return "EXISTS (SELECT 1 FROM piece_events phe JOIN plan_hold_shopify_syncs phs " +
               "  ON phs.tenant_id = phe.tenant_id AND phs.keep_run_id::text = phe.metadata->>'keep_run_id' " +
               "WHERE phe.piece_id = " + p + ".id AND phe.tenant_id = " + p + ".tenant_id " +
               "  AND phe.to_status = 'plan_held'::piece_status " +
               "  AND phe.id = (SELECT max(e2.id) FROM piece_events e2 WHERE e2.piece_id = " + p + ".id " +
               "                AND e2.tenant_id = " + p + ".tenant_id AND e2.to_status = 'plan_held'::piece_status) " +
               "  AND phs.status = 'pushed' AND jsonb_exists(phs.piece_ids, " + p + ".id))";
    }

    private String json(Object o) {
        try { return mapper.writeValueAsString(o); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
