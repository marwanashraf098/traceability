package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.inventory.UlidGenerator;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R4 fix 1 (2026-12-11, live check RR-R23WAQ) — a held exchange (R4: its replacement is committed from SUBMIT) is never
 * shown sold out for the unit it holds itself. The approve re-check already added the request's own units back; the
 * drawer ({@code replacementInStock}, which hides Approve) and the Returns list ({@code choose_replacement}) did not, so
 * a request whose replacement had exactly one piece looked "out of stock". Whole app as app_user.
 * <ul>
 *   <li>o1 one piece, held → drawer in stock (1 available for it), list "approve", Approve 2xx</li>
 *   <li>o2 no piece, held → still sold out everywhere and Approve 409 (its own hold invents no stock)</li>
 *   <li>o3 one piece held by ANOTHER request → this (unheld) request is sold out, the holder is not</li>
 *   <li>o4 not held (switch off) with one piece → exactly as before: in stock, "approve" (golden)</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyExchangeHoldOwnStockHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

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
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired JdbcTemplate appJdbc;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;

    JdbcTemplate pg;
    static final AtomicInteger N = new AtomicInteger();

    record T(UUID id, UUID store, UUID location, UUID returned, UUID replacement, String token) {}

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    @Test
    void h0_theAppRunsAsAppUser() {
        assertThat(appJdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("app_user");
    }

    @Test
    void o1_onePiece_held_inStockForItself_approvable() {
        T t = tenant();
        stock(t, t.replacement(), 1);
        UUID rr = request(t, true);

        Map<String, Object> item = drawerItem(t, rr);
        assertThat(item.get("replacementInStock")).isEqualTo(true);
        assertThat(((Number) item.get("replacementAvailable")).longValue()).isEqualTo(1);
        assertThat(nextStep(t, rr)).isEqualTo("approve");
        assertThat(post(t, "/api/v1/return-requests/" + rr + "/approve").getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(pg.queryForObject("SELECT status::text FROM return_requests WHERE id = ?", String.class, rr)).isEqualTo("approved");
    }

    @Test
    void o2_noPiece_held_stillSoldOut_approve409() {
        T t = tenant();
        UUID rr = request(t, true);

        Map<String, Object> item = drawerItem(t, rr);
        assertThat(item.get("replacementInStock")).isEqualTo(false);
        assertThat(((Number) item.get("replacementAvailable")).longValue()).isEqualTo(0);
        assertThat(nextStep(t, rr)).isEqualTo("choose_replacement");
        assertThat(post(t, "/api/v1/return-requests/" + rr + "/approve").getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void o3_onePieceHeldByAnotherRequest_thisOneSoldOut_holderNot() {
        T t = tenant();
        stock(t, t.replacement(), 1);
        UUID holder = request(t, true);
        UUID other = request(t, false);

        assertThat(drawerItem(t, holder).get("replacementInStock")).isEqualTo(true);
        assertThat(nextStep(t, holder)).isEqualTo("approve");
        assertThat(drawerItem(t, other).get("replacementInStock")).isEqualTo(false);
        assertThat(nextStep(t, other)).isEqualTo("choose_replacement");
        assertThat(post(t, "/api/v1/return-requests/" + other + "/approve").getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void o4_notHeld_onePiece_unchanged() {
        T t = tenant();
        stock(t, t.replacement(), 1);
        UUID rr = request(t, false);

        Map<String, Object> item = drawerItem(t, rr);
        assertThat(item.get("replacementInStock")).isEqualTo(true);
        assertThat(((Number) item.get("replacementAvailable")).longValue()).isEqualTo(1);
        assertThat(nextStep(t, rr)).isEqualTo("approve");
    }

    // ── fixture (inserted as postgres; every read / write under test goes through the app as app_user) ──

    private T tenant() {
        int n = N.incrementAndGet();
        UUID id = UUID.randomUUID(), owner = UUID.randomUUID(), store = UUID.randomUUID(), location = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled, portal_exchanges_enabled) VALUES (?, ?, ?, true, true)",
            id, "Own stock " + n, "own-stock-" + n + "-" + id.toString().substring(0, 6));
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            owner, id, "o-" + owner + "@ownstock.test");
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) VALUES (?, ?, 'shopify', ?, 'disconnected')",
            store, id, "own-stock-" + n + ".myshopify.com");
        pg.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", location, id);
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Linen Shirt', 'active')",
            product, id, store, "gid://shopify/Product/" + n);
        UUID returned = variant(id, product, "White / M", n * 10 + 1);
        UUID replacement = variant(id, product, "White / L", n * 10 + 2);
        return new T(id, store, location, returned, replacement, jwt.issueAccessToken(owner, id, "owner"));
    }

    private UUID variant(UUID tenant, UUID product, String title, int gid) {
        UUID v = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, ?, ?)",
            v, tenant, product, "gid://shopify/ProductVariant/" + gid, title, "SKU-" + v.toString().substring(0, 6));
        return v;
    }

    private void stock(T t, UUID variant, int count) {
        for (int i = 0; i < count; i++) {
            String id = UlidGenerator.generate();
            pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'available'::piece_status, ?)",
                id, t.id(), variant, "PC-" + id, id, t.location());
        }
    }

    /** A requested exchange of the order's untracked line → {@code t.replacement()}; R4-held or not. */
    private UUID request(T t, boolean held) {
        UUID order = pg.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at, customer_name, customer_phone, pii_source) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, 'cod'::order_payment_method, now(), 'Mona', '01055550001', 'bosta') RETURNING id",
            UUID.class, t.id(), t.store(), "gid://shopify/Order/" + UUID.randomUUID(), "#" + (9000 + N.incrementAndGet()));
        pg.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, delivered_at) " +
            "VALUES (?, ?, 'bosta', ?, 'delivered'::shipment_internal_state, 'forward', now() - interval '1 day')",
            t.id(), order, String.valueOf(1_000_000_000L + N.incrementAndGet()));
        UUID line = pg.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 1) RETURNING id",
            UUID.class, t.id(), order, t.returned());
        String ref = "RR-" + "ABCDEFGHJKMNPQRSTUVWXYZ".charAt(N.incrementAndGet() % 23) + "XYZ" + "23456789".charAt(N.get() % 8);
        UUID rr = pg.queryForObject(
            "INSERT INTO return_requests (tenant_id, order_id, reference, type, status, shopify_exchange_hold) " +
            "VALUES (?, ?, ?, 'exchange', 'requested', ?) RETURNING id", UUID.class, t.id(), order, ref, held);
        pg.update("INSERT INTO return_request_items (tenant_id, request_id, variant_id, reason_code, order_item_id, unit_no, replacement_variant_id) " +
            "VALUES (?, ?, ?, 'wrong_size', ?, 1, ?)", t.id(), rr, t.returned(), line, t.replacement());
        return rr;
    }

    // ── HTTP ────────────────────────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> drawerItem(T t, UUID rr) {
        ResponseEntity<Object> r = exchange(t, HttpMethod.GET, "/api/v1/return-requests/" + rr);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) r.getBody()).get("items");
        assertThat(items).hasSize(1);
        return items.get(0);
    }

    @SuppressWarnings("unchecked")
    private String nextStep(T t, UUID rr) {
        ResponseEntity<Object> r = exchange(t, HttpMethod.GET, "/api/v1/returns-exchanges?limit=100");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) r.getBody()).get("items");
        return items.stream().filter(m -> rr.toString().equals(m.get("id"))).findFirst()
            .map(m -> (String) m.get("nextStep")).orElseThrow();
    }

    private ResponseEntity<Object> post(T t, String path) { return exchange(t, HttpMethod.POST, path); }

    private ResponseEntity<Object> exchange(T t, HttpMethod method, String path) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t.token());
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(method == HttpMethod.GET ? null : "{}", h), Object.class);
    }
}
