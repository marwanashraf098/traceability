package com.traceability.catalog;

import com.traceability.inventory.VariantRemapService;
import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

/**
 * Deleted variants, Part B — the in-app fix for a variant deleted in Shopify that still holds pieces: move them to its
 * live twin through {@link VariantRemapService} (the Part A runner, every guard unchanged: same product, same title,
 * options when both have them, proven deleted, no open stock take, the twin's fresh Shopify count equal to Traced's).
 * Owner / manager only.
 *
 *   GET  /api/v1/variants/{id}/remap-candidates — the live variants it could move to, each with a dry run (reads only,
 *        one fresh Shopify read per candidate; nothing written or sent).
 *   POST /api/v1/variants/{id}/remap {toVariantId} — moves the pieces (apply), audited as the signed-in user.
 */
@RestController
@RequestMapping("/api/v1/variants")
public class VariantRemapController {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final VariantRemapService remap;

    public VariantRemapController(JdbcTemplate jdbc, PlatformTransactionManager txm, VariantRemapService remap) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.remap = remap;
    }

    public record Candidate(UUID variantId, String title, String sku, String status, String reason,
                            Map<String, Integer> moving) {}

    public record Candidates(UUID variantId, String productTitle, String title, boolean shopifyDeleted,
                             List<Candidate> candidates) {}

    public record RemapRequest(UUID toVariantId) {}

    @GetMapping("/{id}/remap-candidates")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public Candidates candidates(@PathVariable UUID id) {
        UUID tenantId = TenantContext.require();
        Map<String, Object> dead = tx.execute(s -> {
            List<Map<String, Object>> r = jdbc.queryForList(
                "SELECT v.id, v.title, p.title AS product_title, " + VariantRemapService.DELETED_EVIDENCE_SQL + " AS deleted " +
                "FROM variants v JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
                "WHERE v.tenant_id = ? AND v.id = ?", tenantId, id, tenantId, id, tenantId, id);
            return r.isEmpty() ? null : r.get(0);
        });
        if (dead == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Variant not found");
        boolean deleted = Boolean.TRUE.equals(dead.get("deleted"));
        if (!deleted) return new Candidates(id, (String) dead.get("product_title"), (String) dead.get("title"), false, List.of());

        // Same product, same title, options equal where both have them, not itself deleted.
        List<Map<String, Object>> twins = tx.execute(s -> jdbc.queryForList(
            "SELECT l.id, l.title, l.sku FROM variants d JOIN variants l ON l.tenant_id = d.tenant_id " +
            "  AND l.product_id = d.product_id AND l.id <> d.id AND l.title = d.title " +
            "  AND (d.option1 IS NULL OR l.option1 IS NULL OR d.option1 = l.option1) " +
            "  AND (d.option2 IS NULL OR l.option2 IS NULL OR d.option2 = l.option2) " +
            "  AND (d.option3 IS NULL OR l.option3 IS NULL OR d.option3 = l.option3) " +
            "  AND l.shopify_deleted_at IS NULL " +
            "WHERE d.tenant_id = ? AND d.id = ? ORDER BY l.title, l.id",
            tenantId, id));
        List<Candidate> out = new ArrayList<>();
        for (Map<String, Object> t : twins) {
            UUID live = (UUID) t.get("id");
            VariantRemapService.Result r = remap.run(List.of(new VariantRemapService.Pair(id, live)), false, null);
            String status = r.refused() != null ? "refused" : r.pairs().get(0).status();
            String reason = r.refused() != null ? r.refused() : r.pairs().get(0).reason();
            Map<String, Integer> moving = r.pairs().isEmpty() ? Map.of() : r.pairs().get(0).moving();
            out.add(new Candidate(live, (String) t.get("title"), (String) t.get("sku"), status, reason, moving));
        }
        return new Candidates(id, (String) dead.get("product_title"), (String) dead.get("title"), true, out);
    }

    @PostMapping("/{id}/remap")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public VariantRemapService.PairResult remap(@PathVariable UUID id, @RequestBody RemapRequest req,
                                                @AuthenticationPrincipal CustomUserDetails principal) {
        if (req == null || req.toVariantId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "toVariantId is required");
        }
        VariantRemapService.Result r = remap.run(List.of(new VariantRemapService.Pair(id, req.toVariantId())), true,
            principal == null ? null : principal.userId());
        if (r.refused() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Can't move the pieces: " + r.refused());
        }
        VariantRemapService.PairResult p = r.pairs().get(0);
        if (!"applied".equals(p.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Can't move the pieces: " + p.reason());
        }
        return p;
    }
}
