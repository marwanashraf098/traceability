package com.traceability.admin.platform;

import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Super admin A3b — the Health page. Read-only, full sessions only (not listed in {@link AdminEndpoints}); one
 * {@code health_view} audit row per load.
 */
@RestController
@RequestMapping(AdminEndpoints.BASE + "/health")
public class AdminHealthController {

    private final PlatformHealthService health;

    public AdminHealthController(PlatformHealthService health) {
        this.health = health;
    }

    @GetMapping
    public Map<String, Object> page(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req) {
        return health.page(p, AdminAuthController.client(req));
    }
}
