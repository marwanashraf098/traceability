package com.traceability.billing.freegate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.keep.PlanKeep;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.IllegalTransitionException;
import com.traceability.inventory.InventoryLedger;
import com.traceability.inventory.PieceStatus;
import com.traceability.inventory.PlanHoldShopifySync;
import com.traceability.inventory.TransitionContext;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Paid plan gate (2026-12-10) — the WHOLE app as app_user (RLS on), real HTTP.
 *
 *   a1  too-small Plus activation (3 users, 2 locations, 1,200 pieces) → keep required (ledger) → gated with Plus's
 *       limits for every role; /free-gate speaks Plus (limits, plan code, users pickable, locations not, only
 *       bigger plans offered); hide time = opened + the delay
 *   a2  a paid store over its limits BEFORE this shipped (no mark) is never gated
 *   a3  Pro within its limits: activation marks nothing, not gated
 *   a4  Max never: activation marks nothing; ops refuses to mark it
 *   a5  exempt tenant: activation marks nothing
 *   o1  ops keep-required: secret required; dry run changes nothing; apply marks (ledger actor ops) → gated; unmark
 *       → not gated, row cleared 'unmarked'
 *   u1  users step on Plus: up to the limit (owner always kept); unknown user 400; confirm signs out the rest only
 *   l1  locations step on Pro: main + up to 2 others; confirm archives only the unpicked one; pieces at a kept
 *       location stay sellable, pieces at the archived one are held
 *   p1  pieces step room = Plus's piece limit minus always-kept
 *   x1  an upgrade to a plan that fits clears the gate ('paid'); one that still doesn't fit re-gates for that plan
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaidPlanGateHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final String OPS_SECRET = "ops-secret-paid-gate-test-value";
    static final List<UUID> BILLED = IntStream.range(0, 60).mapToObj(i -> UUID.randomUUID()).toList();
    static final UUID EXEMPT = UUID.fromString("e0000000-0000-0000-0000-00000000f002");
    static final AtomicInteger NEXT = new AtomicInteger();
    static final AtomicInteger SEQ = new AtomicInteger();
    static final String SCOPES = "read_orders,write_inventory,read_products,write_locations,read_locations";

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
        r.add("traced.billing.enabled", () -> "false");
        List<UUID> billed = new ArrayList<>(BILLED);
        billed.add(EXEMPT);
        r.add("traced.billing.tenants", () -> billed.stream().map(UUID::toString).collect(Collectors.joining(",")));
        r.add("traced.billing.exempt-tenants", EXEMPT::toString);
        r.add("traced.billing.free-gate.enabled", () -> "true");
        r.add("traced.billing.free-gate.hide-delay-days", () -> "7");
        r.add("traced.billing.keep.plan-hold-shopify-enabled", () -> "true");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
        r.add("traced.ops-secret", () -> OPS_SECRET);
    }

    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired FreeGates gates;
    @Autowired FreeGateSettings settings;
    @Autowired Entitlements entitlements;
    @Autowired PlanKeep keep;
    @Autowired com.traceability.billing.keep.PlanKeepHook hook;
    @Autowired PlanHoldShopifySync holdSync;
    @Autowired JdbcTemplate appJdbc;
    @org.springframework.beans.factory.annotation.Value("${shopify.client-id}") String shopifyClientId;
    @org.springframework.beans.factory.annotation.Value("${shopify.client-secret}") String shopifyClientSecret;
    @Autowired PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopify;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    TransactionTemplate tx;

    record T(UUID tenant, UUID owner, UUID manager, UUID worker, UUID main, UUID store, UUID variant, UUID receipt,
             String traced) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        tx = new TransactionTemplate(txm);
    }

    @BeforeEach
    void before() {
        Mockito.reset(shopify, tokenProvider);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        settings.setEnabled(true);
        settings.setHideDelayDays(7);
        holdSync.setEnabled(true);
        now(Instant.now());
    }

    @AfterEach
    void after() {
        settings.setEnabled(true);
        gates.setClock(Clock.systemUTC());
        entitlements.setClock(Clock.systemUTC());
        TenantContext.clear();
    }

    void now(Instant at) {
        Clock c = Clock.fixed(at, ZoneOffset.UTC);
        gates.setClock(c);
        entitlements.setClock(c);
    }

    // ── a: when the gate applies ────────────────────────────────────────────────

    @Test
    void a1_tooSmallPlusActivation_gatedWithPlusLimits() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        pieces(t, t.variant(), 1200, "available");
        Instant opened = Instant.parse("2026-12-10T12:00:00Z");
        now(opened);
        activate(t, "plus");
        assertThat(pg.queryForObject("SELECT keep_required_source FROM billing_subscriptions WHERE tenant_id = ?",
            String.class, t.tenant())).isEqualTo("activation");
        assertThat(pg.queryForObject("SELECT details->>'plan_code' FROM billing_events WHERE tenant_id = ? "
            + "AND type = 'keep_required' AND actor_type = 'system'", String.class, t.tenant())).isEqualTo("plus");
        JsonNode g = me(t, t.owner(), "owner").path(FreeGates.ME_KEY);
        assertThat(g.path("state").asText()).isEqualTo("setup");
        assertThat(g.path("planCode").asText()).isEqualTo("plus");
        assertThat(g.path("recommendedPlan").path("code").asText()).isEqualTo("pro");
        assertThat(state(t, t.manager(), "manager")).isEqualTo("waiting");
        for (String[] who : List.of(new String[] {t.owner().toString(), "owner"},
                new String[] {t.manager().toString(), "manager"}, new String[] {t.worker().toString(), "worker"})) {
            ResponseEntity<String> res = send(t, UUID.fromString(who[0]), who[1], HttpMethod.GET, "/api/v1/orders", null);
            assertThat(res.getStatusCode().value()).as(who[1]).isEqualTo(423);
        }
        JsonNode v = gateView(t);
        assertThat(v.path("planCode").asText()).isEqualTo("plus");
        assertThat(v.path("limits").path("users").asInt()).isEqualTo(2);
        assertThat(v.path("limits").path("locations").asInt()).isEqualTo(1);
        assertThat(v.path("limits").path("pieces").asInt()).isEqualTo(1000);
        assertThat(v.path("canPickUsers").asBoolean()).isTrue();
        assertThat(v.path("canPickLocations").asBoolean()).isFalse();
        List<String> offered = new ArrayList<>();
        v.path("plans").forEach(p -> offered.add(p.path("code").asText()));
        assertThat(offered).containsExactly("pro", "max");
        assertThat(v.path("upgradesAvailable").asBoolean()).as("no saved card").isFalse();
        assertThat(rowById(v.path("locations"), showroom).path("kept").asBoolean()).isFalse();
        Instant hide = pg.queryForObject("SELECT hide_at FROM billing_free_gates WHERE tenant_id = ?",
            java.sql.Timestamp.class, t.tenant()).toInstant();
        assertThat(hide).isEqualTo(opened.plus(Duration.ofDays(7)));
        assertThat(pg.queryForObject("SELECT plan_code FROM billing_free_gates WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("plus");
    }

    @Test
    void a2_preExistingOverLimitPaidStore_notGated() {
        T t = tenant(null);
        location(t, "Showroom");
        pieces(t, t.variant(), 1200, "available");
        upgradeTo(t, "plus");   // active Plus, no keep-required mark (as every store before this shipped)
        assertThat(state(t, t.owner(), "owner")).isNull();
        assertThat(send(t, t.worker(), "worker", HttpMethod.GET, "/api/v1/locations", null).getStatusCode().value())
            .isEqualTo(200);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_free_gates WHERE tenant_id = ?", Integer.class,
            t.tenant())).isZero();
    }

    @Test
    void a3_proWithinLimits_notMarked() {
        T t = tenant(null);
        location(t, "Showroom");
        pieces(t, t.variant(), 1200, "available");
        activate(t, "pro");
        assertThat(marked(t)).isFalse();
        assertThat(state(t, t.owner(), "owner")).isNull();
    }

    @Test
    void a4_maxNever() {
        T t = tenant(null);
        for (int i = 0; i < 6; i++) location(t, "Branch " + i);
        pieces(t, t.variant(), 300, "available");
        activate(t, "max");
        assertThat(marked(t)).isFalse();
        assertThat(state(t, t.owner(), "owner")).isNull();
        ResponseEntity<String> res = ops(t.tenant(), "{\"keepRequired\":true,\"apply\":true}", OPS_SECRET);
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(json(res.getBody()).path("code").asText()).isEqualTo("NOT_ON_A_GATED_PAID_PLAN");
        assertThat(marked(t)).isFalse();
    }

    @Test
    void a5_exemptNever() {
        T t = tenantWithId(EXEMPT, null);
        location(t, "Showroom");
        activate(t, "plus");
        assertThat(marked(t)).isFalse();
        assertThat(state(t, t.owner(), "owner")).isNull();
    }

    // ── o: ops mark / unmark ────────────────────────────────────────────────────

    @Test
    void o1_opsKeepRequired() {
        T t = tenant(null);
        location(t, "Showroom");
        upgradeTo(t, "plus");
        assertThat(ops(t.tenant(), "{\"keepRequired\":true,\"apply\":true}", null).getStatusCode().value())
            .isIn(403, 404);
        assertThat(ops(t.tenant(), "{\"keepRequired\":true,\"apply\":true}", "wrong").getStatusCode().value())
            .isEqualTo(403);
        assertThat(ops(UUID.randomUUID(), "{\"keepRequired\":true}", OPS_SECRET).getStatusCode().value())
            .isEqualTo(404);
        ResponseEntity<String> dry = ops(t.tenant(), "{\"keepRequired\":true}", OPS_SECRET);
        assertThat(dry.getStatusCode().value()).isEqualTo(200);
        assertThat(json(dry.getBody()).path("wouldChange").asBoolean()).isTrue();
        assertThat(json(dry.getBody()).path("fits").asBoolean()).isFalse();
        assertThat(marked(t)).as("dry run").isFalse();
        assertThat(state(t, t.owner(), "owner")).isNull();

        assertThat(ops(t.tenant(), "{\"keepRequired\":true,\"apply\":true}", OPS_SECRET).getStatusCode().value())
            .isEqualTo(200);
        assertThat(marked(t)).isTrue();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND type = 'keep_required' "
            + "AND actor_type = 'ops'", Integer.class, t.tenant())).isEqualTo(1);
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        assertThat(send(t, t.worker(), "worker", HttpMethod.GET, "/api/v1/orders", null).getStatusCode().value())
            .isEqualTo(423);

        assertThat(ops(t.tenant(), "{\"keepRequired\":false,\"apply\":true}", OPS_SECRET).getStatusCode().value())
            .isEqualTo(200);
        assertThat(marked(t)).isFalse();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? "
            + "AND type = 'keep_required_cleared' AND actor_type = 'ops'", Integer.class, t.tenant())).isEqualTo(1);
        assertThat(state(t, t.owner(), "owner")).isNull();
        assertThat(send(t, t.worker(), "worker", HttpMethod.GET, "/api/v1/locations", null).getStatusCode().value())
            .isEqualTo(200);
        assertThat(pg.queryForObject("SELECT cleared_reason FROM billing_free_gates WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("unmarked");
    }

    // ── u / l / p: the steps ────────────────────────────────────────────────────

    @Test
    void u1_usersStep_upToTheLimit() {
        T t = tenant(null);
        UUID refresh = refreshToken(t, t.manager());
        activate(t, "plus");   // 3 users > 2
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        JsonNode users = gateView(t).path("users");
        assertThat(rowById(users, t.owner()).path("keeps").asBoolean()).isTrue();
        assertThat(rowById(users, t.manager()).path("keeps").asBoolean()).as("default: ranking up to 2").isTrue();
        assertThat(rowById(users, t.worker()).path("keeps").asBoolean()).isFalse();

        ResponseEntity<String> tooMany = pickUsers(t, "[\"" + t.manager() + "\",\"" + t.worker() + "\"]");
        assertThat(tooMany.getStatusCode().value()).isEqualTo(409);
        assertThat(json(tooMany.getBody()).path("code").asText()).isEqualTo("TOO_MANY_USERS");
        ResponseEntity<String> unknown = pickUsers(t, "[\"" + UUID.randomUUID() + "\"]");
        assertThat(unknown.getStatusCode().value()).isEqualTo(400);
        assertThat(json(unknown.getBody()).path("code").asText()).isEqualTo("UNKNOWN_USER");
        assertThat(send(t, t.manager(), "manager", HttpMethod.PUT, "/api/v1/free-gate/users",
            "{\"userIds\":[]}").getStatusCode().value()).isEqualTo(403);
        assertThat(pickUsers(t, "[\"" + t.worker() + "\"]").getStatusCode().value()).isEqualTo(200);
        users = gateView(t).path("users");
        assertThat(rowById(users, t.worker()).path("keeps").asBoolean()).isTrue();
        assertThat(rowById(users, t.manager()).path("keeps").asBoolean()).isFalse();

        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        assertThat(active(t.owner())).isTrue();
        assertThat(active(t.worker())).isTrue();
        assertThat(active(t.manager())).isFalse();
        assertThat(pg.queryForObject("SELECT deactivated_reason FROM users WHERE id = ?", String.class, t.manager()))
            .isEqualTo("plan");
        assertThat(pg.queryForObject("SELECT revoked_at IS NOT NULL FROM refresh_tokens WHERE id = ?", Boolean.class,
            refresh)).isTrue();
        assertThat(state(t, t.owner(), "owner")).isNull();
        assertThat(pg.queryForObject("SELECT boundary_key FROM billing_keep_runs WHERE tenant_id = ? "
            + "ORDER BY created_at DESC LIMIT 1", String.class, t.tenant())).startsWith("plan_gate:plus:");
    }

    @Test
    void u2_freeGate_usersNotPickable() {
        T t = tenant(null);   // on Free, 3 users
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        assertThat(gateView(t).path("canPickUsers").asBoolean()).isFalse();
        ResponseEntity<String> res = pickUsers(t, "[]");
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(json(res.getBody()).path("code").asText()).isEqualTo("USERS_NOT_PICKABLE");
    }

    @Test
    void l1_locationsStep_onPro() {
        T t = tenant(null);
        UUID a = location(t, "Branch A");
        UUID b = location(t, "Branch B");
        UUID c = location(t, "Branch C");
        List<String> atA = pieces(t, t.variant(), 3, "available", a);
        List<String> atC = pieces(t, t.variant(), 2, "available", c);
        activate(t, "pro");   // 4 locations > 3
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        JsonNode v = gateView(t);
        assertThat(v.path("canPickLocations").asBoolean()).isTrue();
        assertThat(v.path("canPickUsers").asBoolean()).isTrue();
        ResponseEntity<String> tooMany = send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/free-gate/locations",
            "{\"locationIds\":[\"" + a + "\",\"" + b + "\",\"" + c + "\"]}");
        assertThat(tooMany.getStatusCode().value()).isEqualTo(409);
        assertThat(json(tooMany.getBody()).path("code").asText()).isEqualTo("TOO_MANY_LOCATIONS");
        assertThat(send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/free-gate/locations",
            "{\"locationIds\":[\"" + a + "\",\"" + b + "\"]}").getStatusCode().value()).isEqualTo(200);
        v = gateView(t);
        assertThat(rowById(v.path("locations"), a).path("kept").asBoolean()).isTrue();
        assertThat(rowById(v.path("locations"), c).path("kept").asBoolean()).isFalse();
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        assertThat(archived(a)).isFalse();
        assertThat(archived(b)).isFalse();
        assertThat(archived(c)).isTrue();
        assertThat(atA.stream().map(this::status).distinct().toList()).containsExactly("available");
        assertThat(atC.stream().map(this::status).distinct().toList()).containsExactly("plan_held");
        assertThat(state(t, t.owner(), "owner")).isNull();
    }

    @Test
    void p1_piecesRoom_isPlusLimitMinusAlwaysKept() {
        T t = tenant(null);
        pg.update("UPDATE users SET active = false WHERE id = ?", t.worker());   // 2 users: fits Plus
        pieces(t, t.variant(), 1100, "available");
        pieces(t, t.variant(), 30, "damaged");
        activate(t, "plus");
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        JsonNode p = picker(t);
        assertThat(p.path("alwaysKept").asLong()).isEqualTo(30);
        assertThat(p.path("room").asLong()).isEqualTo(970);
        assertThat(p.path("fits").asBoolean()).isFalse();
        ResponseEntity<String> refused = confirm(t, true);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(json(refused.getBody()).path("code").asText()).isEqualTo("CHOICE_DOES_NOT_FIT");
    }

    @Test
    void x1_upgradeThatFitsClears_oneThatDoesntRegates() {
        T t = tenant(null);
        UUID a = location(t, "Branch A");
        location(t, "Branch B");
        location(t, "Branch C");
        activate(t, "plus");
        assertThat(gateView(t).path("planCode").asText()).isEqualTo("plus");
        activate(t, "pro");   // 4 locations still > Pro's 3 → re-gated for Pro
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        assertThat(gateView(t).path("planCode").asText()).isEqualTo("pro");
        assertThat(pg.queryForObject("SELECT plan_code FROM billing_free_gates WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("pro");
        pg.update("UPDATE locations SET archived_at = now() WHERE id = ?", a);
        activate(t, "pro");   // fits now
        assertThat(marked(t)).isFalse();
        assertThat(state(t, t.owner(), "owner")).isNull();
        assertThat(pg.queryForObject("SELECT state FROM billing_free_gates WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("cleared");
    }

    // ── paid-gate helpers ───────────────────────────────────────────────────────

    /** A first payment / upgrade: the writer's activation (clears any mark) then the real keep hook. */
    void activate(T t, String plan) {
        pg.update("UPDATE billing_subscriptions SET keep_required_at = NULL, keep_required_source = NULL "
            + "WHERE tenant_id = ?", t.tenant());
        upgradeTo(t, plan);
        inTenant(t, () -> {
            hook.upgraded(t.tenant());
            return null;
        });
        gates.invalidate(t.tenant());
    }

    boolean marked(T t) {
        return Boolean.TRUE.equals(pg.queryForObject("SELECT keep_required_at IS NOT NULL FROM billing_subscriptions "
            + "WHERE tenant_id = ?", Boolean.class, t.tenant()));
    }

    boolean active(UUID user) {
        return Boolean.TRUE.equals(pg.queryForObject("SELECT active FROM users WHERE id = ?", Boolean.class, user));
    }

    boolean archived(UUID location) {
        return Boolean.TRUE.equals(pg.queryForObject("SELECT archived_at IS NOT NULL FROM locations WHERE id = ?",
            Boolean.class, location));
    }

    JsonNode gateView(T t) {
        ResponseEntity<String> res = send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate", null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res.getBody());
    }

    ResponseEntity<String> pickUsers(T t, String ids) {
        return send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/free-gate/users", "{\"userIds\":" + ids + "}");
    }

    ResponseEntity<String> ops(UUID tenant, String body, String secret) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (secret != null) h.set("X-Ops-Secret", secret);
        return rest.exchange("/api/v1/ops/billing/tenants/" + tenant + "/keep-required", HttpMethod.POST,
            new HttpEntity<>(body, h), String.class);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    T tenant(String unused) {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), null);
    }

    T tenantWithId(UUID tenant, String shopLocation) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, '2026-11-01T10:00:00Z')", tenant,
            "Gate " + tenant.toString().substring(0, 6));
        UUID owner = user(tenant, "Owner", "owner", "2026-11-01T10:00:00Z");
        UUID manager = user(tenant, "Mona", "manager", "2026-11-02T10:00:00Z");
        UUID worker = user(tenant, "Walid", "worker", "2026-11-03T10:00:00Z");
        UUID main = UUID.randomUUID();
        String shop = "pgate-" + tenant.toString().substring(0, 8) + ".myshopify.com";
        String traced = shopLocation == null ? null : "gid://shopify/Location/" + shop;
        pg.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, "
            + "shopify_sync_status, created_at) VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, ?, "
            + "'2026-11-01T10:00:00Z')", main, tenant, traced, traced == null ? "unsynced" : "linked");
        UUID store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at, access_token_scopes) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', "
            + "now() + interval '1000 hours', ?)", store, tenant, shop, SCOPES);
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
            product, tenant, store, "gid://shopify/Product/" + product);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) "
            + "VALUES (?, ?, ?, ?, 'M', ?, ?)", variant, tenant, product, "gid://shopify/ProductVariant/" + variant,
            "SKU-" + variant.toString().substring(0, 8), "gid://shopify/InventoryItem/" + variant);
        UUID receipt = UUID.randomUUID();
        pg.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, tenant, owner, main);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, downgraded_at) "
            + "VALUES (?, 'free', 'free', 'month', 1, now())", tenant);
        T t = new T(tenant, owner, manager, worker, main, store, variant, receipt, traced);
        if (traced != null) {
            pg.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, "
                + "trigger_type, trigger_id, payload, status, created_at) VALUES (?, ?, ?, ?, 4, 'initial_seed', 'seed', "
                + "'{}'::jsonb, 'applied', now() - interval '1 hour')", tenant, UUID.randomUUID(), variant, main);
            countedVariant(t, variant);
        }
        return t;
    }

    /** Billing-on, Shopify linked and counting at the main warehouse; pieces' arrivals reached Shopify. */
    T linkedTenant() {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), "linked");
    }

    void countedVariant(T t, UUID variant) {
        if (t.traced() == null) return;
        pg.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, "
            + "trigger_type, trigger_id, payload, status) VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, '{}'::jsonb, "
            + "'applied')", t.tenant(), UUID.randomUUID(), variant, t.main(), t.receipt().toString());
    }

    UUID user(UUID tenant, String name, String role, String createdAt) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, pin_code, created_at) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true, 'x', ?::timestamptz)", id, tenant, name,
            role + "-" + id + "@test.local", role, createdAt);
        return id;
    }

    UUID variant(T t, String productTitle, String title) {
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, ?)",
            product, t.tenant(), t.store(), "gid://shopify/Product/" + product, productTitle);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)", variant, t.tenant(), product, "gid://shopify/ProductVariant/" + variant,
            title, "SKU-" + variant.toString().substring(0, 8), "gid://shopify/InventoryItem/" + variant);
        return variant;
    }

    List<String> pieces(T t, UUID variant, int n, String status) {
        return pieces(t, variant, n, status, t.main());
    }

    /** {@code n} pieces, oldest first (created one second apart, in the past), received on the tenant's receipt. */
    List<String> pieces(T t, UUID variant, int n, String status, UUID location) {
        List<String> ids = new ArrayList<>();
        int base = SEQ.getAndAdd(n);
        for (int i = 0; i < n; i++) ids.add(String.format("01PAIDGATE%016d", base + i));
        pg.update("""
            INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at,
                                created_at, receipt_id)
            SELECT x, ?, ?, 'PG-' || x, 'G' || substr(md5(x), 1, 9), ?::piece_status, ?, now(),
                   now() - interval '30 days' + (ord * interval '1 second') + (? * interval '1 second'), ?
              FROM unnest(?::text[]) WITH ORDINALITY AS u(x, ord)
            """, t.tenant(), variant, status, location, base, t.receipt(), ids.toArray(new String[0]));
        return ids;
    }

    String code(String pieceId) {
        return pg.queryForObject("SELECT short_code FROM pieces WHERE id = ?", String.class, pieceId);
    }

    String status(String pieceId) {
        return pg.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, pieceId);
    }

    UUID location(T t, String name) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, ?)", id, t.tenant(), name);
        return id;
    }

    UUID openTransfer(T t, UUID destination) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO transfers (id, tenant_id, transfer_type, source_location_id, destination_location_id, "
            + "status, created_by) VALUES (?, ?, 'showroom', ?, ?, 'sent', ?)", id, t.tenant(), t.main(), destination,
            t.owner());
        return id;
    }

    UUID order(T t) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, is_self_pickup, placed_at) "
            + "VALUES (?, ?, ?, ?, ?, 'new', true, now())", id, t.tenant(), t.store(), "gid://shopify/Order/" + id,
            "#G" + SEQ.incrementAndGet());
        return id;
    }

    UUID orderItem(T t, UUID order, UUID variant) {
        return pg.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 1) "
            + "RETURNING id", UUID.class, t.tenant(), order, variant);
    }

    void allocate(T t, UUID orderItem, String piece) {
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'active')",
            t.tenant(), orderItem, piece);
    }

    UUID refreshToken(T t, UUID user) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO refresh_tokens (id, tenant_id, user_id, token_hash, expires_at) "
            + "VALUES (?, ?, ?, ?, now() + interval '30 days')", id, t.tenant(), user, "hash-" + id);
        return id;
    }

    UUID subId(T t) {
        return pg.queryForObject("SELECT id FROM billing_subscriptions WHERE tenant_id = ?", UUID.class, t.tenant());
    }

    void writer(T t, java.util.function.Function<BillingSubscriptionWriter, Boolean> op) {
        Boolean moved = inTenant(t, () -> op.apply(new BillingSubscriptionWriter(appJdbc)));
        assertThat(moved).isTrue();
    }

    void upgradeTo(T t, String plan) {
        pg.update("UPDATE billing_subscriptions SET state = 'active', plan_code = ?, interval = 'month', "
            + "plan_version = 1, mode = 'test', current_period_start = now(), current_period_end = now() + interval '30 days', "
            + "anchor_at = now(), downgraded_at = NULL WHERE tenant_id = ?", plan, t.tenant());
    }

    /** Pay now: the subscription becomes active (the writer's job in checkout) and the upgrade keep hook restores. */
    void pay(T t, String plan) {
        upgradeTo(t, plan);
        inTenant(t, () -> keep.afterUpgrade(t.tenant()));
    }

    String runDue(T t) {
        return inTenant(t, () -> gates.runDue(t.tenant()));
    }

    void awaitSync(T t, String want) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            List<String> s = pg.queryForList("SELECT status FROM plan_hold_shopify_syncs WHERE tenant_id = ? "
                + "ORDER BY created_at DESC", String.class, t.tenant());
            if (!s.isEmpty() && want.equals(s.get(0))) return;
            Thread.sleep(25);
        }
        throw new AssertionError("plan hold sync never reached " + want + ": " + pg.queryForList(
            "SELECT status || ' ' || coalesce(reason, '') FROM plan_hold_shopify_syncs WHERE tenant_id = ?", String.class,
            t.tenant()));
    }

    int releaseClaims(T t) {
        return pg.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? "
            + "AND trigger_type = 'plan_release'", Integer.class, t.tenant());
    }

    <R> R inTenant(T t, Supplier<R> body) {
        return TenantContext.runAs(t.tenant(), () -> tx.execute(s -> body.get()));
    }

    JsonNode picker(T t) {
        ResponseEntity<String> res = send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep/pieces", null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res.getBody());
    }

    JsonNode scan(T t, String code, String mode) {
        ResponseEntity<String> res = send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/billing/keep/pieces/scan",
            "{\"code\":\"" + code + "\",\"mode\":\"" + mode + "\"}");
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res.getBody());
    }

    ResponseEntity<String> tick(T t, UUID variant, boolean keep) {
        return send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/billing/keep/pieces/variants/" + variant,
            "{\"keep\":" + keep + "}");
    }

    ResponseEntity<String> confirm(T t, boolean ack) {
        return send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/free-gate/confirm",
            "{\"acknowledged\":" + ack + "}");
    }

    static JsonNode variantRow(JsonNode view, UUID variant) {
        for (JsonNode v : view.path("variants")) if (variant.toString().equals(v.path("variantId").asText())) return v;
        throw new AssertionError("no variant row " + variant);
    }

    static JsonNode rowById(JsonNode rows, UUID id) {
        for (JsonNode r : rows) if (id.toString().equals(r.path("id").asText())) return r;
        throw new AssertionError("no row " + id);
    }

    String state(T t, UUID user, String role) {
        JsonNode g = me(t, user, role).path(FreeGates.ME_KEY);
        return g.isMissingNode() ? null : g.path("state").asText();
    }

    JsonNode me(T t, UUID user, String role) {
        ResponseEntity<String> res = send(t, user, role, HttpMethod.GET, "/api/v1/me", null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res.getBody());
    }

    ResponseEntity<String> send(T t, UUID user, String role, HttpMethod method, String path, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt.issueAccessToken(user, t.tenant(), role));
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, method, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(String s) {
        try {
            return M.readTree(s == null ? "{}" : s);
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + s, e);
        }
    }
}
