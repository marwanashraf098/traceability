package com.traceability.billing.freegate;

import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The keep picker (owner only, bearer only — under /api/v1/billing, so BillingEndpointsOffFilter answers 404 while
 * billing is off for the tenant). Used by the Free plan gate's step 3 and by Settings › Billing.
 */
@RestController
@RequestMapping("/api/v1/billing/keep/pieces")
@PreAuthorize("hasRole('OWNER')")
public class KeepPiecesController {

    private final KeepPiecesService service;

    public KeepPiecesController(KeepPiecesService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> get() {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.view(tenantId));
    }

    public record MethodBody(String method) {}

    @PutMapping("/method")
    public Map<String, Object> method(@RequestBody MethodBody body, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.setMethod(tenantId, principal.userId(),
            body == null ? null : body.method()));
    }

    public record LocationBody(UUID locationId) {}

    @PutMapping("/location")
    public Map<String, Object> location(@RequestBody LocationBody body,
                                        @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.setLocation(tenantId, principal.userId(),
            body == null ? null : body.locationId()));
    }

    public record TickBody(Boolean keep) {}

    @PutMapping("/variants/{variantId}")
    public Map<String, Object> tick(@PathVariable UUID variantId, @RequestBody TickBody body,
                                    @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.tick(tenantId, principal.userId(), variantId,
            body != null && Boolean.TRUE.equals(body.keep())));
    }

    /** relayEventId (a paired phone's scan) is accepted like every scan screen; the scan is the same either way. */
    public record ScanBody(String code, String mode, UUID relayEventId) {}

    @PostMapping("/scan")
    public Map<String, Object> scan(@RequestBody ScanBody body, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.scan(tenantId, principal.userId(),
            body == null ? null : body.code(), body == null ? null : body.mode()));
    }

    @DeleteMapping("/scans/{pieceId}")
    public Map<String, Object> unscan(@PathVariable String pieceId) {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.unscan(tenantId, pieceId));
    }

    @DeleteMapping("/scans")
    public Map<String, Object> clear(@RequestParam(required = false) String mode) {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.clear(tenantId, mode));
    }
}
