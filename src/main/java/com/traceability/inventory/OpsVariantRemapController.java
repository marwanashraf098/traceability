package com.traceability.inventory;

import com.traceability.review.OpsSecretGuard;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

/**
 * Variant remap (Part A, approved 2026-12-08) — ONE-OFF repair: moves a deleted Shopify variant's in-custody pieces onto
 * its live twin and sends their arrival to Shopify on the twin ({@link VariantRemapService}). Runs under the tenant
 * (app_user + RLS). No JWT: OpsSecretFilter + OpsSecretGuard (X-Ops-Secret; 404 when TRACED_OPS_SECRET is unset, 403
 * when wrong).
 *
 *   POST /api/v1/ops/variant-remap {tenantId, pairs: [{deadVariantId, liveVariantId}], apply}
 *   apply=false (default): a fresh Shopify read + the plan per pair, nothing written or sent.
 */
@RestController
@RequestMapping("/api/v1/ops/variant-remap")
public class OpsVariantRemapController {

    private final OpsSecretGuard guard;
    private final VariantRemapService remap;

    public OpsVariantRemapController(OpsSecretGuard guard, VariantRemapService remap) {
        this.guard = guard;
        this.remap = remap;
    }

    public record Request(UUID tenantId, List<VariantRemapService.Pair> pairs, Boolean apply) {}

    @PostMapping
    public VariantRemapService.Result run(@RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
                                          @RequestBody Request req) {
        guard.check(secret);
        if (req == null || req.tenantId() == null || req.pairs() == null || req.pairs().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tenantId and pairs are required");
        }
        boolean apply = Boolean.TRUE.equals(req.apply());
        return TenantContext.runAs(req.tenantId(), () -> remap.run(req.pairs(), apply, null));
    }
}
