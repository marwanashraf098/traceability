package com.traceability.admin;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A1b — every {@code /admin-api} endpoint needs an admin session, except the listed entry points.
 *
 *   a1 every mapping under /admin-api (found from Spring MVC's handler mappings, not a hand-kept list): with no cookie
 *      → 401 from the CHAIN (empty body — the controller never ran), unless it is in {@link AdminEndpoints#PUBLIC}.
 *   a2 {@link AdminEndpoints#PUBLIC} is exactly {login/password, enroll/start} and each really is reachable without a
 *      session (the controller answers, with a body).
 *   a3 with a half-way (password-stage) session, every endpoint not explicitly listed for an earlier stage → 403 — a
 *      new endpoint is signed-in-only by default.
 *   a4 every listed endpoint exists (no stale entry).
 *   a5 (A2a) search and reveal are discovered and signed-in-only (in no earlier-stage list: a1 / a3 cover them); HEAD of
 *      the shell and an asset answers like GET (200, was 401); the admin host never sends the app's own HSTS (nginx's
 *      admin server block sends the one copy).
 *   a6 (A2b) the record views ({@code GET /records/{type}/{tenantId}/{id}}) are discovered, GET only, and signed-in
 *      only: in no earlier-stage list, no session → the chain's 401, a password-stage session → 403 (a1 / a3 cover the
 *      rest).
 *
 * Revert check (2026-12-03): `.anyRequest().hasAuthority(FULL)` → `.anyRequest().permitAll()` → a1 + a3 red.
 * Revert checks (2026-12-04): the HEAD permitAll removed → a5 red (401); the HSTS disable removed → a5 red.
 * Revert check (2026-12-05): the records path added to AdminEndpoints.PASSWORD_STAGE → a6 red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminEndpointCoverageTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add(AdminSettings.HOST, () -> AdminHttp.HOST);
        r.add(AdminSettings.ORIGIN, () -> AdminHttp.ORIGIN);
        r.add(AdminSettings.RP_ID, () -> AdminHttp.HOST);
        r.add(AdminSettings.PEPPER, () -> AdminHttp.PEPPER);
        r.add(AdminSettings.DB_URL, POSTGRES::getJdbcUrl);
        r.add(AdminSettings.DB_PASSWORD, () -> AdminHttp.DB_PASSWORD);
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    AdminHttp http;

    record Endpoint(HttpMethod method, String pattern) {
        String path() {
            return pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString()).replace("/**", "/x");
        }
    }

    @BeforeAll
    void setUp() {
        jdbc.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
    }

    List<Endpoint> adminEndpoints() {
        List<Endpoint> out = new ArrayList<>();
        for (RequestMappingInfo info : mappings.getHandlerMethods().keySet()) {
            for (String p : info.getPatternValues()) {
                if (!p.equals(AdminEndpoints.BASE) && !p.startsWith(AdminEndpoints.BASE + "/")) continue;
                Set<RequestMethod> ms = info.getMethodsCondition().getMethods();
                if (ms.isEmpty()) ms = Set.of(RequestMethod.GET, RequestMethod.POST);
                for (RequestMethod m : ms) out.add(new Endpoint(HttpMethod.valueOf(m.name()), p));
            }
        }
        assertThat(out).as("admin endpoints found").hasSizeGreaterThan(10);
        return out;
    }

    AdminHttp.Res call(Endpoint e, String cookie) throws Exception {
        var b = MockMvcRequestBuilders.request(e.method(), e.path()).header("Host", AdminHttp.HOST)
                .header("Origin", AdminHttp.ORIGIN).header(AdminHostFilter.CSRF_HEADER, "1")
                .contentType("application/json").content("{}");
        return http.run(b, cookie, "192.0.2." + (int) (Math.random() * 200 + 1));
    }

    @Test
    void a1_everyEndpointNeedsASessionUnlessListed() throws Exception {
        Set<String> anonymous = new TreeSet<>();
        for (Endpoint e : adminEndpoints()) {
            AdminHttp.Res r = call(e, null);
            boolean chain401 = r.status() == 401 && r.raw().isEmpty();
            if (!chain401) anonymous.add(e.method() + " " + e.pattern());
        }
        assertThat(anonymous).as("reachable without an admin session")
                .containsExactlyInAnyOrder("POST " + AdminEndpoints.BASE + "/auth/login/password",
                        "POST " + AdminEndpoints.BASE + "/auth/enroll/start");
    }

    @Test
    void a2_publicListIsExactlyTheEntryPoints() throws Exception {
        assertThat(AdminEndpoints.PUBLIC).containsExactly(AdminEndpoints.BASE + "/auth/login/password",
                AdminEndpoints.BASE + "/auth/enroll/start");
        for (String p : AdminEndpoints.PUBLIC) {
            AdminHttp.Res r = call(new Endpoint(HttpMethod.POST, p), null);
            assertThat(r.raw()).as(p + " answered by its controller").isNotEmpty();
        }
    }

    @Test
    void a3_halfWaySessionReachesOnlyItsStage() throws Exception {
        String email = "coverage-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        http.enroll(email, "192.0.2.250");
        AdminHttp.Res pw = http.post("/admin-api/auth/login/password",
                Map.of("email", email, "password", AdminHttp.PASSWORD), null, "192.0.2.251");
        assertThat(pw.status()).isEqualTo(200);
        String half = pw.cookie();
        Set<String> earlier = new TreeSet<>();
        earlier.addAll(AdminEndpoints.PUBLIC);
        earlier.addAll(AdminEndpoints.ANY_SESSION);
        earlier.addAll(AdminEndpoints.PASSWORD_STAGE);
        earlier.addAll(AdminEndpoints.ENROLLING_STAGE);
        earlier.addAll(AdminEndpoints.REGISTER);
        for (Endpoint e : adminEndpoints()) {
            if (earlier.contains(e.pattern())) continue;
            AdminHttp.Res r = call(e, half);
            assertThat(r.status()).as(e.method() + " " + e.pattern() + " with a password-stage session").isEqualTo(403);
        }
        // Registering needs enrolling / second_passkey / full — not the password stage either.
        for (String p : AdminEndpoints.REGISTER) {
            assertThat(call(new Endpoint(HttpMethod.POST, p), half).status()).as(p).isEqualTo(403);
        }
    }

    @Test
    void a4_everyListedEndpointExists() {
        Set<String> patterns = new TreeSet<>();
        for (Endpoint e : adminEndpoints()) patterns.add(e.pattern());
        List<String> listed = new ArrayList<>();
        listed.addAll(AdminEndpoints.PUBLIC);
        listed.addAll(AdminEndpoints.ANY_SESSION);
        listed.addAll(AdminEndpoints.PASSWORD_STAGE);
        listed.addAll(AdminEndpoints.ENROLLING_STAGE);
        listed.addAll(AdminEndpoints.REGISTER);
        assertThat(patterns).containsAll(listed);
    }

    @Test
    void a5_searchRevealFullOnly_headLikeGet_noAppHsts() throws Exception {
        Set<String> patterns = new TreeSet<>();
        for (Endpoint e : adminEndpoints()) patterns.add(e.method() + " " + e.pattern());
        assertThat(patterns).contains("GET " + AdminEndpoints.BASE + "/search", "POST " + AdminEndpoints.BASE + "/reveal");
        List<String> earlier = new ArrayList<>();
        earlier.addAll(AdminEndpoints.PUBLIC);
        earlier.addAll(AdminEndpoints.ANY_SESSION);
        earlier.addAll(AdminEndpoints.PASSWORD_STAGE);
        earlier.addAll(AdminEndpoints.ENROLLING_STAGE);
        earlier.addAll(AdminEndpoints.REGISTER);
        assertThat(earlier).doesNotContain(AdminEndpoints.BASE + "/search", AdminEndpoints.BASE + "/reveal");

        for (String path : List.of("/admin.html", "/admin-assets/fixture.js")) {
            var get = mvc.perform(MockMvcRequestBuilders.get(path).header("Host", AdminHttp.HOST).secure(true))
                    .andReturn().getResponse();
            var head = mvc.perform(MockMvcRequestBuilders.head(path).header("Host", AdminHttp.HOST).secure(true))
                    .andReturn().getResponse();
            assertThat(get.getStatus()).as("GET " + path).isEqualTo(200);
            assertThat(head.getStatus()).as("HEAD " + path).isEqualTo(200);
            assertThat(get.getHeader("Strict-Transport-Security")).as("app HSTS on GET " + path).isNull();
            assertThat(head.getHeader("Strict-Transport-Security")).as("app HSTS on HEAD " + path).isNull();
        }
        var api = mvc.perform(MockMvcRequestBuilders.get("/admin-api/auth/session").header("Host", AdminHttp.HOST)
                .secure(true)).andReturn().getResponse();
        assertThat(api.getStatus()).isEqualTo(401);
        assertThat(api.getHeader("Strict-Transport-Security")).isNull();
        // HEAD of an API path is not opened by this: still the chain's 401.
        assertThat(mvc.perform(MockMvcRequestBuilders.head("/admin-api/audit/mine").header("Host", AdminHttp.HOST))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void a6_recordViewsFullOnly() throws Exception {
        String records = AdminEndpoints.BASE + "/records/{type}/{tenantId}/{id}";
        Set<String> found = new TreeSet<>();
        for (Endpoint e : adminEndpoints()) {
            if (e.pattern().startsWith(AdminEndpoints.BASE + "/records")) found.add(e.method() + " " + e.pattern());
        }
        assertThat(found).containsExactly("GET " + records);
        List<String> earlier = new ArrayList<>();
        earlier.addAll(AdminEndpoints.PUBLIC);
        earlier.addAll(AdminEndpoints.ANY_SESSION);
        earlier.addAll(AdminEndpoints.PASSWORD_STAGE);
        earlier.addAll(AdminEndpoints.ENROLLING_STAGE);
        earlier.addAll(AdminEndpoints.REGISTER);
        assertThat(earlier).noneMatch(p -> p.startsWith(AdminEndpoints.BASE + "/records"));

        Endpoint e = new Endpoint(HttpMethod.GET, records);
        AdminHttp.Res none = call(e, null);
        assertThat(none.status()).isEqualTo(401);
        assertThat(none.raw()).isEmpty();
        String email = "records-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        http.enroll(email, "192.0.2.240");
        AdminHttp.Res pw = http.post("/admin-api/auth/login/password",
                Map.of("email", email, "password", AdminHttp.PASSWORD), null, "192.0.2.241");
        assertThat(call(e, pw.cookie()).status()).isEqualTo(403);
    }
}
