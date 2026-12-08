package com.traceability.portal;

import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

/**
 * Shopify-native returns S5a — the drawer's Shopify actions and the owner's switch. Every endpoint answers 404 for a
 * tenant not listed in TRACED_SHOPIFY_RETURNS_SYNC_TENANTS (GET of the switch answers {visible:false}), and 404 for a
 * request that isn't the caller's.
 */
@RestController
@RequestMapping("/api/v1")
public class ShopifyReturnSyncController {

    private final ShopifyReturnSyncService sync;
    private final ShopifyReturnSyncScheduler scheduler;
    private final ShopifyReturnSyncSettingsService settings;
    private final ShopifyReturnSyncRollout rollout;

    public ShopifyReturnSyncController(ShopifyReturnSyncService sync, ShopifyReturnSyncScheduler scheduler,
                                       ShopifyReturnSyncSettingsService settings, ShopifyReturnSyncRollout rollout) {
        this.sync = sync;
        this.scheduler = scheduler;
        this.settings = settings;
        this.rollout = rollout;
    }

    public record SwitchRequest(Boolean enabled) {}

    @GetMapping("/tenant/shopify-returns-sync")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> getSettings() {
        return settings.get();
    }

    @PutMapping("/tenant/shopify-returns-sync")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> putSettings(@RequestBody(required = false) SwitchRequest body,
                                           @AuthenticationPrincipal CustomUserDetails principal) {
        if (body == null || body.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled is required");
        }
        return settings.set(body.enabled(), principal.userId());
    }

    public record ExchangeHoldRequest(Boolean enabled, Integer releaseDays) {}

    /** R4 — "Put exchange items aside in Shopify" + the auto-release setting (releaseDays null = keep held). */
    @PutMapping("/tenant/shopify-returns-sync/exchange-hold")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> putExchangeHold(@RequestBody(required = false) ExchangeHoldRequest body,
                                               @AuthenticationPrincipal CustomUserDetails principal) {
        if (body == null || body.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled is required");
        }
        return settings.setExchangeHold(body.enabled(), body.releaseDays(), principal.userId());
    }

    /**
     * "Try again" (failed — also after the automatic attempts ran out / not sure it was created / not synced): a fresh
     * cycle, enqueued right away. R2: on a created return whose close / cancel waits for a person, it re-reads the
     * return in Shopify and either records it already ended or re-arms the end. A refusal is a coded 409 the drawer shows (never a silent no-op).
     */
    @PostMapping("/return-requests/{id}/shopify-sync/retry")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> retry(@PathVariable UUID id, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = own(id);
        Map<String, Object> out = sync.retry(tenantId, id, principal == null ? null : principal.userId());
        scheduler.nudgeInScope(tenantId, id);
        return out;
    }

    /** "Check again" — runs the next Shopify step now (e.g. look for an unconfirmed return). */
    @PostMapping("/return-requests/{id}/shopify-sync/check")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void check(@PathVariable UUID id) {
        UUID tenantId = own(id);
        scheduler.nudgeInScope(tenantId, id);
    }

    /** "I checked it in Shopify" — dismisses what waits for a person. */
    @PostMapping("/return-requests/{id}/shopify-sync/checked")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void checked(@PathVariable UUID id, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = own(id);
        sync.markChecked(tenantId, id, principal.userId());
        scheduler.nudgeInScope(tenantId, id);   // R2 gap 1: a re-armed request's next step runs now
    }

    /** R3 — "I recorded it in Shopify": the refunds left to a person on this request are settled by hand. */
    @PostMapping("/return-requests/{id}/shopify-sync/refund-recorded")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void refundRecorded(@PathVariable UUID id, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = own(id);
        sync.markRefundRecorded(tenantId, id, principal.userId());
        scheduler.nudgeInScope(tenantId, id);   // the end may go ahead now
    }

    private UUID own(UUID id) {
        UUID tenantId = TenantContext.require();
        // R2 gap 3: an unlisted tenant reaches these only for a return Traced already created (followed to its end).
        if (!rollout.listed(tenantId) && !sync.hasShopifyReturn(tenantId, id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        // Inside the service's tenant transaction — never a bare read here (RLS: no transaction = no tenant).
        if (!sync.ownedBy(tenantId, id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return tenantId;
    }
}
