package com.traceability.billing.keep;

import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S7b — the keep picker. Owner only, bearer only; under /api/v1/billing, so BillingEndpointsOffFilter answers
 * 404 before the body is read while billing is off for the tenant (and to an embedded Shopify principal).
 */
@RestController
@RequestMapping("/api/v1/billing/keep")
public class PlanKeepController {

    private final PlanKeepService service;

    public PlanKeepController(PlanKeepService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> get() {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.view(tenantId));
    }

    public record ChoiceBody(String boundaryKey, List<UUID> userIds, List<UUID> locationIds, Map<UUID, Integer> pieces) {}

    @PutMapping
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> put(@RequestBody ChoiceBody body, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return service.tx().execute(s -> service.save(tenantId, principal.userId(),
            body == null ? null : new PlanKeepService.Choice(body.boundaryKey(), body.userIds(), body.locationIds(),
                body.pieces())));
    }
}
