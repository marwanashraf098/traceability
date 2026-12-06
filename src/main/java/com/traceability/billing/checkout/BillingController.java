package com.traceability.billing.checkout;

import com.traceability.billing.receipt.BillingPaymentHistory;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.tenancy.TenantContext;
import com.traceability.identity.CustomUserDetails;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kashier S4 — the owner's billing endpoints. OWNER only (managers / workers 403), bearer JWT only (an embedded Shopify
 * principal is refused by {@link BillingEndpointsOffFilter}), and 404 — before the body is read — unless billing is on
 * for the caller's tenant (BillingRollout, same filter). Not transactional: the checkout calls Kashier.
 */
@RestController
@RequestMapping("/api/v1/billing")
public class BillingController {

    public record CheckoutRequest(String planCode, String interval) {}

    private final BillingCheckoutService service;
    private final BillingPaymentHistory history;
    private final BillingRenewalService renewals;
    private final BillingRecoverySettings recovery;

    private BillingCardUpdateService cardUpdate;

    public BillingController(BillingCheckoutService service, BillingPaymentHistory history,
                             BillingRenewalService renewals, BillingRecoverySettings recovery,
                             BillingCardUpdateService cardUpdate) {
        this.cardUpdate = cardUpdate;
        this.service = service;
        this.history = history;
        this.renewals = renewals;
        this.recovery = recovery;
    }

    @GetMapping
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> overview() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.overview());
    }

    /** Price and plan come from billing_plans only; the body names a plan, never an amount. */
    @PostMapping("/checkout")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> checkout(@RequestBody CheckoutRequest body,
                                                        @AuthenticationPrincipal CustomUserDetails principal) {
        BillingCheckoutService.CheckoutResult r = service.checkout(principal.userId(),
                body == null ? null : body.planCode(), body == null ? null : body.interval());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attemptId", r.attemptId().toString());
        out.put("redirectUrl", r.redirectUrl());
        out.put("reused", r.reused());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
    }

    @GetMapping("/checkout/current")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> current() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.current());
    }

    /**
     * S6a — "Pay now" on the saved card for a past_due subscription: ONE charge of the declined period (no body).
     * 404 unless {@code TRACED_BILLING_PAY_NOW_ENABLED}. Answers the public result only: paid | declined | checking.
     */
    @PostMapping("/pay-now")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> payNow(@AuthenticationPrincipal CustomUserDetails principal) {
        if (!recovery.payNowEnabled()) return ResponseEntity.notFound().build();
        BillingRenewalService.Outcome o = renewals.payNow(TenantContext.require(), principal.userId());
        String status = switch (o) {
            case SUCCEEDED -> "paid";
            case DECLINED -> "declined";
            case FAILED -> "failed";
            default -> "checking";
        };
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
    }

    /** S6a — "Use another card": a hosted Kashier page for the declined period (no body). 404 unless Pay now is on. */
    @PostMapping("/pay-now/session")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> payNowSession(@AuthenticationPrincipal CustomUserDetails principal) {
        if (!recovery.payNowEnabled()) return ResponseEntity.notFound().build();
        BillingCheckoutService.CheckoutResult r = service.recoverySession(principal.userId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attemptId", r.attemptId().toString());
        out.put("redirectUrl", r.redirectUrl());
        out.put("reused", r.reused());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
    }

    /**
     * Change card — an ACTIVE subscriber opens Kashier's hosted page for a 1.00 EGP card check (no body). 404 unless
     * {@code TRACED_BILLING_CARD_UPDATE_ENABLED}. Answers the redirect URL only; the card is saved by the settle path.
     */
    @PostMapping("/card")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> changeCard(@AuthenticationPrincipal CustomUserDetails principal) {
        if (!cardUpdate.settings().enabled()) return ResponseEntity.notFound().build();
        BillingCheckoutService.CheckoutResult r = cardUpdate.start(principal.userId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attemptId", r.attemptId().toString());
        out.put("redirectUrl", r.redirectUrl());
        out.put("reused", r.reused());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
    }

    /** S5b — payment history, newest first ({@link BillingPaymentHistory}; size capped at 50). */
    @GetMapping("/payments")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> payments(@RequestParam(defaultValue = "0") int page,
                                                        @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(history.page(page, size));
    }
}
