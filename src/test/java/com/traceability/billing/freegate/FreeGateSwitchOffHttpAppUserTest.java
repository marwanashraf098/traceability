package com.traceability.billing.freegate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.traceability.TestPostgres;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Free plan gate — the switch OFF (TRACED_BILLING_FREE_GATE_ENABLED=false, the default) is fully inert. The whole
 * app as app_user, real HTTP, a store that WOULD be gated (billing on, a free subscription row, 3 users over Free's 1):
 *
 *   o1  no 423 for owner / manager / worker on normal endpoints; /me has no freeGate; no billing_free_gates row
 *   o2  the embedded Shopify app's endpoints answer exactly as before (200)
 *   o3  no extra queries: FreeGates' own JdbcTemplate and TransactionTemplate are never touched by any of those
 *       requests — and a control (the switch flipped on for a moment) proves the probes see the gate's work and its 423
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FreeGateSwitchOffHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final UUID TENANT = UUID.randomUUID();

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
        r.add("traced.billing.tenants", TENANT::toString);
        r.add("traced.billing.free-gate.enabled", () -> "false");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired FreeGates gates;
    @Autowired FreeGateSettings settings;
    @Value("${shopify.client-id}") String shopifyClientId;
    @Value("${shopify.client-secret}") String shopifyClientSecret;
    @MockBean ShopifyGateway shopify;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    UUID owner, manager, worker;
    String shop;
    JdbcTemplate realGateJdbc;
    JdbcTemplate gateJdbcSpy;
    org.springframework.transaction.support.TransactionTemplate gateTxSpy;

    static final List<String> NORMAL = List.of("/api/v1/orders", "/api/v1/locations", "/api/v1/exceptions/count");
    static final List<String> EMBEDDED = List.of("/api/v1/embedded/inventory/summary", "/api/v1/embedded/orders/list",
        "/api/v1/embedded/orders/daily-counts?days=14", "/api/v1/embedded/orders/funnel",
        "/api/v1/embedded/overview/late-to-pack", "/api/v1/embedded/exceptions?limit=10",
        "/api/v1/embedded/setup", "/api/v1/embedded/stores/status");

    @BeforeAll
    void setup() throws Exception {
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, 'Off store', '2026-11-01T10:00:00Z')", TENANT);
        owner = user("owner");
        manager = user("manager");
        worker = user("worker");
        pg.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, created_at) "
            + "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, '2026-11-01T10:00:00Z')", UUID.randomUUID(), TENANT);
        shop = "gate-off-" + TENANT.toString().substring(0, 8) + ".myshopify.com";
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at, access_token_scopes) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', "
            + "now() + interval '1000 hours', 'read_orders')", UUID.randomUUID(), TENANT, shop);
        // On Free, over Free's 1 user — with the switch ON this store is gated.
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, downgraded_at) "
            + "VALUES (?, 'free', 'free', 'month', 1, now())", TENANT);
        // Probe: FreeGates' own JdbcTemplate replaced by a spy (same template underneath).
        Field f = FreeGates.class.getDeclaredField("jdbc");
        f.setAccessible(true);
        realGateJdbc = (JdbcTemplate) f.get(gates);
        gateJdbcSpy = Mockito.spy(realGateJdbc);
        f.set(gates, gateJdbcSpy);
        Field tf = FreeGates.class.getDeclaredField("tx");
        tf.setAccessible(true);
        gateTxSpy = Mockito.spy((org.springframework.transaction.support.TransactionTemplate) tf.get(gates));
        tf.set(gates, gateTxSpy);
    }

    void clearProbes() {
        Mockito.clearInvocations(gateJdbcSpy, gateTxSpy);
    }

    void assertNoGateDbWork() {
        Mockito.verifyNoInteractions(gateJdbcSpy);   // no query of the gate's own
        Mockito.verifyNoInteractions(gateTxSpy);     // no transaction / connection opened for it
    }

    @AfterEach
    void after() {
        settings.setEnabled(false);
        gates.invalidate(TENANT);
    }

    @Test
    void o1_noBlocking_noMeKey_noRow_forEveryRole() {
        assertThat(settings.enabled()).isFalse();
        clearProbes();
        for (Object[] u : new Object[][] {{owner, "owner"}, {manager, "manager"}, {worker, "worker"}}) {
            for (String path : NORMAL) {
                ResponseEntity<String> r = send((UUID) u[0], (String) u[1], path);
                assertThat(r.getStatusCode().value()).as(u[1] + " " + path).isNotEqualTo(423);
                assertThat(r.getBody() == null ? "" : r.getBody()).doesNotContain(FreeGateFilter.CODE);
            }
            ResponseEntity<String> me = send((UUID) u[0], (String) u[1], "/api/v1/me");
            assertThat(me.getStatusCode().value()).isEqualTo(200);
            assertThat(json(me.getBody()).has(FreeGates.ME_KEY)).as(u[1] + " /me").isFalse();
        }
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_free_gates WHERE tenant_id = ?", Integer.class,
            TENANT)).isZero();
        assertNoGateDbWork();
    }

    @Test
    void o2_embeddedEndpointsUnchanged() throws Exception {
        clearProbes();
        for (String path : EMBEDDED) {
            ResponseEntity<String> r = embedded(path);
            assertThat(r.getStatusCode().value()).as(path).isEqualTo(200);
        }
        assertNoGateDbWork();
    }

    @Test
    void o3_control_switchOn_theProbeSeesTheGate() throws Exception {
        settings.setEnabled(true);
        gates.invalidate(TENANT);
        clearProbes();
        assertThat(send(worker, "worker", "/api/v1/orders").getStatusCode().value()).isEqualTo(423);
        assertThat(embedded("/api/v1/embedded/inventory/summary").getStatusCode().value()).isEqualTo(423);
        Mockito.verify(gateJdbcSpy, Mockito.atLeastOnce()).queryForList(Mockito.anyString(), Mockito.<Object>any());
        Mockito.verify(gateTxSpy, Mockito.atLeastOnce()).execute(Mockito.any());
        // and back off: inert again, the row it opened ignored
        settings.setEnabled(false);
        gates.invalidate(TENANT);
        clearProbes();
        assertThat(send(worker, "worker", "/api/v1/orders").getStatusCode().value()).isNotEqualTo(423);
        assertThat(json(send(owner, "owner", "/api/v1/me").getBody()).has(FreeGates.ME_KEY)).isFalse();
        assertNoGateDbWork();
    }

    UUID user(String role) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, pin_code, created_at) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true, 'x', now())", id, TENANT, role, role + "-" + id + "@test.local",
            role);
        return id;
    }

    ResponseEntity<String> send(UUID user, String role, String path) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt.issueAccessToken(user, TENANT, role));
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    ResponseEntity<String> embedded(String path) throws Exception {
        Date now = new Date();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
            .issuer("https://" + shop + "/admin").claim("dest", "https://" + shop)
            .subject("gid://shopify/Staff/12345").issueTime(now).notBeforeTime(now)
            .expirationTime(new Date(now.getTime() + 300_000L)).audience(shopifyClientId).build();
        SignedJWT t = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        t.sign(new MACSigner(shopifyClientSecret.getBytes(StandardCharsets.UTF_8)));
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t.serialize());
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    static JsonNode json(String s) {
        try {
            return M.readTree(s == null ? "{}" : s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
