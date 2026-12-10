package com.traceability.billing.freegate;

import com.traceability.identity.CustomUserDetails;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Free plan gate — server-side blocking. While {@link FreeGates#gatedForRequest} holds for the caller's tenant, every
 * {@code /api/v1/**} request of a signed-in Traced user (any role, bearer JWT) and of the embedded Shopify app's
 * principal answers 423 {@code FREE_PLAN_SETUP_REQUIRED} BEFORE the body is read, except the paths in {@link #ALWAYS} and, for
 * the OWNER only, those in {@link #OWNER} (resolving open transfers / ending a running bazar, phone pairing for the
 * picker's "Use my phone"). Requests with no user (webhooks, the phone's own /scan-pair, ops) and background jobs are
 * never touched. A servlet filter after the security chain (BillingEndpointsOffFilter's pattern); beans are looked
 * up lazily so it fits every @WebMvcTest slice (missing → never gated).
 */
@Component
public class FreeGateFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(FreeGateFilter.class);

    public static final String CODE = "FREE_PLAN_SETUP_REQUIRED";
    private static final String API = "/api/v1/";

    /** Every role, any method. */
    static final List<Pattern> ALWAYS = List.of(
        Pattern.compile("^/api/v1/auth(/.*)?$"),
        Pattern.compile("^/api/v1/me(/.*)?$"),
        Pattern.compile("^/api/v1/billing(/.*)?$"),
        Pattern.compile("^/api/v1/free-gate(/.*)?$"));

    /** The embedded Shopify app (a SHOPIFY_EMBEDDED principal) may still reach its landing / connect calls only — every
     *  data read (inventory summary, orders, late-to-pack, exceptions, funnel) answers the same 423. Onboarding is
     *  tenantless and never reaches the gate. */
    static final List<Pattern> EMBEDDED_ALLOWED = List.of(
        Pattern.compile("^/api/v1/embedded/token-exchange$"),
        Pattern.compile("^/api/v1/embedded/setup$"),
        Pattern.compile("^/api/v1/embedded/stores/status$"),
        Pattern.compile("^/api/v1/embedded/onboarding(/.*)?$"));

    private static final String ID = "[^/]+";

    /** The owner only: "METHOD path-regex". */
    static final List<String[]> OWNER = List.of(
        new String[] {"GET", "^/api/v1/transfers(/.*)?$"},
        new String[] {"POST", "^/api/v1/transfers/" + ID + "/(cancel|begin-reconcile|scan-back|classify|close|close-one-way)$"},
        new String[] {"GET", "^/api/v1/bazar-events(/.*)?$"},
        new String[] {"DELETE", "^/api/v1/bazar-events/" + ID + "$"},
        new String[] {"POST", "^/api/v1/bazar-events/" + ID + "/(end|scan-back|mark-lost|close-transfer|bring-back-by-count|bring-home-damaged)$"},
        new String[] {"POST", "^/api/v1/bazar-events/" + ID + "/days/" + ID + "/close$"},
        new String[] {"GET", "^/api/v1/locations$"},
        new String[] {"GET", "^/api/v1/exceptions/count$"},
        new String[] {"*", "^/api/v1/station/pairings(/.*)?$"},
        new String[] {"GET", "^/api/v1/station/relay-stream$"},
        new String[] {"POST", "^/api/v1/station/relay-events/" + ID + "/outcome$"});

    private static final List<Object[]> OWNER_COMPILED = OWNER.stream()
        .map(r -> new Object[] {r[0], Pattern.compile(r[1])}).toList();

    private final ObjectProvider<FreeGates> gates;

    public FreeGateFilter(ObjectProvider<FreeGates> gates) {
        this.gates = gates;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = path(request);
        return !path.startsWith(API) || allowedForAll(path);
    }

    static boolean allowedForAll(String path) {
        for (Pattern p : ALWAYS) if (p.matcher(path).matches()) return true;
        return false;
    }

    static boolean allowedForEmbedded(String path) {
        for (Pattern p : EMBEDDED_ALLOWED) if (p.matcher(path).matches()) return true;
        return false;
    }

    static boolean allowedForOwner(String method, String path) {
        for (Object[] r : OWNER_COMPILED) {
            String m = (String) r[0];
            if ((m.equals("*") || m.equalsIgnoreCase(method)) && ((Pattern) r[1]).matcher(path).matches()) return true;
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof CustomUserDetails u) || u.tenantId() == null) {
            chain.doFilter(request, response);
            return;
        }
        if (u.shopDomain() != null && allowedForEmbedded(path(request))) {
            chain.doFilter(request, response);
            return;
        }
        if ("owner".equals(u.role()) && allowedForOwner(request.getMethod(), path(request))) {
            chain.doFilter(request, response);
            return;
        }
        FreeGates g = gates.getIfAvailable();
        boolean gated;
        try {
            gated = g != null && g.gatedForRequest(u.tenantId());
        } catch (RuntimeException e) {
            // Fail open: a gate we can't read never locks a store out.
            log.warn("free gate check failed tenant={} error={}", u.tenantId(), e.getClass().getSimpleName());
            gated = false;
        }
        if (!gated) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(423);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"code\":\"" + CODE + "\",\"error\":\"" + CODE + "\",\"message\":\"Your store moved to the Free plan. "
            + "Choose what to keep — or subscribe — to continue.\",\"messageAr\":\"انتقل متجرك إلى الباقة المجانية. "
            + "اختر ما تريد الاحتفاظ به أو اشترك للمتابعة.\"}");
    }

    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }
}
