package com.traceability.admin;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * First filter of the admin chain (NOT a bean — a bean Filter would be registered for every path).
 * <ol>
 *   <li>Panel off (ADMIN_* not set) → 404.</li>
 *   <li>Host header ≠ ADMIN_HOST → 404 (the admin surface does not exist on app / returns / any other host).</li>
 *   <li>A write (anything but GET / HEAD) needs {@code Origin} = ADMIN_WEBAUTHN_ORIGIN (https://ADMIN_HOST in
 *       production) AND {@code X-Admin-CSRF: 1} → else 403. SameSite=Strict already keeps the cookie off cross-site
 *       requests; this is the second layer.</li>
 * </ol>
 * Every admin response is {@code Cache-Control: no-store} except hashed assets (the asset handler sets its own).
 */
public class AdminHostFilter extends OncePerRequestFilter {

    public static final String CSRF_HEADER = "X-Admin-CSRF";
    private static final Set<String> SAFE = Set.of("GET", "HEAD");

    private final AdminSettings settings;

    public AdminHostFilter(AdminSettings settings) {
        this.settings = settings;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (!settings.enabled() || !settings.isAdminHost(req.getHeader("Host"))) {
            res.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (!SAFE.contains(req.getMethod())) {
            String origin = req.getHeader("Origin");
            if (origin == null || !origin.equals(settings.origin()) || !"1".equals(req.getHeader(CSRF_HEADER))) {
                res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
        }
        if (AdminEndpoints.isApi(req.getRequestURI())) {
            res.setHeader("Cache-Control", "no-store");
        }
        chain.doFilter(req, res);
    }
}
