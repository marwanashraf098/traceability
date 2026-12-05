package com.traceability.admin.records;

import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Super admin A2b — {@code GET /admin-api/records/{type}/{tenantId}/{id}}: one record's detail view (order, piece, AWB,
 * merchant 360). Signed-in (full) sessions only — not listed in {@link AdminEndpoints}, so the admin chain's default
 * applies (AdminEndpointCoverageTest). Read-only; every open writes one {@code view} audit row.
 */
@RestController
@RequestMapping(AdminEndpoints.BASE)
public class AdminRecordsController {

    private final AdminRecordsService records;

    public AdminRecordsController(AdminRecordsService records) {
        this.records = records;
    }

    @GetMapping("/records/{type}/{tenantId}/{id}")
    public Map<String, Object> open(@AuthenticationPrincipal AdminPrincipal p, @PathVariable String type,
                                    @PathVariable UUID tenantId, @PathVariable String id, HttpServletRequest req) {
        return records.open(p, type, tenantId, id, AdminAuthController.client(req));
    }
}
