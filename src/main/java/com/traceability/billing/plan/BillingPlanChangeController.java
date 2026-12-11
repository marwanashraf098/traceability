package com.traceability.billing.plan;

import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kashier S7a — the owner's plan-change endpoints. OWNER only, bearer only, 404 unless billing is on for the tenant
 * ({@code BillingEndpointsOffFilter}, before the body is read) and 404 unless {@code TRACED_BILLING_PLAN_CHANGES_ENABLED}.
 * Not transactional: an upgrade calls Kashier. The body names a plan (and, for an upgrade, the amount the owner was
 * shown) — never a price the server would use.
 */
@RestController
@RequestMapping("/api/v1/billing")
public class BillingPlanChangeController {

    public record PlanRequest(String planCode, String interval, Long expectedAmountMinor) {}

    private final BillingPlanChangeService service;
    private final PlanChangeSettings settings;

    public BillingPlanChangeController(BillingPlanChangeService service, PlanChangeSettings settings) {
        this.service = service;
        this.settings = settings;
    }

    @GetMapping("/plan-change")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> status() {
        if (!settings.enabled()) return ResponseEntity.notFound().build();
        return ok(service.status(TenantContext.require()));
    }

    @GetMapping("/plan-change/quote")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> quote(@RequestParam("plan") String plan,
                                                     @RequestParam("interval") String interval) {
        if (!settings.enabled()) return ResponseEntity.notFound().build();
        BillingPlanChangeService.Quote q = service.quote(TenantContext.require(), plan, interval);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", switch (q.kind()) {
            case UPGRADE, INTERVAL_UPGRADE -> "upgrade";
            case SCHEDULED -> "scheduled";
            case CANCEL -> "cancel";
            case NONE -> "none";
        });
        out.put("fromPlanCode", q.from().code());
        out.put("fromInterval", q.from().interval());
        if (q.to() != null) {
            out.put("planCode", q.to().code());
            out.put("interval", q.to().interval());
            out.put("newPriceMinor", q.newPriceMinor());
        }
        out.put("chargeMinor", q.chargeMinor());
        if (q.creditMinor() > 0) out.put("creditMinor", q.creditMinor());
        out.put("free", q.free());
        if (q.daysTotal() > 0) {
            out.put("daysLeft", q.daysLeft());
            out.put("daysTotal", q.daysTotal());
        }
        out.put("effectiveAt", q.effectiveAt().toInstant().toString());
        out.put("periodEnd", q.periodEnd().toInstant().toString());
        if (q.kind() == PlanChangeRules.Kind.INTERVAL_UPGRADE) out.put("newCycle", true);
        // Hosted upgrade (2026-12-11): paid on Kashier's page (no usable saved card) — the screen says so first.
        if (q.hosted()) out.put("hosted", true);
        if (q.kind() == PlanChangeRules.Kind.UPGRADE || q.kind() == PlanChangeRules.Kind.INTERVAL_UPGRADE) {
            out.put("renewsAt", q.renewsAt().toInstant().toString());
        }
        out.put("dryRun", settings.dryRun());
        return ok(out);
    }

    @PostMapping("/upgrade")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> upgrade(@RequestBody PlanRequest body,
                                                       @AuthenticationPrincipal CustomUserDetails principal) {
        if (!settings.enabled()) return ResponseEntity.notFound().build();
        if (body == null || body.expectedAmountMinor() == null) {
            throw new PlanChangeException(PlanChangeException.Code.QUOTE_CHANGED);
        }
        BillingPlanChangeService.UpgradeResult r = service.upgrade(TenantContext.require(), principal.userId(),
                body.planCode(), body.interval(), body.expectedAmountMinor());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", r.status());
        if (r.redirectUrl() != null) out.put("redirectUrl", r.redirectUrl());
        return ok(out);
    }

    @PostMapping("/scheduled-change")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> schedule(@RequestBody PlanRequest body,
                                                        @AuthenticationPrincipal CustomUserDetails principal) {
        if (!settings.enabled()) return ResponseEntity.notFound().build();
        BillingPlanChangeService.ScheduleResult r = service.schedule(TenantContext.require(), principal.userId(),
                body == null ? null : body.planCode(), body == null ? null : body.interval());
        return ok(result(r));
    }

    @DeleteMapping("/scheduled-change")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> undo(@AuthenticationPrincipal CustomUserDetails principal) {
        if (!settings.enabled()) return ResponseEntity.notFound().build();
        return ok(result(service.undo(TenantContext.require(), principal.userId())));
    }

    @PostMapping("/cancel")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<Map<String, Object>> cancel(@AuthenticationPrincipal CustomUserDetails principal) {
        if (!settings.enabled()) return ResponseEntity.notFound().build();
        return ok(result(service.cancel(TenantContext.require(), principal.userId())));
    }

    private static Map<String, Object> result(BillingPlanChangeService.ScheduleResult r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", r.applied() ? "scheduled" : "dry_run");
        if (r.effectiveAt() != null) out.put("effectiveAt", r.effectiveAt().toInstant().toString());
        return out;
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.OK).cacheControl(CacheControl.noStore()).body(body);
    }
}
