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

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kashier S6b — every {@code /api/v1/analytics/**} path (the Finances section: summary, revenue, order finances, Bosta &
 * payouts, products & SKUs, stock health, delivery, customers, profit, alerts, cash forecast, settings, inventory sync)
 * answers 403 {@code PLAN_FEATURE_LOCKED} BEFORE the request body is read when the caller's plan has no Analytics
 * (Free / Plus) — {@link EntitlementGuard#allows} in a read transaction under the caller's tenant. Since 2026-12-10
 * (live bug: Free stores saw Finances) this follows {@code TRACED_PLAN_FEATURES_ENFORCED} (default on), never the limit
 * switches. Exempt / demo / review, Pro, Max, a trial and a row-less store before its paid start keep access
 * ({@link Entitlements#effective}). The Operations Overview reads none of these paths. The frontend's
 * build-time switch (VITE_ANALYTICS_ENABLED) stays the outer one. A servlet filter after the security chain (the
 * BillingEndpointsOffFilter pattern): unauthenticated requests got their 401 already; beans are looked up lazily so the
 * filter fits every @WebMvcTest slice (missing → the request goes on).
 */
@Component
public class AnalyticsPlanFilter extends OncePerRequestFilter {

    static final String PREFIX = "/api/v1/analytics";
    private static final ObjectMapper JSON = new ObjectMapper();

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
            EntitlementException ex = EntitlementException.featureLocked(Entitlements.FEATURE_ANALYTICS);
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", ex.code().name());
            body.put("message_en", ex.messageEn());
            body.put("message_ar", ex.messageAr());
            body.put("details", ex.details());
            response.getWriter().write(JSON.writeValueAsString(body));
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
