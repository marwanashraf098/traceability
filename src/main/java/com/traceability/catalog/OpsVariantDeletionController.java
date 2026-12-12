package com.traceability.catalog;

import com.traceability.review.OpsSecretGuard;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Deleted variants, Part B — candidate source (e): the ONE-OFF backfill. No JWT: OpsSecretFilter + OpsSecretGuard
 * (X-Ops-Secret; 404 when TRACED_OPS_SECRET is unset, 403 when wrong).
 *
 *   POST /api/v1/ops/variant-deletion/backfill {tenantId?, apply}
 *   apply=false (default): the candidates are READ in Shopify (nodes(ids:)) and reported per tenant; nothing written.
 *   apply=true: the same, and the marks are written (variants.shopify_deleted_* + the variant_deleted failure class —
 *   metadata only: no piece moves, no Shopify write).
 * Without tenantId: every tenant with a store that isn't disconnected (tenant ids only, on the owner pool); every
 * per-tenant read and write runs under that tenant's RLS.
 */
@RestController
@RequestMapping("/api/v1/ops/variant-deletion")
public class OpsVariantDeletionController {

    private final OpsSecretGuard guard;
    private final VariantDeletion deletion;
    private final JdbcTemplate ownerJdbc;

    public OpsVariantDeletionController(OpsSecretGuard guard, VariantDeletion deletion,
                                        @FlywayDataSource DataSource ownerDs) {
        this.guard = guard;
        this.deletion = deletion;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
    }

    public record Request(UUID tenantId, Boolean apply) {}

    public record StoreReport(UUID storeId, int checked, String error, List<VariantDeletion.Described> marked,
                              List<VariantDeletion.Described> cleared, int stillLive) {}

    public record TenantReport(UUID tenantId, String tenantName, List<StoreReport> stores) {}

    public record Result(String mode, List<TenantReport> tenants) {}

    @PostMapping("/backfill")
    public Result backfill(@RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
                           @RequestBody(required = false) Request req) {
        guard.check(secret);
        boolean apply = req != null && Boolean.TRUE.equals(req.apply());
        List<UUID> tenants = req != null && req.tenantId() != null ? List.of(req.tenantId()) : ownerJdbc.queryForList(
            "SELECT DISTINCT tenant_id FROM stores WHERE status <> 'disconnected' ORDER BY tenant_id", UUID.class);
        List<TenantReport> out = new ArrayList<>();
        for (UUID t : tenants) {
            String name = ownerJdbc.query("SELECT name FROM tenants WHERE id = ?", rs -> rs.next() ? rs.getString(1) : null, t);
            List<StoreReport> stores = new ArrayList<>();
            Iterable<java.util.Map.Entry<UUID, List<UUID>>> byStore =
                deletion.candidatesByStore(t, VariantDeletion.BACKFILL_CANDIDATES_SQL).entrySet();
            for (java.util.Map.Entry<UUID, List<UUID>> e : byStore) {
                VariantDeletion.Outcome o = deletion.check(t, e.getKey(), e.getValue(), VariantDeletion.Source.BACKFILL, apply);
                stores.add(new StoreReport(e.getKey(), o.checked(), o.error(), deletion.describe(t, o.marked()),
                    deletion.describe(t, o.cleared()), o.present().size() - o.cleared().size()));
            }
            if (!stores.isEmpty()) out.add(new TenantReport(t, name, stores));
        }
        return new Result(apply ? "apply" : "dry_run", out);
    }
}
