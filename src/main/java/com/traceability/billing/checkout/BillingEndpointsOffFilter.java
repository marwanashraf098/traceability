package com.traceability.billing.checkout;

import com.traceability.billing.BillingRollout;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierConfigPostProcessor;
import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Kashier S4 — every {@code /api/v1/billing/**} path except Kashier's webhook answers 404 BEFORE the request body is
 * read unless billing is on for the caller's tenant ({@link BillingRollout#on}, asked in a read transaction under the
 * caller's tenant) and the caller is a Traced bearer-JWT user (never an embedded Shopify principal). A servlet filter
 * after the security chain (the KashierWebhookOffFilter / OpsSecretFilter pattern): unauthenticated requests got their
 * 401 there already. Role (owner) is checked by @PreAuthorize. Beans are looked up lazily so the filter fits every
 * @WebMvcTest slice (missing → off).
 */
@Component
public class BillingEndpointsOffFilter extends OncePerRequestFilter {

    static final String PREFIX = "/api/v1/billing";

    private final boolean canBeOn;
    private final ObjectProvider<BillingRollout> rollout;
    private final ObjectProvider<PlatformTransactionManager> txm;

    public BillingEndpointsOffFilter(Environment env, ObjectProvider<BillingRollout> rollout,
                                     ObjectProvider<PlatformTransactionManager> txm) {
        this.canBeOn = KashierConfigPostProcessor.billingCanBeOn(env);
        this.rollout = rollout;
        this.txm = txm;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.equals(KashierConfig.WEBHOOK_PATH)) return true;
        return !(path.equals(PREFIX) || path.startsWith(PREFIX + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (exemptCaller()) {   // TRACED_BILLING_EXEMPT_TENANTS — before the body is read
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"code\":\"BILLING_EXEMPT\",\"message\":\"Your plan is complimentary — "
                + "no payment needed.\",\"messageAr\":\"باقتك مجانية — لا حاجة إلى الدفع.\"}");
            return;
        }
        if (!on()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"code\":\"NOT_FOUND\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean exemptCaller() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof CustomUserDetails u && u.tenantId() != null
            && BillingRollout.exempt(u.tenantId());
    }

    private boolean on() {
        if (!canBeOn) return false;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof CustomUserDetails u)) return false;
        if (u.shopDomain() != null || u.tenantId() == null) return false;   // bearer JWT users only
        BillingRollout r = rollout.getIfAvailable();
        PlatformTransactionManager m = txm.getIfAvailable();
        if (r == null || m == null) return false;
        TransactionTemplate tx = new TransactionTemplate(m);
        tx.setReadOnly(true);
        return Boolean.TRUE.equals(TenantContext.runAs(u.tenantId(), () -> tx.execute(s -> r.on(u.tenantId()))));
    }
}
