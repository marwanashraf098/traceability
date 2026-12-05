package com.traceability.admin.merchants;

import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Super admin A3a — the Merchants page. Signed-in (full) sessions only: nothing here is listed in
 * {@link AdminEndpoints}, so the admin chain's default applies (AdminEndpointCoverageTest discovers every mapping).
 * Writes (flags, reveal) go through AdminHostFilter's Origin + X-Admin-CSRF check like every admin write. Reads never
 * write to a tenant table; the flags live in the admin-owned admin_tenant_flags.
 */
@RestController
@RequestMapping(AdminEndpoints.BASE + "/merchants")
public class AdminMerchantsController {

    private final MerchantsService merchants;

    public AdminMerchantsController(MerchantsService merchants) {
        this.merchants = merchants;
    }

    @GetMapping
    public Map<String, Object> list(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req) {
        return merchants.merchants(p, AdminAuthController.client(req));
    }

    @GetMapping("/signups")
    public Map<String, Object> signups(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req) {
        return merchants.signups(p, AdminAuthController.client(req));
    }

    @GetMapping("/demo-leads")
    public Map<String, Object> demoLeads(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req) {
        return merchants.demoLeads(p, AdminAuthController.client(req));
    }

    public record RevealBody(String field) {}

    @PostMapping("/demo-leads/{id}/reveal")
    public Map<String, Object> revealDemoLead(@AuthenticationPrincipal AdminPrincipal p, @PathVariable UUID id,
                                              @RequestBody(required = false) RevealBody body, HttpServletRequest req) {
        return merchants.revealDemoLead(p, id, body == null ? null : body.field(), AdminAuthController.client(req));
    }

    @GetMapping("/{tenantId}/flags")
    public Map<String, Object> flags(@PathVariable UUID tenantId) {
        return merchants.flagsOf(tenantId);
    }

    public record FlagsBody(Boolean isTest, Boolean ignoreInHealth, String note) {}

    @PutMapping("/{tenantId}/flags")
    public Map<String, Object> updateFlags(@AuthenticationPrincipal AdminPrincipal p, @PathVariable UUID tenantId,
                                           @RequestBody(required = false) FlagsBody body, HttpServletRequest req) {
        if (body == null || (body.isTest() == null && body.ignoreInHealth() == null && body.note() == null)) {
            throw AdminException.badRequest("NOTHING_TO_CHANGE", "Nothing to change.");
        }
        return merchants.updateFlags(p, tenantId,
                new AdminTenantFlags.Change(body.isTest(), body.ignoreInHealth(), body.note()),
                AdminAuthController.client(req));
    }
}
