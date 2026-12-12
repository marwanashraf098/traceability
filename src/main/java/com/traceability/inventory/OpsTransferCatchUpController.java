package com.traceability.inventory;

import com.traceability.review.OpsSecretGuard;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

/**
 * Transfer departure catch-up (V296, approved 2026-12-12) — sends the missing Shopify departure (−1 at the Traced Main
 * location) for named pieces out on a send-and-back trip whose send left them out ({@link TransferDepartureCatchUpService}).
 * Runs under the tenant (app_user + RLS). No JWT: OpsSecretFilter + OpsSecretGuard.
 *
 *   POST /api/v1/ops/transfer-catch-up {tenantId, pieces: [id | short code | barcode], apply}
 *   apply=false (default): the per-piece verdict and the −N per variant, nothing written or sent.
 */
@RestController
@RequestMapping("/api/v1/ops/transfer-catch-up")
public class OpsTransferCatchUpController {

    private final OpsSecretGuard guard;
    private final TransferDepartureCatchUpService catchUp;

    public OpsTransferCatchUpController(OpsSecretGuard guard, TransferDepartureCatchUpService catchUp) {
        this.guard = guard;
        this.catchUp = catchUp;
    }

    public record Request(UUID tenantId, List<String> pieces, Boolean apply) {}

    @PostMapping
    public TransferDepartureCatchUpService.Result run(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret, @RequestBody Request req) {
        guard.check(secret);
        if (req == null || req.tenantId() == null || req.pieces() == null || req.pieces().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tenantId and pieces are required");
        }
        boolean apply = Boolean.TRUE.equals(req.apply());
        return TenantContext.runAs(req.tenantId(), () -> catchUp.run(req.pieces(), apply));
    }
}
