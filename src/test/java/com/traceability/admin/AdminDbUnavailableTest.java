package com.traceability.admin;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A1b review item 1 — startup safety. The state right after the deploy: V267 created {@code traced_admin}
 * NOLOGIN and ops hasn't run the role script yet, so the admin pool can't log in.
 *   u0 the whole app context starts; the admin pool has opened nothing; the app's own pool works.
 *   u1 the login endpoint answers a clean 503 ADMIN_UNAVAILABLE (not 500), within the pool's connection timeout.
 *   u2 a request carrying an admin session cookie (the session filter's DB lookup) → the same 503.
 *   u3 no cookie on a session-only endpoint → 401 (no DB touched); merchant API unaffected (401 without a JWT).
 *   u4 ops gives the role LOGIN → the same login request is answered normally (401 SIGN_IN_FAILED for an unknown
 *      email) without a restart.
 * {@link AdminDbUnreachableTest} covers the database itself being unreachable.
 *
 * Revert checks (2026-12-04), each red then restored: an eager getConnection() in AdminDb's constructor → u0 red;
 * AdminUnavailableAdvice deleted → u1 red (500); the session filter's catch removed → u2 red. (Removing
 * setInitializationFailTimeout(-1) alone stays green — the advice also maps Hikari's PoolInitializationException.)
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AdminDbUnavailableTest {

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
    @Autowired AdminDb adminDb;

    AdminHttp http;

    @BeforeAll
    void setUp() {
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
    }

    private AdminHttp.Res login() throws Exception {
        return http.post("/admin-api/auth/login/password",
                Map.of("email", "nobody@founders.test", "password", AdminHttp.PASSWORD), null, "198.51.100.7");
    }

    @Test
    @Order(0)
    void u0_appStarts_adminPoolOpenedNothing() {
        assertThat(jdbc.queryForObject("SELECT rolcanlogin FROM pg_roles WHERE rolname = 'traced_admin'",
                Boolean.class)).as("V267 leaves the role NOLOGIN").isFalse();
        assertThat(adminDb.available()).as("admin panel configured").isTrue();
        assertThat(adminDb.poolStarted()).as("no admin connection at startup").isFalse();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
    }

    @Test
    @Order(1)
    void u1_login_cleanServiceUnavailable() throws Exception {
        long t0 = System.nanoTime();
        AdminHttp.Res r = login();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(r.status()).as(r.raw()).isEqualTo(503);
        assertThat(r.body().get("code").asText()).isEqualTo("ADMIN_UNAVAILABLE");
        assertThat(r.raw()).doesNotContain("traced_admin").doesNotContain("password");
        assertThat(ms).as("bounded by the pool's connection timeout").isLessThan(10_000);
        // A second try (pool now created) is the same clean 503.
        assertThat(login().status()).isEqualTo(503);
    }

    @Test
    @Order(2)
    void u2_sessionCookieLookup_cleanServiceUnavailable() throws Exception {
        AdminHttp.Res r = http.get("/admin-api/auth/session", AdminTokens.newToken(), null);
        assertThat(r.status()).as(r.raw()).isEqualTo(503);
        assertThat(r.body().get("code").asText()).isEqualTo("ADMIN_UNAVAILABLE");
    }

    @Test
    @Order(3)
    void u3_noCookie401_merchantApiUnaffected() throws Exception {
        assertThat(http.get("/admin-api/auth/session", null, null).status()).isEqualTo(401);
        int merchant = mvc.perform(MockMvcRequestBuilders.get("/api/v1/me")).andReturn().getResponse().getStatus();
        assertThat(merchant).isEqualTo(401);
    }

    @Test
    @Order(4)
    void u4_afterOpsGivesLogin_answersNormallyWithoutRestart() throws Exception {
        jdbc.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        AdminHttp.Res r = null;
        for (int i = 0; i < 20; i++) {
            r = login();
            if (r.status() != 503) break;
            Thread.sleep(250); // Hikari re-tries the connection in the background
        }
        assertThat(r.status()).as(r.raw()).isEqualTo(401);
        assertThat(r.body().get("code").asText()).isEqualTo("SIGN_IN_FAILED");
    }
}
