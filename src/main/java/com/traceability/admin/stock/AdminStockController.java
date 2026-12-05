package com.traceability.admin.stock;

import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminException;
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
 * Super admin A3c — Shopify stock sync, read-only (no retry: A4). Full sessions only (not listed in
 * {@link AdminEndpoints}); one {@code stock_sync_view} audit row per load.
 */
@RestController
@RequestMapping(AdminEndpoints.BASE + "/stock")
public class AdminStockController {

    private final StockSyncService stock;

    public AdminStockController(StockSyncService stock) {
        this.stock = stock;
    }

    @GetMapping
    public Map<String, Object> list(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req) {
        return stock.list(p, AdminAuthController.client(req));
    }

    @GetMapping("/{tenantId}")
    public Map<String, Object> merchant(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req,
                                        @PathVariable String tenantId) {
        UUID id;
        try {
            id = UUID.fromString(tenantId);
        } catch (IllegalArgumentException e) {
            throw AdminException.badRequest("BAD_MERCHANT_ID", "Not a merchant id.");
        }
        return stock.merchant(p, AdminAuthController.client(req), id);
    }
}
