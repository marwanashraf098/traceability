package com.traceability.billing.entitlements;

import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Kashier S6b — every {@code /api/v1/analytics/**} path answers 404 {@code FEATURE_NOT_IN_PLAN} BEFORE the request
 * body is read when the caller's plan has no Analytics (Free / Plus) and limits are enforced ({@link EntitlementGuard#allows}
 * in a read transaction under the caller's tenant; dry run → one WOULD BLOCK line, the request goes on). The frontend's
 * build-time switch (VITE_ANALYTICS_ENABLED) stays the outer one. A servlet filter after the security chain (the
 * BillingEndpointsOffFilter pattern): unauthenticated requests got their 401 already; beans are looked up lazily so the
 * filter fits every @WebMvcTest slice (missing → the request goes on).
 */
@Component
public class AnalyticsPlanFilter extends OncePerRequestFilter {

    static final String PREFIX = "/api/v1/analytics";

    private final ObjectProvider<EntitlementGuard> guard;
    private final ObjectProvider<PlatformTransactionManager> txm;

    public AnalyticsPlanFilter(ObjectProvider<EntitlementGuard> guard, ObjectProvider<PlatformTransactionManager> txm) {
        this.guard = guard;
        this.txm = txm;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !(path.equals(PREFIX) || path.startsWith(PREFIX + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!allowed()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"code\":\"FEATURE_NOT_IN_PLAN\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean allowed() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof CustomUserDetails u) || u.tenantId() == null) return true;
        EntitlementGuard g = guard.getIfAvailable();
        PlatformTransactionManager m = txm.getIfAvailable();
        if (g == null || m == null) return true;
        TransactionTemplate tx = new TransactionTemplate(m);
        tx.setReadOnly(true);
        try {
            return !Boolean.FALSE.equals(TenantContext.runAs(u.tenantId(), () -> tx.execute(
                s -> g.allows(u.tenantId(), Entitlements.FEATURE_ANALYTICS, "analytics"))));
        } catch (RuntimeException e) {
            return true;   // fails open
        }
    }
}
