package com.traceability.admin;

import com.traceability.admin.AdminPrincipal.Stage;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.context.SecurityContextHolderFilter;

/**
 * Super admin A1b — the admin panel's OWN security chain, ordered before the merchant chain
 * ({@code SecurityConfig}, which keeps its default order). It owns {@code /admin-api/**}, {@code /admin-assets/**} and
 * {@code /admin.html}: those paths never reach the merchant chain, its JWT / Shopify / tenant filters, or the SPA
 * fallback. Stateless (the session is our own row, not an HttpSession); no CSRF token (AdminHostFilter checks Origin
 * + X-Admin-CSRF on writes instead); no CORS (same origin only).
 *
 * <p>Filters: {@link AdminHostFilter} (panel on? Host = ADMIN_HOST? write → Origin + header) → {@link AdminSessionFilter}
 * (cookie → stage authority). Stage rules: {@link AdminEndpoints}.
 */
@Configuration
public class AdminSecurityConfig {

    @Bean
    @Order(1)
    public SecurityFilterChain adminFilterChain(HttpSecurity http, AdminSettings settings, AdminSessions sessions)
            throws Exception {
        String full = Stage.FULL.authority();
        http
            .securityMatcher(new OrRequestMatcher(ant(null, "/admin-api"), ant(null, "/admin-api/**"), ant(null, "/admin-assets/**"),
                    ant(null, "/admin.html")))
            .csrf(AbstractHttpConfigurer::disable)
            .cors(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // A2a follow-up (a): HSTS comes from nginx's admin server block only (like every other host — it also
            // covers nginx's own answers: 404s, robots.txt, 429s). Spring's copy made the header appear twice.
            .headers(h -> h.httpStrictTransportSecurity(hsts -> hsts.disable()))
            .exceptionHandling(e -> e
                .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                .accessDeniedHandler((req, res, denied) -> res.setStatus(HttpServletResponse.SC_FORBIDDEN)))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(ant(HttpMethod.GET, "/admin.html"), ant(HttpMethod.GET, "/admin-assets/**")).permitAll()
                // A2a follow-up (b): HEAD of the same public paths (nginx rewrites every page path to /admin.html) —
                // was 401 while GET was 200. Spring MVC answers HEAD from the GET handlers.
                .requestMatchers(ant(HttpMethod.HEAD, "/admin.html"), ant(HttpMethod.HEAD, "/admin-assets/**")).permitAll()
                .requestMatchers(ants(HttpMethod.POST, AdminEndpoints.PUBLIC)).permitAll()
                .requestMatchers(ants(null, AdminEndpoints.ANY_SESSION)).hasAnyAuthority(
                        Stage.PASSWORD.authority(), Stage.ENROLLING.authority(), Stage.SECOND_PASSKEY.authority(), full)
                .requestMatchers(ants(null, AdminEndpoints.PASSWORD_STAGE))
                        .hasAuthority(Stage.PASSWORD.authority())
                .requestMatchers(ants(null, AdminEndpoints.ENROLLING_STAGE))
                        .hasAuthority(Stage.ENROLLING.authority())
                .requestMatchers(ants(null, AdminEndpoints.REGISTER)).hasAnyAuthority(
                        Stage.ENROLLING.authority(), Stage.SECOND_PASSKEY.authority(), full)
                .anyRequest().hasAuthority(full))
            .addFilterBefore(new AdminHostFilter(settings), SecurityContextHolderFilter.class)
            .addFilterBefore(new AdminSessionFilter(sessions), AnonymousAuthenticationFilter.class);
        return http.build();
    }

    // Explicit ant matchers: the String overloads need Spring MVC's HandlerMappingIntrospector, which a
    // non-web context (SpringBootTest webEnvironment NONE) doesn't have.
    private static RequestMatcher ant(HttpMethod method, String pattern) {
        return method == null ? AntPathRequestMatcher.antMatcher(pattern) : AntPathRequestMatcher.antMatcher(method, pattern);
    }

    private static RequestMatcher[] ants(HttpMethod method, java.util.List<String> patterns) {
        return patterns.stream().map(p -> ant(method, p)).toArray(RequestMatcher[]::new);
    }
}
