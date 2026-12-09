package com.traceability.account;

import com.traceability.identity.CustomUserDetails;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * GET /api/v1/me — the caller's own identity (name/email/role), tenant-scoped.
 * Any authenticated role, including Worker — this is self-lookup, not a list.
 * Also carries {@code shopifyUpgradeStage} (ShopifyUpgradeNoticeService) — the app-wide upgrade notice,
 * and {@code uiState} (onboarding O1: this user's tours done / pages opened).
 */
@RestController
@RequestMapping("/api/v1/me")
public class MeController {

    private final UserService                 svc;
    private final ShopifyUpgradeNoticeService upgradeNotice;
    private final UserUiStateService          uiState;
    private final com.traceability.billing.PaidPlansAnnouncement paidPlans;

    public MeController(UserService svc, ShopifyUpgradeNoticeService upgradeNotice, UserUiStateService uiState,
                        com.traceability.billing.PaidPlansAnnouncement paidPlans) {
        this.svc           = svc;
        this.upgradeNotice = upgradeNotice;
        this.uiState       = uiState;
        this.paidPlans     = paidPlans;
    }

    /** Kashier S8 — the trial bar's dismiss. Optional (a hand-built controller / slice test has none → 404). */
    private com.traceability.billing.trial.BillingTrials billingTrials;

    /** Paid-start day (2026-12-09). Optional like billingTrials. */
    private com.traceability.billing.PaidStartDay paidStartDay;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPaidStartDay(com.traceability.billing.PaidStartDay paidStartDay) {
        this.paidStartDay = paidStartDay;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBillingTrials(com.traceability.billing.trial.BillingTrials billingTrials) {
        this.billingTrials = billingTrials;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> me(@AuthenticationPrincipal CustomUserDetails principal) {
        Map<String, Object> self = svc.getSelf(principal.userId());
        if (self == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
        }
        // App-wide Shopify upgrade notice: 'upgrade' | 'delete_old_app' | null (always null for a worker).
        self.put("shopifyUpgradeStage", upgradeNotice.stage((String) self.get("role")));
        return self;
    }

    /**
     * POST /api/v1/me/ui-state {tourDone?, pageSeen?} — onboarding O1. Any role (workers take the tours of
     * their own screens). Whitelisted ids only (UserUiStateService); an idempotent append for the caller's
     * own user id. Returns the updated {toursDone, pagesSeen}.
     */
    @PostMapping("/ui-state")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> recordUiState(@RequestBody(required = false) Map<String, Object> body,
                                             @AuthenticationPrincipal CustomUserDetails principal) {
        return uiState.record(principal.userId(), body);
    }

    /**
     * POST /api/v1/me/paid-plans-announcement {action: popup_seen | bar_dismissed} — the caller's own record (user id
     * from the JWT). 404 while the announcement isn't on for the tenant; 403 popup_seen for a worker. Returns the
     * fresh /me value ({paidStartDate, showBar, showPopup, supportContact?}).
     */
    @PostMapping("/paid-plans-announcement")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> recordPaidPlansAnnouncement(@RequestBody(required = false) Map<String, Object> body,
                                                           @AuthenticationPrincipal CustomUserDetails principal) {
        return paidPlans.record(principal.userId(), principal.role(), body);
    }

    /**
     * POST /api/v1/me/billing-trial {action: bar_dismissed} — Kashier S8: the caller's own dismiss of the trial bar
     * (user id from the JWT). 404 while the tenant has no trial bar; 403 for a worker. Returns the fresh /me value
     * ({@code billingTrial}).
     */
    @PostMapping("/billing-trial")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> recordBillingTrial(@RequestBody(required = false) Map<String, Object> body,
                                                  @AuthenticationPrincipal CustomUserDetails principal) {
        if (billingTrials == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return billingTrials.recordBarDismissed(principal.userId(), principal.role(), body);
    }

    /**
     * POST /api/v1/me/paid-start-day {action: popup_seen} — the caller closed today's paid-start-day popup (user id from
     * the JWT; once per user per Cairo day). 404 outside the tenant's paid start day; 403 for a worker. Returns the fresh
     * /me value ({@code paidStartDay}).
     */
    @PostMapping("/paid-start-day")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> recordPaidStartDay(@RequestBody(required = false) Map<String, Object> body,
                                                  @AuthenticationPrincipal CustomUserDetails principal) {
        if (paidStartDay == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return paidStartDay.record(principal.userId(), principal.role(), body);
    }
}
