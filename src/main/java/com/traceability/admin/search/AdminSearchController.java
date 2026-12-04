package com.traceability.admin.search;

import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Super admin A2a — {@code GET /admin-api/search?q=} and {@code POST /admin-api/reveal}. Signed-in (full) sessions
 * only: neither is listed in {@link AdminEndpoints}, so the admin chain's default applies (AdminEndpointCoverageTest).
 * Read-only: nothing here writes to a tenant table.
 */
@RestController
@RequestMapping(AdminEndpoints.BASE)
public class AdminSearchController {

    private final AdminSearchService search;

    public AdminSearchController(AdminSearchService search) {
        this.search = search;
    }

    @GetMapping("/search")
    public Map<String, Object> search(@AuthenticationPrincipal AdminPrincipal p, @RequestParam(required = false) String q,
                                      HttpServletRequest req) {
        return search.search(p, q, AdminAuthController.client(req));
    }

    @PostMapping("/reveal")
    public Map<String, Object> reveal(@AuthenticationPrincipal AdminPrincipal p,
                                      @RequestBody AdminSearchService.RevealBody body, HttpServletRequest req) {
        return search.reveal(p, body, AdminAuthController.client(req));
    }
}
