package com.traceability.billing.webhook;

import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierConfigPostProcessor;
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
 * Kashier S3 — billing off everywhere ({@code traced.billing.enabled} false AND no {@code traced.billing.tenants})
 * → the webhook path answers 404 BEFORE the request body is read (the OpsSecretFilter pattern: a servlet filter,
 * after the security chain, before the DispatcherServlet; answers directly, never sendError). Depends on the
 * Environment only, not on a bean, so it fits every @WebMvcTest slice.
 */
@Component
public class KashierWebhookOffFilter extends OncePerRequestFilter {

    private final boolean on;

    public KashierWebhookOffFilter(Environment env) {
        this.on = KashierConfigPostProcessor.billingCanBeOn(env);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.equals(KashierConfig.WEBHOOK_PATH);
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
