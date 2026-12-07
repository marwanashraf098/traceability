package com.traceability.billing.entitlements;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.recovery.BillingNoticeEmail;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Billing restyle (2026-12-07) — /me {@code planUsage} (the sidebar pieces card) and the restricted notice's {@code over}
 * list, with the WHOLE app running as app_user (RLS on). planUsage is present for an owner / manager of a store billing
 * applies to (subscription / trial / free / before the paid start date), absent for a worker, a billing-off store and an
 * exempt (demo / review) store; its pieces count is the SAME count PlanLimitNotices makes (GET /billing's usage, and
 * PieceStatus.COUNTS_TOWARD_LIMIT) — no second rule; it does not depend on the entitlement switches.
 *
 * Revert checks (docs/PROGRESS.md, billing restyle): planUsage put for every role → p2 red; the notice's over list cut
 * to the first dimension → p5 red; planUsage only when the notice is computed (refusing / notices on) → p6 red. p3 is
 * held by forMe's early "billing not on for the tenant" return (BillingRollout excludes demo / review); the
 * USAGE_SOURCES filter behind it only keeps a fail-open ("error") answer out — removing it alone leaves p3 green.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class PlanUsageMeHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    /** Billing is on ONLY for these tenants (BillingRollout's list) — any other tenant is "billing off". */
    static final List<UUID> BILLED = IntStream.range(0, 40).mapToObj(i -> UUID.randomUUID()).toList();
    static final AtomicInteger NEXT = new AtomicInteger();

    /** After every paid start date of the fixtures (signups dated 2026-11-01 → start 2026-12-10). */
    static final Clock AFTER_START = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC);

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
        r.add("traced.billing.enabled", () -> "false");
        r.add("traced.billing.tenants", () -> BILLED.stream().map(UUID::toString).collect(Collectors.joining(",")));
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired Entitlements entitlements;
    @Autowired EntitlementSettings settings;
    @Autowired EntitlementGuard guard;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlanLimitNotices planNotices;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    PlanUsageSweepJob sweepJob;

    record T(UUID tenant, UUID owner, UUID main, UUID variant) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        sweepJob = new PlanUsageSweepJob(planNotices, settings, owner, txm);
    }

    @BeforeEach
    void enforce() {
        settings.setForTest(true, false, false);
        entitlements.setClock(AFTER_START);
    }

    @AfterEach
    void restore() {
        settings.setForTest(false, true, false);
        entitlements.setClock(Clock.systemUTC());
    }

    // ── /me planUsage ───────────────────────────────────────────────────────────

    @Test
    void p1_owner_plus_countEqualsPlanLimitNotices_countedStatusesOnly() {
        T t = tenant("plus");
        pieces(t, 30, "available");
        pieces(t, 5, "damaged");
        pieces(t, 4, "lost");
        pieces(t, 7, "delivered");     // left custody: not counted
        pieces(t, 3, "with_courier");  // not counted
        JsonNode u = json(send(HttpMethod.GET, "/api/v1/me", owner(t), null)).path("planUsage");
        assertThat(u.path("planCode").asText()).isEqualTo("plus");
        assertThat(u.path("state").asText()).isEqualTo("subscription");
        assertThat(u.path("pieces").path("used").asInt()).isEqualTo(39);
        assertThat(u.path("trialDaysLeft").isNull()).isTrue();

        JsonNode billing = usage(t).path("pieces");
        assertThat(u.path("pieces").path("used").asInt()).isEqualTo(billing.path("used").asInt());
        assertThat(u.path("pieces").path("limit").asInt()).isEqualTo(billing.path("limit").asInt());
        Integer direct = pg.queryForObject("SELECT count(*) FROM pieces p WHERE p.tenant_id = ? AND "
            + PlanUsage.countedPieceSql("p"), Integer.class, t.tenant());
        assertThat(u.path("pieces").path("used").asInt()).isEqualTo(direct);
    }

    @Test
    void p2_manager_yes_worker_no() {
        T t = tenant("plus");
        pieces(t, 3, "available");
        UUID m = user(t, "manager");
        UUID w = user(t, "worker");
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", jwt.issueAccessToken(m, t.tenant(), "manager"), null))
            .path("planUsage").path("pieces").path("used").asInt()).isEqualTo(3);
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", jwt.issueAccessToken(w, t.tenant(), "worker"), null))
            .has("planUsage")).isFalse();
    }

    @Test
    void p3_absent_billingOff_demo_review() {
        T off = tenantWithId(UUID.randomUUID(), "plus");   // not in BILLED
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(off), null)).has("planUsage")).isFalse();
        T demo = tenant("plus");
        pg.update("UPDATE tenants SET is_demo = true WHERE id = ?", demo.tenant());
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(demo), null)).has("planUsage")).isFalse();
        pg.update("UPDATE tenants SET is_demo = false WHERE id = ?", demo.tenant());
        T review = tenant(null);
        pg.update("INSERT INTO tenant_courier_simulation (tenant_id) VALUES (?)", review.tenant());
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(review), null)).has("planUsage")).isFalse();
    }

    @Test
    void p4_trial_unlimited_and_free_and_beforePaidStart() {
        T trial = tenant(null);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ends_at) "
            + "VALUES (?, 'trialing', 'max', 'month', 1, now() + interval '10 days')", trial.tenant());
        pieces(trial, 12, "available");
        JsonNode tu = json(send(HttpMethod.GET, "/api/v1/me", owner(trial), null)).path("planUsage");
        assertThat(tu.path("state").asText()).isEqualTo("trial");
        assertThat(tu.path("planCode").asText()).isEqualTo("max");
        assertThat(tu.path("pieces").path("used").asInt()).isEqualTo(12);
        assertThat(tu.path("pieces").path("limit").isNull()).isTrue();
        assertThat(tu.has("trialDaysLeft")).isTrue();

        T free = tenant(null);   // no row, after the paid start date → Free
        pieces(free, 20, "available");
        JsonNode fu = json(send(HttpMethod.GET, "/api/v1/me", owner(free), null)).path("planUsage");
        assertThat(fu.path("state").asText()).isEqualTo("free");
        assertThat(fu.path("pieces").path("limit").asInt()).isEqualTo(usage(free).path("pieces").path("limit").asInt());

        T early = tenant(null);
        entitlements.setClock(Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC));
        JsonNode eu = json(send(HttpMethod.GET, "/api/v1/me", owner(early), null)).path("planUsage");
        assertThat(eu.path("state").asText()).isEqualTo("before_paid_start");
        assertThat(eu.path("pieces").path("limit").isNull()).isTrue();
    }

    @Test
    void p5_restricted_listsEveryDimensionOver() {
        T t = tenant(null);   // Free
        pieces(t, 200, "available");
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Shop')", UUID.randomUUID(), t.tenant());
        user(t, "worker");
        JsonNode n = json(send(HttpMethod.GET, "/api/v1/me", owner(t), null)).path("planLimitNotice");
        assertThat(n.path("kind").asText()).isEqualTo("restricted");
        assertThat(n.path("planCode").asText()).isEqualTo("free");
        List<String> dims = new ArrayList<>();
        n.path("over").forEach(o -> {
            dims.add(o.path("dimension").asText());
            assertThat(o.path("used").asInt()).isGreaterThan(o.path("limit").asInt());
        });
        assertThat(dims).containsExactly("pieces", "users", "locations");
        assertThat(n.path("dimension").asText()).isEqualTo("pieces");
    }

    @Test
    void p6_presentWithTheSwitchesOff_noticeAbsent() {
        settings.setForTest(false, true, false);
        T t = tenant("plus");
        pieces(t, 950, "available");
        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", owner(t), null));
        assertThat(me.has("planLimitNotice")).isFalse();
        assertThat(me.path("planUsage").path("pieces").path("used").asInt()).isEqualTo(950);
    }

    @Test
    void p7_twoMeCallsWithin60s_oneCount_thenRecountAfterTheTtl() {
        // Billing restyle review (2026-12-07): /me's planUsage pieces count is cached per tenant for 60 s. Pieces added
        // between two /me calls inside the minute don't show (no second count); past the minute they do.
        settings.setForTest(false, true, false);   // no notice in this request → the card's own (cached) count
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        planNotices.setNanoClock(now::get);
        try {
            T t = tenant("plus");
            pieces(t, 10, "available");
            UUID m = user(t, "manager");
            String managerToken = jwt.issueAccessToken(m, t.tenant(), "manager");
            assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(t), null))
                .path("planUsage").path("pieces").path("used").asInt()).isEqualTo(10);
            pieces(t, 5, "available");
            now.addAndGet(java.time.Duration.ofSeconds(59).toNanos());
            // Same tenant, another user, 59 s later: the cached count, not a second one.
            assertThat(json(send(HttpMethod.GET, "/api/v1/me", managerToken, null))
                .path("planUsage").path("pieces").path("used").asInt()).isEqualTo(10);
            now.addAndGet(java.time.Duration.ofSeconds(2).toNanos());
            assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(t), null))
                .path("planUsage").path("pieces").path("used").asInt()).isEqualTo(15);
        } finally {
            planNotices.setNanoClock(System::nanoTime);
        }
    }

    UUID user(T t, String role) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true)", id, t.tenant(), role, role + "-" + id + "@test.local", role);
        return id;
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    T tenant(String planCode) {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), planCode);
    }

    T tenantWithId(UUID tenant, String planCode) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, '2026-11-01T10:00:00Z')", tenant,
            "S6b " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        UUID main = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (?, ?, 'Main Warehouse', true, true)", main, tenant);
        UUID store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', now() + interval '1000 hours')",
            store, tenant, "s6b-" + tenant.toString().substring(0, 8) + ".myshopify.com");
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
            product, tenant, store, "gid://shopify/Product/" + product);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'M', ?)",
            variant, tenant, product, "gid://shopify/ProductVariant/" + variant, "SKU-" + variant.toString().substring(0, 8));
        if (planCode != null) {
            pg.update("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                    current_period_start, current_period_end, anchor_at)
                VALUES (?, 'active', ?, 'month', 1, 'test', now() - interval '1 day', now() + interval '29 days',
                    now() - interval '1 day')
                """, tenant, planCode);
        }
        return new T(tenant, owner, main, variant);
    }

    List<String> pieces(T t, int n, String status) {
        return piecesAt(t, n, status, t.main());
    }

    List<String> piecesAt(T t, int n, String status, UUID location) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) ids.add(UUID.randomUUID().toString().replace("-", "").substring(0, 26).toUpperCase());
        pg.update("""
            INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at)
            SELECT x, ?, ?, 'S6B-' || x, 'Q' || substr(md5(x), 1, 9), ?::piece_status, ?, now()
              FROM unnest(?::text[]) AS x
            """, t.tenant(), t.variant(), status, location, ids.toArray(new String[0]));
        return ids;
    }

    UUID order(T t) {
        UUID id = UUID.randomUUID();
        UUID store = pg.queryForObject("SELECT id FROM stores WHERE tenant_id = ?", UUID.class, t.tenant());
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status) "
            + "VALUES (?, ?, ?, ?, '#9001', 'delivered')", id, t.tenant(), store, "gid://shopify/Order/" + id);
        return id;
    }

    UUID receipt(T t) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/receiving/sessions", owner(t),
            "{\"locationId\":\"" + t.main() + "\"}");
        assertThat(res.getStatusCode().is2xxSuccessful()).as(res.getBody()).isTrue();
        return UUID.fromString(json(res).path("sessionId").asText());
    }

    UUID line(T t, UUID receipt, int qty) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/receiving/sessions/" + receipt + "/lines", owner(t),
            "{\"variantId\":\"" + t.variant() + "\",\"quantity\":" + qty + "}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(json(res).path("lineId").asText());
    }

    ResponseEntity<String> finalize(T t, UUID receipt) {
        return send(HttpMethod.POST, "/api/v1/receiving/sessions/" + receipt + "/finalize", owner(t), null);
    }

    ResponseEntity<String> createWorker(T t, String name, String pin) {
        return send(HttpMethod.POST, "/api/v1/users", owner(t),
            "{\"name\":\"" + name + "\",\"role\":\"worker\",\"pin\":\"" + pin + "\"}");
    }

    JsonNode usage(T t) {
        ResponseEntity<String> res = send(HttpMethod.GET, "/api/v1/billing", owner(t), null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        return json(res).path("usage");
    }

    List<String> notices(T t) {
        return pg.queryForList("SELECT kind || ':' || notice_key FROM billing_notices WHERE tenant_id = ? "
            + "ORDER BY created_at, kind", String.class, t.tenant());
    }

    String status(UUID receipt) {
        return pg.queryForObject("SELECT status FROM receipts WHERE id = ?", String.class, receipt);
    }

    int pieceCount(T t) {
        return pg.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'available'", Integer.class,
            t.tenant());
    }

    String owner(T t) {
        return jwt.issueAccessToken(t.owner(), t.tenant(), "owner");
    }

    ResponseEntity<String> send(HttpMethod method, String path, String bearer, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) h.setBearerAuth(bearer);
        return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> res) {
        try {
            return M.readTree(res.getBody() == null ? "{}" : res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
