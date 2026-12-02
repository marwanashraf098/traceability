package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.identity.MagicLinkService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOAuthService;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyStateCleanupJob;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.demo.DemoSeeder;
import com.traceability.notifications.EmailGateway;
import com.traceability.onboarding.OnboardingException;
import com.traceability.onboarding.OnboardingPurgeJob;
import com.traceability.onboarding.OnboardingRateLimiter;
import org.jobrunr.jobs.states.StateName;
import org.jobrunr.scheduling.JobScheduler;
import org.jobrunr.storage.StorageProvider;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Super admin A1a (V259, 2026-12-02) — RLS + grant hardening, proven on a REAL app_user connection and with the WHOLE
 * app running as app_user (as in prod). Every postgres-connected test would pass with or without V259, so these are the
 * tests that matter for it.
 *
 *   a1 app_user cannot read the credential / lead tables (demo_leads, magic_link_tokens, password_reset_codes,
 *      shopify_oauth_state) — 42501.
 *   a2 app_user cannot write bosta_state_mappings / ndr_codes / jobrunr_* / flyway_schema_history, and cannot even read
 *      jobrunr_* — 42501.
 *   a3 positive control: app_user still reads the reference tables (bosta_state_mappings, ndr_codes, billing_plans,
 *      bosta_districts) and flyway_schema_history through the new SELECT policies / grants.
 *   f1 magic link: issued on the app_user pool (INSERT policy), consumed by GET /auth/magic (hatch #6 under FORCE),
 *      the cookie refreshes; a second use is refused.
 *   f2 password reset: forgot → code (INSERT policy) → a second request inside 60 s is throttled (hatch
 *      check_password_reset_throttle under FORCE reads the first code) → reset (hatch verify_and_consume_reset_code)
 *      → login with the new password.
 *   f3 Shopify OAuth state: initiate (INSERT policy) → consume (hatch #9 under FORCE) → a replay is refused.
 *   f4 demo-lead form: POST /api/v1/public/demo/start stores the lead (INSERT policy) and the rate limit hatch runs.
 *   f5 embedded onboarding rate limit: the ledger's SELECT + INSERT policies — the 31st attempt for one shop in an
 *      hour is refused (with the SELECT policy missing the count would read 0 and never limit).
 *   f6 JobRunr (owner pool) still stores and runs jobs: the OAuth-state and onboarding purge jobs (hatches #10 / #16,
 *      called as app_user) end SUCCEEDED.
 *
 * Revert checks (2026-12-02): REVOKE on jobrunr_jobs removed → a2 red; insert_only policy on magic_link_tokens removed
 * → f1 red (42501 new row violates RLS); ledger_read removed → f5 red (never limited); reference_read on ndr_codes
 * removed → a3 red (0 rows).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RlsHardeningHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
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
        // f6: JobRunr's background server runs here (off in every other test). The JobScheduler BEAN stays a mock so
        // no recurring / startup job is registered; f6 enqueues through a real scheduler on the same storage.
        r.add("org.jobrunr.background-job-server.enabled", () -> "true");
    }

    @LocalServerPort int port;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway emailGateway;

    @Autowired MagicLinkService magicLinks;
    @Autowired ShopifyOAuthService oauth;
    @Autowired OnboardingRateLimiter onboardingLimiter;
    @Autowired DemoSeeder demoSeeder;
    @Autowired StorageProvider storageProvider;

    JdbcTemplate pg;
    final HttpClient http = HttpClient.newHttpClient();
    final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────────

    Connection appUser() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "testpw");
    }

    /** Runs {@code sql} as app_user and returns the SQLState it failed with (null when it succeeded). */
    String asAppUser(String sql) throws SQLException {
        try (Connection c = appUser(); Statement st = c.createStatement()) {
            st.execute(sql);
            return null;
        } catch (SQLException e) {
            return e.getSQLState();
        }
    }

    long countAsAppUser(String sql) throws SQLException {
        try (Connection c = appUser(); Statement st = c.createStatement(); var rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    HttpResponse<String> post(String path, String cookie, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody()
                                   : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (cookie != null) b.header("Cookie", "traced_refresh=" + cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static String cookieOf(HttpResponse<String> r) {
        return r.headers().allValues("set-cookie").stream().filter(c -> c.startsWith("traced_refresh="))
                .map(c -> c.substring("traced_refresh=".length(), c.indexOf(';'))).findFirst().orElse(null);
    }

    /** Signs a new owner up over HTTP (as app_user) and returns {tenantId, userId}. */
    UUID[] signup(String email, String password) throws Exception {
        HttpResponse<String> s = post("/api/v1/auth/signup", null,
                Map.of("tenantName", "A1a " + email, "name", "Owner", "email", email,
                       "phone", "01012345678", "password", password, "consent", true));
        assertThat(s.statusCode()).as(s.body()).isEqualTo(201);
        Map<String, Object> u = pg.queryForMap("SELECT id, tenant_id FROM users WHERE email = ?", email);
        return new UUID[] {(UUID) u.get("tenant_id"), (UUID) u.get("id")};
    }

    // ── a: grants ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void a1_appUserCannotReadCredentialOrLeadTables() throws Exception {
        for (String t : List.of("demo_leads", "magic_link_tokens", "password_reset_codes", "shopify_oauth_state")) {
            assertThat(asAppUser("SELECT count(*) FROM " + t)).as("app_user SELECT " + t).isEqualTo("42501");
        }
    }

    @Test
    void a2_appUserCannotWriteReferenceOrInfrastructureTables() throws Exception {
        for (String sql : List.of(
                "INSERT INTO bosta_state_mappings SELECT * FROM bosta_state_mappings LIMIT 0",
                "UPDATE bosta_state_mappings SET internal_shipment_state = internal_shipment_state WHERE false",
                "DELETE FROM bosta_state_mappings WHERE false",
                "UPDATE ndr_codes SET category = category WHERE false",
                "DELETE FROM ndr_codes WHERE false",
                "SELECT count(*) FROM jobrunr_jobs",
                "DELETE FROM jobrunr_jobs WHERE false",
                "SELECT count(*) FROM jobrunr_recurring_jobs",
                "DELETE FROM jobrunr_recurring_jobs WHERE false",
                "SELECT count(*) FROM jobrunr_backgroundjobservers",
                "SELECT count(*) FROM jobrunr_metadata",
                "SELECT count(*) FROM jobrunr_migrations",
                "SELECT count(*) FROM jobrunr_jobs_stats",
                "INSERT INTO flyway_schema_history SELECT * FROM flyway_schema_history LIMIT 0",
                "UPDATE flyway_schema_history SET success = success WHERE false",
                "DELETE FROM flyway_schema_history WHERE false")) {
            assertThat(asAppUser(sql)).as("app_user: " + sql).isEqualTo("42501");
        }
    }

    @Test
    void a3_appUserStillReadsReferenceData() throws Exception {
        assertThat(countAsAppUser("SELECT count(*) FROM bosta_state_mappings")).as("bosta_state_mappings").isPositive();
        assertThat(countAsAppUser("SELECT count(*) FROM ndr_codes")).as("ndr_codes").isPositive();
        assertThat(countAsAppUser("SELECT count(*) FROM billing_plans")).as("billing_plans").isPositive();
        assertThat(countAsAppUser("SELECT count(*) FROM flyway_schema_history")).as("flyway_schema_history").isPositive();
        pg.update("INSERT INTO bosta_districts (district_id, district_name, city_id, city_name) " +
                  "VALUES ('a1a-d', 'D', 'a1a-c', 'C') ON CONFLICT DO NOTHING");
        assertThat(countAsAppUser("SELECT count(*) FROM bosta_districts WHERE district_id = 'a1a-d'"))
                .as("bosta_districts").isEqualTo(1);
    }

    // ── f: the real flows, whole app as app_user ────────────────────────────────────────────────────────────────────

    @Test
    void f1_magicLink_issuedAndConsumedOnce() throws Exception {
        UUID[] ids = signup("a1a-magic@test.com", "password123");
        String url = magicLinks.issueSignInLink(ids[1], ids[0]);
        String token = url.substring(url.indexOf("token=") + "token=".length());
        assertThat(pg.queryForObject("SELECT count(*) FROM magic_link_tokens WHERE user_id = ?", Integer.class, ids[1]))
                .as("the link row was written by app_user").isEqualTo(1);

        HttpResponse<String> first = get("/auth/magic?token=" + token);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(302);
        String cookie = cookieOf(first);
        assertThat(cookie).as("refresh cookie").isNotNull();
        assertThat(post("/api/v1/auth/refresh", cookie, null).statusCode()).as("the session works").isEqualTo(200);

        assertThat(get("/auth/magic?token=" + token).statusCode()).as("single use").isNotEqualTo(302);
    }

    @Test
    void f2_passwordReset_issueThrottleConsume() throws Exception {
        String email = "a1a-reset@test.com";
        signup(email, "password123");

        assertThat(post("/api/v1/auth/forgot-password", null, Map.of("email", email)).statusCode()).isEqualTo(200);
        assertThat(post("/api/v1/auth/forgot-password", null, Map.of("email", email)).statusCode()).isEqualTo(200);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(emailGateway, times(1)).send(eq(email), anyString(), body.capture());   // the 2nd was throttled
        assertThat(pg.queryForObject("SELECT count(*) FROM password_reset_codes pr JOIN users u ON u.id = pr.user_id " +
                "WHERE u.email = ?", Integer.class, email)).as("one code (the throttle read the first)").isEqualTo(1);

        Matcher m = Pattern.compile("\\b\\d{6}\\b").matcher(body.getValue());
        assertThat(m.find()).as("code in the email").isTrue();
        HttpResponse<String> reset = post("/api/v1/auth/reset-password", null,
                Map.of("email", email, "code", m.group(), "newPassword", "newpassword456"));
        assertThat(reset.statusCode()).as(reset.body()).isBetween(200, 204);

        HttpResponse<String> login = post("/api/v1/auth/login", null, Map.of("email", email, "password", "newpassword456"));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
    }

    @Test
    void f3_shopifyOAuthState_initiateConsumeReplay() throws Exception {
        UUID[] ids = signup("a1a-oauth@test.com", "password123");
        String shop = "a1a-oauth-probe.myshopify.com";
        String nonce = oauth.initiateOAuth(ids[0], shop, null);

        ShopifyOAuthService.StateRecord rec = oauth.consumeState(nonce, shop);
        assertThat(rec.tenantId()).isEqualTo(ids[0]);
        assertThat(rec.shopDomain()).isEqualTo(shop);
        assertThatThrownBy(() -> oauth.consumeState(nonce, shop)).as("a replay is refused").isNotNull();
    }

    @Test
    void f4_demoLeadForm_storesTheLead() throws Exception {
        demoSeeder.ensureBootstrapped();
        demoSeeder.reseed();
        HttpResponse<String> r = post("/api/v1/public/demo/start", null,
                Map.of("name", "A1a Lead", "email", "a1a-lead@test.com", "phone", "01011112222", "consent", true));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT count(*) FROM demo_leads WHERE email = 'a1a-lead@test.com'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void f5_embeddedOnboardingLedger_limitsTheShop() {
        String shop = "a1a-limit-probe.myshopify.com";
        for (int i = 0; i < 30; i++) {
            onboardingLimiter.checkAndRecord(shop, "198.51.100." + i);
        }
        assertThatThrownBy(() -> onboardingLimiter.checkAndRecord(shop, "198.51.100.200"))
                .as("the 31st attempt for the shop within an hour").isInstanceOf(OnboardingException.class);
    }

    @Test
    void f6_jobRunr_storesAndRunsJobsOnTheOwnerPool() throws Exception {
        pg.update("INSERT INTO shopify_oauth_state (nonce, tenant_id, shop_domain, created_at) " +
                  "VALUES ('a1a-expired-nonce', NULL, 'x.myshopify.com', now() - interval '2 days')");
        JobScheduler real = new JobScheduler(storageProvider);
        UUID purgeState  = real.<ShopifyStateCleanupJob>enqueue(j -> j.purgeExpiredStates()).asUUID();
        UUID purgeOnboard = real.<OnboardingPurgeJob>enqueue(j -> j.purge()).asUUID();

        long deadline = System.currentTimeMillis() + 60_000;
        StateName a = null, b = null;
        while (System.currentTimeMillis() < deadline) {
            a = storageProvider.getJobById(purgeState).getState();
            b = storageProvider.getJobById(purgeOnboard).getState();
            if (a == StateName.SUCCEEDED && b == StateName.SUCCEEDED) break;
            if (a == StateName.FAILED || b == StateName.FAILED) break;
            Thread.sleep(250);   // waiting for JobRunr's own 5 s poll, not a production delay
        }
        assertThat(a).as("OAuth-state purge job").isEqualTo(StateName.SUCCEEDED);
        assertThat(b).as("onboarding purge job").isEqualTo(StateName.SUCCEEDED);
        assertThat(pg.queryForObject("SELECT count(*) FROM shopify_oauth_state WHERE nonce = 'a1a-expired-nonce'",
                Integer.class)).as("the purge (hatch #10, as app_user) deleted the expired state").isZero();
    }
}
