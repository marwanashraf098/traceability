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
 * Paid plans announcement (V262) — GET /me's {@code paidPlansAnnouncement} and POST /me/paid-plans-announcement, the
 * WHOLE app as app_user (RLS on, like production), real HTTP through the JWT filter.
 *
 *   p1  owner: bar + popup + support contact; manager: popup; worker: bar only, no popup, popup_seen → 403
 *   p2  popup once per USER: recorded → gone on a new token (another session / device) for that user; still shown to
 *       the tenant's other owner / manager
 *   p3  excluded tenants: demo (is_demo), simulated-courier review → key absent, POST → 404
 *   p4  the date: signup 1 Dec → 2026-12-15; shown through 14 Dec (Cairo), absent from 15 Dec (the paid start day —
 *       PaidStartDay's, 2026-12-09); POST → 404 from it
 *   p5  bar dismiss per user + the two return days (3 days before, the day before); another user's bar unaffected
 *   p6  bad bodies → 400, nothing written
 *   p7  flag off (a bean built with enabled=false) → nothing; the shipped default is off
 *   i1  app_user isolation on paid_plans_announcement_state: own row visible (positive control), the other tenant's
 *       invisible, no GUC → nothing, cross-tenant insert refused, no DELETE
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PaidPlansAnnouncementHttpAppUserTest {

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

    // ── p1 roles ─────────────────────────────────────────────────────────────

    @Test @Order(1)
    void p1_roles() throws Exception {
        Tenant t = tenant("p1", "2026-10-01T10:00:00Z");
        today("2026-12-02");

        Map<String, Object> o = ann(token(t.id(), t.owner(), "owner"));
        assertThat(o).containsEntry("paidStartDate", "2026-12-10").containsEntry("showBar", true)
            .containsEntry("showPopup", true).containsEntry("supportContact", CONTACT);

        Map<String, Object> m = ann(token(t.id(), t.manager(), "manager"));
        assertThat(m).containsEntry("showBar", true).containsEntry("showPopup", true);

        String w = token(t.id(), t.worker(), "worker");
        Map<String, Object> wk = ann(w);
        assertThat(wk).containsEntry("paidStartDate", "2026-12-10").containsEntry("showBar", true)
            .containsEntry("showPopup", false).doesNotContainKey("supportContact");
        assertThat(post(w, Map.of("action", "popup_seen")).statusCode()).isEqualTo(403);
        assertThat(rows(t)).isZero();
        // a worker may dismiss the bar
        assertThat(post(w, Map.of("action", "bar_dismissed")).statusCode()).isEqualTo(200);
        assertThat(ann(w)).containsEntry("showBar", false).containsEntry("showPopup", false);
    }

    // ── p2 popup once per user ───────────────────────────────────────────────

    @Test @Order(2)
    void p2_popupOncePerUser_acrossSessions() throws Exception {
        Tenant t = tenant("p2", "2026-10-01T10:00:00Z");
        today("2026-12-03");
        String session1 = token(t.id(), t.manager(), "manager");
        HttpResponse<String> r = post(session1, Map.of("action", "popup_seen"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(mapper.readValue(r.body(), Map.class)).containsEntry("showPopup", false);

        today("2026-12-05");
        String session2 = token(t.id(), t.manager(), "manager");          // another device, days later (nothing client-side)
        assertThat(ann(session2)).containsEntry("showPopup", false).doesNotContainKey("supportContact")
            .containsEntry("showBar", true);                               // the bar is separate
        // the tenant's other owner / manager still get it
        assertThat(ann(token(t.id(), t.owner(), "owner"))).containsEntry("showPopup", true);
        assertThat(ann(token(t.id(), t.owner2(), "owner"))).containsEntry("showPopup", true);
        // a repeat is harmless
        assertThat(post(session2, Map.of("action", "popup_seen")).statusCode()).isEqualTo(200);
        assertThat(rows(t)).isEqualTo(1);
    }

    // ── p3 excluded tenants ──────────────────────────────────────────────────

    @Test @Order(3)
    void p3_excludedTenants() throws Exception {
        today("2026-12-02");
        Tenant demo = tenant("p3d", "2026-10-01T10:00:00Z");
        owner.update("UPDATE tenants SET is_demo = true WHERE id = ?", demo.id());
        Tenant review = tenant("p3r", "2026-10-01T10:00:00Z");
        owner.update("INSERT INTO tenant_courier_simulation (tenant_id, note) VALUES (?, 'review')", review.id());
        Tenant real = tenant("p3", "2026-10-01T10:00:00Z");                // positive control

        for (Tenant t : List.of(demo, review)) {
            for (String[] u : new String[][]{{t.owner().toString(), "owner"}, {t.worker().toString(), "worker"}}) {
                String tok = token(t.id(), UUID.fromString(u[0]), u[1]);
                assertThat(me(tok)).doesNotContainKey(PaidPlansAnnouncement.ME_KEY);
                assertThat(post(tok, Map.of("action", "bar_dismissed")).statusCode()).isEqualTo(404);
            }
            assertThat(rows(t)).isZero();
        }
        assertThat(me(token(real.id(), real.owner(), "owner"))).containsKey(PaidPlansAnnouncement.ME_KEY);
    }

    // ── p4 the date ──────────────────────────────────────────────────────────

    @Test @Order(4)
    void p4_dateLaterThanLaunch_andGoneAfterIt() throws Exception {
        Tenant t = tenant("p4", "2026-11-30T22:10:00Z");                  // 1 Dec 00:10 Cairo (30 Nov in UTC)
        String tok = token(t.id(), t.owner(), "owner");
        today("2026-12-10");
        assertThat(ann(tok)).containsEntry("paidStartDate", "2026-12-15").containsEntry("showBar", true);
        today("2026-12-14");
        assertThat(ann(tok)).containsEntry("paidStartDate", "2026-12-15").containsEntry("showPopup", true);
        today("2026-12-15");
        assertThat(me(tok)).doesNotContainKey(PaidPlansAnnouncement.ME_KEY);
        assertThat(post(tok, Map.of("action", "popup_seen")).statusCode()).isEqualTo(404);

        // a launch-day tenant on 10 Dec (the paid start day itself): gone
        Tenant early = tenant("p4e", "2026-10-01T10:00:00Z");
        today("2026-12-10");
        assertThat(me(token(early.id(), early.owner(), "owner"))).doesNotContainKey(PaidPlansAnnouncement.ME_KEY);
    }

    // ── p5 bar dismiss + return days ─────────────────────────────────────────

    @Test @Order(5)
    void p5_barDismiss_comesBack3DaysBefore_andTheDayBefore() throws Exception {
        Tenant t = tenant("p5", "2026-10-01T10:00:00Z");                  // date 10 Dec
        String w = token(t.id(), t.worker(), "worker");
        String o = token(t.id(), t.owner(), "owner");

        today("2026-12-02");
        assertThat(post(w, Map.of("action", "bar_dismissed")).statusCode()).isEqualTo(200);
        assertThat(ann(w)).containsEntry("showBar", false);
        assertThat(ann(o)).containsEntry("showBar", true);                // per user
        today("2026-12-06");
        assertThat(ann(w)).containsEntry("showBar", false);
        today("2026-12-07");
        assertThat(ann(w)).containsEntry("showBar", true);                 // 3 days before
        post(w, Map.of("action", "bar_dismissed"));
        assertThat(ann(w)).containsEntry("showBar", false);
        today("2026-12-08");
        assertThat(ann(w)).containsEntry("showBar", false);
        today("2026-12-09");
        assertThat(ann(w)).containsEntry("showBar", true);                 // the day before
        post(w, Map.of("action", "bar_dismissed"));
        assertThat(ann(w)).containsEntry("showBar", false);
        today("2026-12-10");                                               // the paid start day: no key at all
        assertThat(me(w)).doesNotContainKey(PaidPlansAnnouncement.ME_KEY);
    }

    // ── p6 bad bodies ────────────────────────────────────────────────────────

    @Test @Order(6)
    void p6_badBodies() throws Exception {
        Tenant t = tenant("p6", "2026-10-01T10:00:00Z");
        today("2026-12-02");
        String o = token(t.id(), t.owner(), "owner");
        assertThat(post(o, Map.of()).statusCode()).isEqualTo(400);
        assertThat(post(o, Map.of("action", "checkout")).statusCode()).isEqualTo(400);
        assertThat(post(o, Map.of("action", "popup_seen", "userId", UUID.randomUUID().toString())).statusCode()).isEqualTo(400);
        assertThat(rows(t)).isZero();
    }

    // ── p7 flag off ──────────────────────────────────────────────────────────

    @Test @Order(7)
    void p7_flagOff_nothing_andTheDefaultIsOff() throws Exception {
        Tenant t = tenant("p7", "2026-10-01T10:00:00Z");
        PaidPlansAnnouncement off = new PaidPlansAnnouncement(owner,
            Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC), false, CONTACT);
        assertThat(off.forMe(t.id(), t.owner(), "owner")).isNull();
        PaidPlansAnnouncement on = new PaidPlansAnnouncement(owner,
            Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC), true, "");
        assertThat(on.forMe(t.id(), t.owner(), "owner")).isNotNull().doesNotContainKey("supportContact");

        String yml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(yml).contains("announcement-enabled: ${TRACED_BILLING_ANNOUNCEMENT_ENABLED:false}");
        assertThat(PaidPlansAnnouncement.class.getConstructors()[0].getParameters()[2]
            .getAnnotation(org.springframework.beans.factory.annotation.Value.class).value())
            .isEqualTo("${traced.billing.announcement-enabled:false}");
    }

    // ── i1 isolation ─────────────────────────────────────────────────────────

    @Test @Order(8)
    void i1_appUserIsolation() throws Exception {
        Tenant a = tenant("i1a", "2026-10-01T10:00:00Z");
        Tenant b = tenant("i1b", "2026-10-01T10:00:00Z");
        today("2026-12-02");
        post(token(a.id(), a.owner(), "owner"), Map.of("action", "popup_seen"));
        post(token(b.id(), b.owner(), "owner"), Map.of("action", "popup_seen"));

        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "testpw")) {
            c.setAutoCommit(false);
            assertThat(count(c, null)).as("no GUC → nothing").isZero();
            try (var st = c.createStatement()) { st.execute("SET LOCAL app.current_tenant = '" + a.id() + "'"); }
            assertThat(count(c, a.id())).as("own row (positive control)").isEqualTo(1);
            assertThat(count(c, b.id())).as("other tenant's row").isZero();
            assertThat(count(c, null)).isEqualTo(1);
            try (var ps = c.prepareStatement(
                    "INSERT INTO paid_plans_announcement_state (tenant_id, user_id, popup_seen_at) VALUES (?, ?, now())")) {
                ps.setObject(1, b.id());
                ps.setObject(2, b.manager());
                assertThatThrownBy(ps::executeUpdate).isInstanceOf(SQLException.class);
            }
            c.rollback();
            try (var st = c.createStatement()) {
                st.execute("SET LOCAL app.current_tenant = '" + a.id() + "'");
                assertThatThrownBy(() -> st.execute("DELETE FROM paid_plans_announcement_state"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("permission denied");
            }
            c.rollback();
            try (var st = c.createStatement()) {
                st.execute("SET LOCAL app.current_tenant = '" + a.id() + "'");
                assertThatThrownBy(() -> st.execute("UPDATE paid_plans_announcement_state SET user_id = user_id"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("permission denied");
            }
            c.rollback();
        }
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
