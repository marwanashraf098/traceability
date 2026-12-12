package com.traceability.inventory;

import com.traceability.account.AuditService;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/**
 * Transfer departure catch-up (V296, approved by Marawan 2026-12-12, Allshades) — the ops runner. For named pieces out
 * on a send-and-back trip whose send claim left them out (their arrival had not reached Shopify then) and whose arrival
 * counts at Main now, it claims the missing departure ({@link TransferShopifySync#claimCatchUp}) and sends it through
 * the existing transfer push (pushTransferOut, −N at the Traced Main location only, one attempt).
 *
 * Dry run by default: every piece's {@link TransferShopifySync#checkCatchUp} verdict and the −N per variant, nothing
 * written. Apply: all-or-nothing — any piece not eligible refuses the whole run (nothing claimed); else one
 * transaction claims, then (no transaction open) each claim is pushed once. Caller: TenantContext set.
 */
@Service
public class TransferDepartureCatchUpService {

    private static final Logger log = LoggerFactory.getLogger(TransferDepartureCatchUpService.class);
    static final String SOURCE_OPS = "ops";

    public record PieceResult(String piece, String pieceId, String barcode, UUID transferId, UUID variantId,
                              boolean eligible, String reason) {}

    public record SyncResult(UUID syncId, UUID transferId, String status, String error, Map<String, Integer> deltas) {}

    public record Result(UUID tenantId, String mode, String refused, List<PieceResult> pieces,
                         Map<String, Integer> decrementByVariant, List<SyncResult> syncs) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransferShopifySync sync;
    private final AuditService audit;

    public TransferDepartureCatchUpService(JdbcTemplate jdbc, PlatformTransactionManager txm, TransferShopifySync sync,
                                           AuditService audit) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.sync = sync;
        this.audit = audit;
    }

    /** {@code pieces}: piece ids, short codes (P002924) or barcodes. */
    public Result run(List<String> pieces, boolean apply) {
        UUID tenantId = TenantContext.require();
        if (pieces == null || pieces.isEmpty()) throw new IllegalArgumentException("pieces is required");
        String mode = apply ? "apply" : "dry_run";

        List<PieceResult> checks = tx.execute(s -> check(tenantId, pieces));
        Map<String, Integer> byVariant = new TreeMap<>();
        checks.stream().filter(PieceResult::eligible).forEach(c -> byVariant.merge(c.variantId().toString(), 1, Integer::sum));
        boolean allEligible = checks.stream().allMatch(PieceResult::eligible);
        if (!apply) return new Result(tenantId, mode, allEligible ? null : "pieces_not_eligible", checks, byVariant, List.of());
        if (!allEligible) return new Result(tenantId, mode, "pieces_not_eligible", checks, byVariant, List.of());

        List<String> ids = checks.stream().map(PieceResult::pieceId).toList();
        List<UUID> syncIds = tx.execute(s -> {
            List<UUID> claimed = sync.claimCatchUp(tenantId, ids, SOURCE_OPS, false);
            audit.record(null, "transfer_departure_catch_up", "transfer_shopify_sync",
                claimed.stream().map(UUID::toString).reduce((a, b) -> a + "," + b).orElse(""),
                Map.of("pieces", ids, "decrement_by_variant", byVariant));
            return claimed;
        });
        // After commit — no transaction open during the Shopify call; one attempt per claim.
        for (UUID id : syncIds) {
            try {
                sync.pushNow(tenantId, id);
            } catch (Exception e) {
                log.warn("Transfer catch-up push failed unexpectedly sync={} — the sweep handles it: {}", id,
                    e.getClass().getSimpleName());
            }
        }
        List<SyncResult> out = tx.execute(s -> syncIds.stream().map(id -> jdbc.queryForObject(
            "SELECT transfer_id, status, error, deltas::text AS deltas FROM transfer_shopify_syncs " +
            "WHERE id = ? AND tenant_id = ?", (rs, i) -> new SyncResult(id, rs.getObject(1, UUID.class),
                rs.getString(2), rs.getString(3), parseDeltas(rs.getString(4))), id, tenantId)).toList());
        log.info("Transfer departure catch-up applied tenant={} pieces={} syncs={}", tenantId, ids.size(), out);
        return new Result(tenantId, mode, null, checks, byVariant, out);
    }

    private List<PieceResult> check(UUID tenantId, List<String> pieces) {
        List<PieceResult> out = new ArrayList<>();
        for (String piece : new LinkedHashSet<>(pieces)) {
            List<String> ids = jdbc.queryForList(
                "SELECT id FROM pieces WHERE tenant_id = ? AND (id = ? OR short_code = ? OR barcode = ?)",
                String.class, tenantId, piece, piece, piece);
            if (ids.size() != 1) {
                out.add(new PieceResult(piece, null, null, null, null, false, ids.isEmpty() ? "piece_not_found" : "ambiguous_piece"));
                continue;
            }
            TransferShopifySync.CatchUpCheck c = sync.checkCatchUp(tenantId, ids.get(0), false);
            out.add(new PieceResult(piece, c.pieceId(), c.barcode(), c.transferId(), c.variantId(), c.eligible(), c.reason()));
        }
        return out;
    }

    private static Map<String, Integer> parseDeltas(String json) {
        Map<String, Integer> m = new TreeMap<>();
        if (json == null) return m;
        try {
            new com.fasterxml.jackson.databind.ObjectMapper().readTree(json).fields()
                .forEachRemaining(e -> m.put(e.getKey(), e.getValue().asInt()));
        } catch (Exception ignored) {
            // display only
        }
        return m;
    }
}
