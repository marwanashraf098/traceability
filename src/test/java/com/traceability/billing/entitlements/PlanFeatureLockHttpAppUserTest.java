package com.traceability.billing.entitlements;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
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
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Plan features (live bug 2026-12-10: a Free store saw the whole Finances section). Finances / Analytics and Bazar POS
 * are Pro + Max only, refused with 403 PLAN_FEATURE_LOCKED on Free and Plus — whatever the LIMIT switches say (this
 * class runs with the prod defaults: limits NOT enforced, dry run on). Every {@code /api/v1/analytics/**} endpoint the
 * app maps is tried (read from the handler mapping, so a new one is covered automatically). Exempt, Pro, Max, a trial
 * and a row-less store before its paid start keep access; the Operations Overview works on every plan; the kill switch
 * (TRACED_PLAN_FEATURES_ENFORCED=false) only logs. Whole app as app_user.
 *
 * <p>Revert-checks: the filter keyed on the limit switches again (refusing()) → f1 / f2 / b1 red; the filter removed →
 * f1 red; /me features keyed on refusing() → f1 red (planFeatures absent); BillingRollout.exempt() always false → e1 red (Entitlements checks exemption twice: not included + billing off).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlanFeatureLockHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final UUID EXEMPT = UUID.fromString("00000000-0000-4000-8000-00000000f0e1");
    /** Billing is on ONLY for these tenants (BillingRollout's list) — the exempt one is listed too (exemption wins). */
    static final List<UUID> BILLED = IntStream.range(0, 30).mapToObj(i -> UUID.randomUUID()).toList();
    static final AtomicInteger NEXT = new AtomicInteger();

    /** After every paid start date of the fixtures (signups dated 2026-11-01 → start 2026-12-10). */
    static final Clock AFTER_START = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC);
    static final Clock BEFORE_START = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);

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
        r.add("traced.billing.tenants", () -> java.util.stream.Stream.concat(BILLED.stream(), java.util.stream.Stream.of(EXEMPT))
            .map(UUID::toString).collect(Collectors.joining(",")));
        r.add("traced.billing.exempt-tenants", EXEMPT::toString);
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
        // The prod defaults of the LIMIT switches — features must be refused anyway.
        r.add("traced.entitlements.enforced", () -> "false");
        r.add("traced.entitlements.dry-run", () -> "true");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired Entitlements entitlements;
    @Autowired EntitlementSettings settings;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;

    record T(UUID tenant, UUID owner, UUID main, UUID variant) {}
    record Endpoint(HttpMethod method, String path) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void defaults() {
        settings.setForTest(false, true, false);
        settings.setFeaturesEnforcedForTest(true);
        entitlements.setClock(AFTER_START);
    }

    @AfterEach
    void restore() {
        settings.setForTest(false, true, false);
        settings.setFeaturesEnforcedForTest(true);
        entitlements.setClock(Clock.systemUTC());
    }

    // ── Finances / Analytics ────────────────────────────────────────────────────

    @Test
    void f0_theEndpointListIsTheWholeFinancesSection() {
        List<String> paths = analyticsEndpoints().stream().map(Endpoint::path).toList();
        assertThat(paths).hasSizeGreaterThanOrEqualTo(39);
        assertThat(paths).contains("/api/v1/analytics/revenue/summary", "/api/v1/analytics/orders",
            "/api/v1/analytics/money/payouts", "/api/v1/analytics/profit/skus", "/api/v1/analytics/stock/summary",
            "/api/v1/analytics/delivery/summary", "/api/v1/analytics/customers/summary",
            "/api/v1/analytics/products/extras");
    }

    @Test
    void f1_free_everyAnalyticsEndpoint403_planFeatureLocked_meSaysLocked() {
        T free = tenant(null);
        assertAllLocked(free);
        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", owner(free), null));
        assertThat(me.path("planFeatures").path("analytics").asBoolean(true)).isFalse();
        assertThat(me.path("planFeatures").path("bazarPos").asBoolean(true)).isFalse();
    }

    @Test
    void f2_plus_everyAnalyticsEndpoint403() {
        T plus = tenant("plus");
        assertAllLocked(plus);
        ResponseEntity<String> r = send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(plus), null);
        JsonNode b = json(r);
        assertThat(b.path("message_en").asText()).isEqualTo("Finances is on the Pro and Max plans.");
        assertThat(b.path("message_ar").asText()).isNotBlank();
        assertThat(b.path("details").path("feature").asText()).isEqualTo("analytics");
        assertThat(b.path("details").path("plans").toString()).isEqualTo("[\"pro\",\"max\"]");
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(plus), null)).path("planFeatures").path("analytics")
            .asBoolean(true)).isFalse();
    }

    @Test
    void f3_proAndMax_seeData_noPlanFeaturesKey() {
        for (String plan : List.of("pro", "max")) {
            T t = tenant(plan);
            assertNoneLocked(t);
            assertThat(send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(t), null).getStatusCode())
                .as(plan).isEqualTo(HttpStatus.OK);
            assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(t), null)).has("planFeatures")).as(plan).isFalse();
        }
    }

    @Test
    void e1_exempt_trial_andRowlessBeforePaidStart_keepAccess() {
        T exempt = tenantWithId(EXEMPT, null);
        assertNoneLocked(exempt);
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(exempt), null)).has("planFeatures")).isFalse();

        T trial = tenant(null);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ends_at) "
            + "VALUES (?, 'trialing', 'max', 'month', 1, now() + interval '10 days')", trial.tenant());
        assertThat(send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(trial), null).getStatusCode())
            .isEqualTo(HttpStatus.OK);

        entitlements.setClock(BEFORE_START);
        T early = tenant(null);
        assertThat(send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(early), null).getStatusCode())
            .isEqualTo(HttpStatus.OK);
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(early), null)).has("planFeatures")).isFalse();
    }

    @Test
    void o1_operationsOverview_worksOnFree() {
        T free = tenant(null);
        for (String p : List.of("/api/v1/overview/trends", "/api/v1/overview/late-to-pack", "/api/v1/overview/top-skus")) {
            ResponseEntity<String> r = send(HttpMethod.GET, p, owner(free), null);
            assertThat(r.getStatusCode()).as(p + " " + r.getBody()).isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void k1_killSwitch_off_onlyLogs_dataFlows_noPlanFeatures() {
        settings.setFeaturesEnforcedForTest(false);
        T free = tenant(null);
        assertThat(send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(free), null).getStatusCode())
            .isEqualTo(HttpStatus.OK);
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(free), null)).has("planFeatures")).isFalse();
    }

    @Test
    void m1_manager_onFree_seesTheLockToo() {
        T free = tenant(null);
        UUID mgr = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'mgr', ?, 'h', 'manager'::user_role, true)", mgr, free.tenant(), "mgr-" + mgr + "@test.local");
        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", jwt.issueAccessToken(mgr, free.tenant(), "manager"), null));
        assertThat(me.path("planFeatures").path("bazarPos").asBoolean(true)).isFalse();
    }

    // ── Bazar POS ───────────────────────────────────────────────────────────────

    @Test
    void b1_bazar_newEvent403OnFreeAndPlus_createdOnPro_startRefusedAfterDowngrade() {
        for (String plan : new String[] {null, "plus"}) {
            T t = tenant(plan);
            ResponseEntity<String> ev = send(HttpMethod.POST, "/api/v1/bazar-events", owner(t), newEvent());
            assertThat(ev.getStatusCode()).as(plan + " " + ev.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(json(ev).path("code").asText()).isEqualTo("PLAN_FEATURE_LOCKED");
            assertThat(json(ev).path("details").path("feature").asText()).isEqualTo("bazar_pos");
            assertThat(pg.queryForObject("SELECT count(*) FROM bazar_events WHERE tenant_id = ?", Integer.class, t.tenant()))
                .isZero();
        }
        T pro = tenant("pro");
        ResponseEntity<String> ok = send(HttpMethod.POST, "/api/v1/bazar-events", owner(pro), newEvent());
        assertThat(ok.getStatusCode().is2xxSuccessful()).as(ok.getBody()).isTrue();
        UUID eventId = pg.queryForObject("SELECT id FROM bazar_events WHERE tenant_id = ?", UUID.class, pro.tenant());

        pg.update("UPDATE billing_subscriptions SET plan_code = 'plus' WHERE tenant_id = ?", pro.tenant());
        ResponseEntity<String> start = send(HttpMethod.POST, "/api/v1/bazar-events/" + eventId + "/start", owner(pro), null);
        assertThat(start.getStatusCode()).as(start.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(start).path("code").asText()).isEqualTo("PLAN_FEATURE_LOCKED");
        assertThat(pg.queryForObject("SELECT status FROM bazar_events WHERE id = ?", String.class, eventId)).isEqualTo("draft");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    static String newEvent() {
        return "{\"name\":\"Zamalek\",\"startsOn\":\"2026-12-25\",\"endsOn\":\"2026-12-26\","
            + "\"locationName\":\"Zamalek booth\",\"shopifySyncMode\":\"remove\"}";
    }

    List<Endpoint> analyticsEndpoints() {
        TreeSet<String> seen = new TreeSet<>();
        List<Endpoint> out = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, method) -> {
            for (String p : info.getPatternValues()) {
                if (!p.startsWith("/api/v1/analytics")) continue;
                for (RequestMethod m : info.getMethodsCondition().getMethods()) {
                    if (seen.add(m + " " + p)) out.add(new Endpoint(HttpMethod.valueOf(m.name()), p));
                }
            }
        });
        return out;
    }

    static String concrete(String pattern) {
        return pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
    }

    void assertAllLocked(T t) {
        List<Endpoint> all = analyticsEndpoints();
        assertThat(all).isNotEmpty();
        for (Endpoint e : all) {
            ResponseEntity<String> r = send(e.method(), concrete(e.path()), owner(t), e.method() == HttpMethod.GET ? null : "{}");
            assertThat(r.getStatusCode()).as(e + " " + r.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(json(r).path("code").asText()).as(e.toString()).isEqualTo("PLAN_FEATURE_LOCKED");
        }
    }

    void assertNoneLocked(T t) {
        for (Endpoint e : analyticsEndpoints()) {
            if (e.method() != HttpMethod.GET) continue;   // no writes on a plan that may (sync run, settings)
            ResponseEntity<String> r = send(e.method(), concrete(e.path()), owner(t), null);
            assertThat(r.getStatusCode()).as(e + " " + r.getBody()).isNotEqualTo(HttpStatus.FORBIDDEN);
            assertThat(r.getBody() == null ? "" : r.getBody()).as(e.toString()).doesNotContain("PLAN_FEATURE_LOCKED");
        }
    }

    T tenant(String planCode) {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), planCode);
    }

    T tenantWithId(UUID tenant, String planCode) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, '2026-11-01T10:00:00Z')", tenant,
            "Feat " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        UUID main = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (?, ?, 'Main Warehouse', true, true)", main, tenant);
        UUID store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', now() + interval '1000 hours')",
            store, tenant, "feat-" + tenant.toString().substring(0, 8) + ".myshopify.com");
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
