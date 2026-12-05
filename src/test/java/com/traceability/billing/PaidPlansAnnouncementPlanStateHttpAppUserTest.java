package com.traceability.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 2026-12-05 E2E: tenants that already pay saw "Paid plans start for your account on … no card needed" (C: active Plus;
 * A: active, then past_due). The announcement is now only for a tenant with no plan: a billing_subscriptions row in
 * state active / past_due / free hides it — the bar, the popup and the dismiss endpoint (404). Whole app as app_user.
 *
 *   s1  active / past_due / free → key absent for owner, manager and worker; POST → 404
 *   s2  no row → unchanged (positive control); trialing → unchanged here (/me's trial bar handles it)
 *
 * Revert check: drop the hasPlan check in PaidPlansAnnouncement.activeDate → s1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PaidPlansAnnouncementPlanStateHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static final String CONTACT = "support@example.test";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.billing.announcement-enabled", () -> "true");
        r.add("traced.support-contact", () -> CONTACT);
    }

    @LocalServerPort int port;
    @Autowired JwtService jwt;
    @Autowired PaidPlansAnnouncement announcement;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @MockBean  ShopifyGateway shopify;
    @MockBean  BostaGateway   bosta;
    @MockBean  JobScheduler   jobScheduler;

    final ObjectMapper mapper = new ObjectMapper();
    final HttpClient   http   = HttpClient.newHttpClient();
    JdbcTemplate owner;

    record Tenant(UUID id, UUID owner, UUID owner2, UUID manager, UUID worker) {}

    @BeforeAll
    void setUp() {
        owner = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @AfterEach
    void resetClock() {
        announcement.setClock(Clock.systemUTC());
    }

    /** "Now" = that Cairo date at 12:00 Cairo (10:00 UTC), on a UTC clock — the service must convert. */
    void today(String isoDate) {
        announcement.setClock(Clock.fixed(Instant.parse(isoDate + "T10:00:00Z"), ZoneOffset.UTC));
    }

    void subscription(UUID tenant, String state) {
        boolean paid = "active".equals(state) || "past_due".equals(state);
        owner.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
            + "current_period_start, current_period_end, anchor_at, past_due_since, trial_ends_at) "
            + "VALUES (?, ?, ?, 'month', 1, ?, ?, ?, ?, ?, ?)",
            tenant, state, "free".equals(state) ? "free" : "trialing".equals(state) ? "max" : "plus",
            paid ? "test" : null,
            paid ? java.sql.Timestamp.from(Instant.parse("2026-11-20T10:00:00Z")) : null,
            paid ? java.sql.Timestamp.from(Instant.parse("2026-12-20T10:00:00Z")) : null,
            paid ? java.sql.Timestamp.from(Instant.parse("2026-11-20T10:00:00Z")) : null,
            "past_due".equals(state) ? java.sql.Timestamp.from(Instant.parse("2026-12-01T10:00:00Z")) : null,
            "trialing".equals(state) ? java.sql.Timestamp.from(Instant.parse("2026-12-10T22:00:00Z")) : null);
    }

    @Test @Order(1)
    void s1_activePastDueFree_noAnnouncement_anyRole_dismiss404() throws Exception {
        for (String state : List.of("active", "past_due", "free")) {
            Tenant t = tenant("s1" + state, "2026-10-01T10:00:00Z");
            subscription(t.id(), state);
            today("2026-12-05");
            for (String[] who : new String[][] {{t.owner().toString(), "owner"}, {t.manager().toString(), "manager"},
                    {t.worker().toString(), "worker"}}) {
                String tok = token(t.id(), UUID.fromString(who[0]), who[1]);
                assertThat(me(tok)).as(state + " " + who[1]).doesNotContainKey(PaidPlansAnnouncement.ME_KEY);
                assertThat(post(tok, Map.of("action", "bar_dismissed")).statusCode()).as(state).isEqualTo(404);
            }
            assertThat(rows(t)).isZero();
        }
    }

    @Test @Order(2)
    void s2_noRow_unchanged_trialing_unchanged() throws Exception {
        Tenant none = tenant("s2none", "2026-10-01T10:00:00Z");
        today("2026-12-05");
        assertThat(ann(token(none.id(), none.owner(), "owner"))).containsEntry("paidStartDate", "2026-12-10")
            .containsEntry("showBar", true);

        Tenant trial = tenant("s2trial", "2026-10-01T10:00:00Z");
        subscription(trial.id(), "trialing");
        // The announcement service itself still answers for a trialing tenant (S8's /me rule decides what shows).
        assertThat(owner.queryForObject("SELECT count(*) FROM billing_subscriptions WHERE tenant_id = ?", Integer.class,
            trial.id())).isEqualTo(1);
        // runAs OUTSIDE the transaction: the tenant GUC is set when the transaction starts.
        Map<String, Object> direct = com.traceability.tenancy.TenantContext.runAs(trial.id(), () ->
            new org.springframework.transaction.support.TransactionTemplate(txm).execute(s ->
                announcement.forMe(trial.id(), trial.owner(), "owner")));
        assertThat(direct).isNotNull().containsEntry("paidStartDate", "2026-12-10");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private int count(Connection c, UUID tenant) throws SQLException {
        String sql = "SELECT count(*) FROM paid_plans_announcement_state" + (tenant == null ? "" : " WHERE tenant_id = ?");
        try (var ps = c.prepareStatement(sql)) {
            if (tenant != null) ps.setObject(1, tenant);
            try (var rs = ps.executeQuery()) { rs.next(); return rs.getInt(1); }
        }
    }

    private int rows(Tenant t) {
        return owner.queryForObject("SELECT count(*) FROM paid_plans_announcement_state WHERE tenant_id = ?",
            Integer.class, t.id());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> me(String token) throws Exception {
        HttpResponse<String> r = send("GET", "/api/v1/me", token, null);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return mapper.readValue(r.body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> ann(String token) throws Exception {
        Object v = me(token).get(PaidPlansAnnouncement.ME_KEY);
        assertThat(v).as("paidPlansAnnouncement present").isNotNull();
        return (Map<String, Object>) v;
    }

    private HttpResponse<String> post(String token, Map<String, Object> body) throws Exception {
        return send("POST", "/api/v1/me/paid-plans-announcement", token, body);
    }

    private HttpResponse<String> send(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String token(UUID tenant, UUID user, String role) {
        return jwt.issueAccessToken(user, tenant, role);
    }

    private Tenant tenant(String tag, String createdAt) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, ?::timestamptz)", id, "Paid " + tag, createdAt);
        owner.update("INSERT INTO locations (tenant_id, name, type, is_default, is_fulfillment) " +
                     "VALUES (?, 'Main Warehouse', 'warehouse', true, true)", id);
        return new Tenant(id, user(id, "owner", tag), user(id, "owner", tag + "b"), user(id, "manager", tag),
            user(id, "worker", tag));
    }

    private UUID user(UUID tenant, String role, String tag) {
        UUID u = UUID.randomUUID();
        owner.update("INSERT INTO users (id, tenant_id, name, email, password_hash, pin_code, role, active) " +
                     "VALUES (?, ?, ?, ?, ?, ?, ?::user_role, true)",
            u, tenant, role + " " + tag, role + "-" + tag + "-" + u + "@test.local",
            "worker".equals(role) ? null : "h", "worker".equals(role) ? "p" : null, role);
        return u;
    }
}
