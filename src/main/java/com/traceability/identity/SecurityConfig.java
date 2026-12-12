package com.traceability.identity;

import com.traceability.integrations.shopify.ShopifySessionTokenFilter;
import com.traceability.tenancy.TenantContextFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.ArrayList;
import java.util.List;

/**
 * Stateless JWT security.
 *
 * Filter order per request:
 *   JwtAuthenticationFilter   → validates Bearer token, populates SecurityContextHolder
 *   TenantContextFilter        → reads tenant_id from principal, sets TenantContext
 *   (all other Spring Security filters)
 *   (controllers / services / repositories)
 *
 * Role matrix is enforced via @PreAuthorize on individual endpoints.
 * Roles: OWNER > MANAGER > WORKER. Add @PreAuthorize("hasRole('OWNER')") etc.
 * as endpoints are built in subsequent days.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtService jwtService;
    // Resolved at startup from the CORS_ALLOWED_ORIGINS env var.
    // The old corsSource() passed the literal "${CORS_ALLOWED_ORIGINS:}" string directly to
    // setAllowedOriginPatterns() — Spring @Value is not evaluated inside List.of() literals,
    // so the unresolved placeholder was used as a pattern that never matched any origin.
    private final String corsAllowedOrigins;

    public SecurityConfig(JwtService jwtService,
                          @Value("${CORS_ALLOWED_ORIGINS:}") String corsAllowedOrigins) {
        this.jwtService         = jwtService;
        this.corsAllowedOrigins = corsAllowedOrigins;
    }

    @Bean
    public SecurityFilterChain filterChain(
            HttpSecurity http,
            JdbcTemplate jdbc,
            @Value("${shopify.client-secret}") String shopifyClientSecret,
            @Value("${shopify.client-id}")     String shopifyClientId) throws Exception {

        JwtAuthenticationFilter   jwtFilter     = new JwtAuthenticationFilter(jwtService);
        ShopifySessionTokenFilter shopifyFilter =
                new ShopifySessionTokenFilter(shopifyClientSecret, shopifyClientId, jdbc);
        TenantContextFilter       tenantFilter  = new TenantContextFilter();

        http
            .csrf(AbstractHttpConfigurer::disable)
            .cors(c -> c.configurationSource(corsSource()))
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(e -> e
                .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                // Use setStatus (not sendError) to avoid Servlet error-dispatch,
                // which would clear the SecurityContext and return 401 instead of 403.
                // Same root cause as ApiExceptionHandler (see CLAUDE.md).
                .accessDeniedHandler((req, res, denied) ->
                        res.setStatus(HttpServletResponse.SC_FORBIDDEN)))
            .authorizeHttpRequests(auth -> auth
                // Spring Security 6.1+ applies the filter chain to FORWARD and ERROR
                // dispatcher types by default (shouldFilterAllDispatcherTypes = true).
                // Permit them unconditionally so that:
                //   FORWARD — SpaController's "forward:/index.html" is never re-checked
                //   ERROR   — sendError(404) dispatching to /error can't become a 401
                // This is the correct Spring Security 6 fix for the sendError→ERROR→401
                // pattern documented in CLAUDE.md (same class of bug as ResponseStatusException).
                //   ASYNC   — S6: the relay stream (SseEmitter) finishes on an ASYNC dispatch of a
                //             request that was already authorized on its REQUEST dispatch; the
                //             JWT filter doesn't re-run there, so re-checking would deny it.
                .dispatcherTypeMatchers(DispatcherType.FORWARD, DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                // Super admin A1b — the admin surface belongs to AdminSecurityConfig's chain (@Order(1), matched first).
                // Belt and braces: should a request for it ever reach this chain, it is refused, never the SPA.
                .requestMatchers("/admin-api", "/admin-api/**", "/admin-assets", "/admin-assets/**", "/admin.html")
                    .denyAll()
                // Static assets + SPA entry points — always public, no auth.
                // /assets/** covers all Vite-hashed bundles (.js, .css).
                // These have dots in their names so the SPA fallback matcher below
                // (which excludes dotted paths) would NOT permit them — they must be
                // listed here explicitly.
                .requestMatchers(
                    "/", "/index.html", "/embedded.html", "/embedded",
                    "/assets/**", "/favicon.ico"
                ).permitAll()
                // Returns portal page (Step 4e-B) — the customer-facing entry served on
                // returns.tracedtech.com (nginx maps /{slug} → /portal.html). GET only; the page
                // is static and every data call goes through the public /api/v1/portal/**.
                .requestMatchers(HttpMethod.GET, "/portal.html").permitAll()
                // Fixed API + webhook paths that use non-JWT auth or are always public.
                .requestMatchers(
                    "/api/v1/auth/signup",
                    "/api/v1/auth/login",
                    "/api/v1/auth/refresh",
                    "/api/v1/auth/forgot-password",
                    "/api/v1/auth/reset-password",
                    "/api/v1/health",
                    "/actuator/health",
                    "/api/v1/webhooks/bosta",
                    "/webhooks/shopify/**",
                    "/auth/shopify/install",
                    "/auth/shopify/callback",
                    "/auth/magic",
                    // Shopify 2.2.2 — the signed-out half of /connect/shopify#link=…: see the shop of a pending
                    // link and sign up with it (PendingLinkPublicController). The nonce (256 bits, single use,
                    // 30 min) travels in the body; the signed-in preview / confirm stay OWNER-only.
                    "/api/v1/shopify/pending-link/public/**",
                    // Bazar B6b / B10 — a seller invite link: the GET only redirects to the landing page; its check
                    // (reads) and redeem (hatch #6 consume_magic_link) are the two POSTs below.
                    "/auth/seller-invite",
                    "/api/v1/auth/seller-invite/check",
                    "/api/v1/auth/seller-invite/redeem",
                    // FR-DEMO Day 2 — explicit entry (not relying on the SPA fallback below,
                    // which is dotless-path-only and not meant to cover a real data-writing
                    // POST). Rides the same unauthenticated pass-through as /api/v1/auth/login:
                    // JwtAuthenticationFilter/TenantContextFilter are no-ops with no token.
                    "/api/v1/public/demo/start",
                    // Wizard entry — the signup page's public config (BAZAR_SIGNUP_ENABLED only; no DB read, no tenant).
                    "/api/v1/public/signup-config",
                    // Returns portal (Step 4a) — unauthenticated, slug-resolved via hatch #14
                    // (resolve_tenant_by_portal_slug), then TenantContext.runAs + RLS.
                    "/api/v1/portal/**",
                    // S6 phone as scanner — the phone has no login: a one-time pair code, then a
                    // device secret, each resolved via hatch #15 (resolve_scan_pairing), then the
                    // pairing's tenant for that request only + RLS (ScanPairPublicController).
                    "/api/v1/scan-pair/**",
                    // Review mode S5 — ops endpoints carry no JWT: OpsSecretGuard checks the
                    // X-Ops-Secret header (404 when TRACED_OPS_SECRET is unset, 403 when wrong).
                    "/api/v1/ops/**",
                    // Kashier billing S3 — Kashier's server webhook: no JWT / cookie / CSRF; the x-kashier-signature
                    // HMAC is checked before any DB work (KashierWebhookReceiver); 404 while billing is off everywhere
                    // (KashierWebhookOffFilter, before the body is read).
                    com.traceability.billing.kashier.KashierConfig.WEBHOOK_PATH
                ).permitAll()
                // SPA shell fallback: any path without a dot (not a static file) that doesn't
                // start with /api/, /auth/, /webhooks/, or /actuator/ is a client-side route.
                // Spring Security must permit these so SpaController can forward to index.html.
                // Data is NEVER exposed here — protection is at the /api/** level. Adding a new
                // frontend route never requires a SecurityConfig change.
                .requestMatchers(req -> {
                    // getRequestURI() is populated by MockMvc and by real servlet containers.
                    // getServletPath() is NOT set by MockMvc (defaults to ""), so we avoid it.
                    String p = req.getRequestURI();
                    String ctx = req.getContextPath();
                    if (!ctx.isEmpty()) p = p.substring(ctx.length());
                    return !p.startsWith("/api/")
                        && !p.startsWith("/admin-api")
                        && !p.startsWith("/admin-assets")
                        && !p.startsWith("/auth/")
                        && !p.startsWith("/webhooks/")
                        && !p.startsWith("/actuator/")
                        && !p.contains(".");
                }).permitAll()
                .anyRequest().authenticated())
            // Filter order: JWT auth → Shopify session-token auth → tenant GUC setter.
            .addFilterBefore(jwtFilter,     UsernamePasswordAuthenticationFilter.class)
            .addFilterAfter(shopifyFilter,  JwtAuthenticationFilter.class)
            .addFilterAfter(tenantFilter,   ShopifySessionTokenFilter.class);

        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        // argon2id with Spring Security defaults (19 MiB, 2 iterations, 1 thread).
        return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    public CorsConfigurationSource corsSource() {
        // Shopify admin origin patterns — required for the install/embedded-open flow.
        // When the merchant's browser navigates to our app from the Shopify admin
        // (https://admin.shopify.com) or from a store admin (https://{store}.myshopify.com),
        // the browser sends "Origin: <admin-host>" on the form POST.  Spring Security's
        // CorsFilter rejects non-matching origins before the request reaches the controller,
        // returning 403 (which nginx surfaces as 500 after Spring's error dispatch).
        // Both the new admin URL (admin.shopify.com) and the legacy per-store admin URL
        // (*.myshopify.com) must be listed — Shopify uses both depending on store age.
        List<String> patterns = new ArrayList<>(List.of(
            "http://localhost:[*]",           // dev — Vite dev server
            "https://admin.shopify.com",      // Shopify admin (new unified URL)
            "https://*.myshopify.com"         // per-store admin (legacy + dev stores)
        ));
        // Optional: additional origin from env (e.g. a custom domain fronting the SPA).
        if (!corsAllowedOrigins.isBlank()) {
            patterns.add(corsAllowedOrigins);
        }

        CorsConfiguration cfg = new CorsConfiguration();
        cfg.setAllowedOriginPatterns(patterns);
        cfg.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        cfg.setAllowedHeaders(List.of("*"));
        cfg.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource src = new UrlBasedCorsConfigurationSource();
        src.registerCorsConfiguration("/**", cfg);
        return src;
    }
}
