package com.traceability.inventory;

import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Exceptions center (FR-15.3).
 *
 * GET  /api/v1/exceptions           — paginated open-exception list, sorted CRITICAL→LOW then oldest
 * GET  /api/v1/exceptions/count     — open-exception count (shell notification bell)
 * POST /api/v1/exceptions/resolve   — acknowledge / mark resolved (writes audit record)
 * GET  /api/v1/exceptions/resolutions — audit trail of resolved exceptions
 * POST /api/v1/exceptions/void-hold-sync/repush — FR-13.x manual repush of a failed
 *      void_correction/hold_enter Shopify decrement (does NOT resolve the exception —
 *      call /resolve separately once the operator confirms the repush succeeded)
 */
@RestController
@RequestMapping("/api/v1/exceptions")
public class ExceptionController {

    private final ExceptionService        svc;
    private final ShopifyInventoryService shopifyInventory;
    private final OpenExceptionCountCache countCache;

    public ExceptionController(ExceptionService svc, ShopifyInventoryService shopifyInventory,
                               OpenExceptionCountCache countCache) {
        this.svc = svc;
        this.shopifyInventory = shopifyInventory;
        this.countCache = countCache;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> list(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String severity,
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "50") int size) {
        return svc.listExceptions(type, severity, page, Math.min(size, 200));
    }

    /**
     * count — unchanged shape/meaning, the shell nav badge keeps reading this key as-is.
     * critical/warning added alongside for the Overview dashboard's severity split
     * (CRITICAL → critical, HIGH+MEDIUM+LOW → warning) — backward-compatible addition.
     * One run at a time per tenant, kept briefly ({@link OpenExceptionCountCache}, ClickUp 123ru7v4m8u).
     */
    @GetMapping("/count")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> count() {
        var counts = countCache.get(TenantContext.require(), svc::countOpenExceptionsBySeverity);
        return Map.of("count", counts.total(), "critical", counts.critical(), "warning", counts.warning());
    }

    @PostMapping("/resolve")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resolve(
            @RequestBody ResolveRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        svc.resolve(req.exceptionType(), req.subjectKey(), principal.userId(), req.note());
        countCache.invalidate(TenantContext.require());
    }

    @GetMapping("/resolutions")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public List<Map<String, Object>> resolutions(
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "50") int size) {
        return svc.listResolutions(page, Math.min(size, 200));
    }

    public record ResolveRequest(String exceptionType, String subjectKey, String note) {}

    public record RepushRequest(String triggerType, String triggerId) {}

    public record IncrementRepushRequest(String triggerType, String triggerId, UUID variantId, boolean confirmOld) {}

    /** Manual repush of a failed increment (receiving_session / return_inspection / hold_exit),
     *  legacy included. 409 CONFIRMATION_REQUIRED for a claim older than 24 h until confirmOld. */
    @PostMapping("/increment-sync/repush")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void repushIncrementSync(@RequestBody IncrementRepushRequest req) {
        shopifyInventory.repushFailedIncrement(req.triggerType(), req.triggerId(), req.variantId(), req.confirmOld());
        countCache.invalidate(TenantContext.require());
    }

    @PostMapping("/void-hold-sync/repush")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void repushVoidHoldSync(@RequestBody RepushRequest req) {
        shopifyInventory.repushFailedVoidOrHold(req.triggerType(), req.triggerId());
        countCache.invalidate(TenantContext.require());
    }
}
