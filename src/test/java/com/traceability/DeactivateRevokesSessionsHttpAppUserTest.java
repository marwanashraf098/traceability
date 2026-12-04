package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.identity.AuthRepository;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S7a (approved 2026-12-03, Q12 — a security fix for EVERY deactivation, not only plan ones):
 * {@code UserService.deactivate} revokes every live refresh token of the user in the same transaction, reason
 * 'user_deactivated', with the whole app running as app_user under RLS.
 *
 * The 401 alone is not proof — AuthService.refresh already refuses an inactive user — so the test asserts the rows.
 * Revert check: the UPDATE of refresh_tokens removed from deactivate → red (rows not revoked; 401 still).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeactivateRevokesSessionsHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
    }

    @LocalServerPort int port;
    @Autowired PasswordEncoder encoder;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;

    JdbcTemplate pg;
    final HttpClient http = HttpClient.newHttpClient();
    final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    HttpResponse<String> send(String path, String bearer, String cookie, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody()
                                   : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if (cookie != null) b.header("Cookie", "traced_refresh=" + cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String cookieOf(HttpResponse<String> r) {
        return r.headers().allValues("set-cookie").stream().filter(c -> c.startsWith("traced_refresh="))
                .map(c -> c.substring("traced_refresh=".length(), c.indexOf(';'))).findFirst().orElse(null);
    }

    @Test
    void deactivatedUser_everySessionRevoked_refreshIs401_otherUsersUntouched() throws Exception {
        HttpResponse<String> s = send("/api/v1/auth/signup", null, null,
                Map.of("tenantName", "Deact probe", "name", "Owner", "email", "deact-owner@test.com",
                       "phone", "01012345678", "password", "password123", "consent", true));
        assertThat(s.statusCode()).as(s.body()).isEqualTo(201);
        String ownerCookie = cookieOf(s);
        String ownerAccess = json.readTree(s.body()).get("accessToken").asText();
        UUID tenant = pg.queryForObject("SELECT tenant_id FROM users WHERE email = 'deact-owner@test.com'", UUID.class);
        UUID manager = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) " +
                  "VALUES (?, ?, 'M', 'deact-mgr@test.com', ?, 'manager', true)",
                  manager, tenant, encoder.encode("password123"));

        // two live sessions (two browsers)
        String c1 = cookieOf(send("/api/v1/auth/login", null, null, Map.of("email", "deact-mgr@test.com", "password", "password123")));
        String c2 = cookieOf(send("/api/v1/auth/login", null, null, Map.of("email", "deact-mgr@test.com", "password", "password123")));
        assertThat(c1).isNotNull();
        assertThat(c2).isNotNull();

        HttpResponse<String> d = send("/api/v1/users/" + manager + "/deactivate", ownerAccess, null, null);
        assertThat(d.statusCode()).as(d.body()).isBetween(200, 204);

        List<Map<String, Object>> rows = pg.queryForList(
                "SELECT revoked_at, revoked_reason FROM refresh_tokens WHERE user_id = ?", manager);
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.get("revoked_at")).as("revoked at deactivation").isNotNull();
            assertThat(r.get("revoked_reason")).isEqualTo("user_deactivated");
        });
        assertThat(send("/api/v1/auth/refresh", null, c1, null).statusCode()).isEqualTo(401);
        assertThat(send("/api/v1/auth/refresh", null, c2, null).statusCode()).isEqualTo(401);

        // the owner's own session is untouched
        assertThat(pg.queryForObject("SELECT revoked_at IS NULL FROM refresh_tokens WHERE token_hash = ?", Boolean.class,
                AuthRepository.sha256(ownerCookie))).isTrue();
        assertThat(send("/api/v1/auth/refresh", null, ownerCookie, null).statusCode()).isEqualTo(200);
    }
}
