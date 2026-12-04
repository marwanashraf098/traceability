package com.traceability.admin;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Admin chain only (NOT a bean). Reads the {@code __Host-traced_admin} cookie and, for a live session, puts an
 * {@link AdminPrincipal} with the authority of its stage ({@code ADMIN_STAGE_PASSWORD | _ENROLLING |
 * _SECOND_PASSKEY | _FULL}) into the security context. Nothing else authenticates on the admin chain — no JWT, no
 * Shopify session token, no tenant.
 */
public class AdminSessionFilter extends OncePerRequestFilter {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AdminSessionFilter.class);

    private final AdminSessions sessions;

    public AdminSessionFilter(AdminSessions sessions) {
        this.sessions = sessions;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !AdminEndpoints.isApi(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String token = cookie(req);
        if (token != null) {
            AdminPrincipal p;
            try {
                p = sessions.resolve(token);
            } catch (RuntimeException e) {
                if (!AdminDb.unreachable(e)) throw e;
                // Before ops gave traced_admin LOGIN (or the DB is down): a clean 503, never a 500. Never the token.
                log.warn("admin db unreachable at session lookup: {}", e.getClass().getSimpleName());
                writeUnavailable(res);
                return;
            }
            if (p != null) {
                var auth = new UsernamePasswordAuthenticationToken(p, null,
                        List.of(new SimpleGrantedAuthority(p.stage().authority())));
                SecurityContextHolder.getContext().setAuthentication(auth);
            }
        }
        try {
            chain.doFilter(req, res);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** Same body shape as every AdminException (ApiExceptionHandler): {code, message_en, message_ar}. */
    static void writeUnavailable(HttpServletResponse res) throws IOException {
        res.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        res.setContentType("application/json");
        res.setCharacterEncoding("UTF-8");
        String m = AdminException.UNAVAILABLE;
        res.getWriter().write("{\"code\":\"ADMIN_UNAVAILABLE\",\"message_en\":\"" + m + "\",\"message_ar\":\"" + m + "\"}");
    }

    private static String cookie(HttpServletRequest req) {
        Cookie[] cs = req.getCookies();
        if (cs == null) return null;
        for (Cookie c : cs) if (AdminSessions.COOKIE.equals(c.getName())) return c.getValue();
        return null;
    }
}
