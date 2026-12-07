package com.traceability.admin.billing;

import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Super admin A5a — Subscriptions (READ-ONLY): GET only, signed-in (full) sessions only — nothing here is listed in
 * {@link AdminEndpoints}, so the admin chain's default applies (AdminEndpointCoverageTest discovers both mappings).
 * There is no write: no plan, subscription, charge or card is changed from the panel.
 */
@RestController
public class AdminSubscriptionsController {

    private final SubscriptionsService subscriptions;

    public AdminSubscriptionsController(SubscriptionsService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @GetMapping(AdminEndpoints.BASE + "/subscriptions")
    public Map<String, Object> page(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req) {
        return subscriptions.page(p, AdminAuthController.client(req));
    }

    @GetMapping(AdminEndpoints.BASE + "/merchants/{tenantId}/billing")
    public Map<String, Object> merchantBilling(@AuthenticationPrincipal AdminPrincipal p, @PathVariable UUID tenantId,
                                               HttpServletRequest req) {
        return subscriptions.merchantBilling(p, tenantId, AdminAuthController.client(req));
    }
}
