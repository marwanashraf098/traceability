package com.traceability.billing.testtools;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Billing test tools off ({@link BillingTestToolsSettings#enabled(Environment)} false — the switch off, or
 * KASHIER_MODE=live) → every {@code /api/v1/ops/billing/test/**} path answers 404 BEFORE the request body is read (the
 * KashierWebhookOffFilter pattern: a servlet filter, answers directly, never sendError).
 */
@Component
public class BillingTestToolsOffFilter extends OncePerRequestFilter {

    static final String PREFIX = "/api/v1/ops/billing/test";

    private final boolean on;

    public BillingTestToolsOffFilter(Environment env) {
        this.on = BillingTestToolsSettings.enabled(env);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !(path.equals(PREFIX) || path.startsWith(PREFIX + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!on) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"code\":\"NOT_FOUND\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
