package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.UlidGenerator;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 123ru7v2cc0 commit 2 — the writers that recorded no location on their piece event now record one (app_user, real
 * HTTP). Old NULL rows are never backfilled.
 *
 *   e1  Scan returns with NO location: the return_received event AND pieces.current_location_id → the main warehouse
 *   e2  Lookup Found it (lost → available): the event records the piece's location
 *   e3  Lookup Not sold (sold → available): the event records the piece's location
 *   e4  Found it on a piece with NO current location falls back to the main warehouse
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PieceEventLocationAppUserTest {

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

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("traced.catalog-backfill.enabled", () -> "false");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService       jwt;
    @MockBean  ShopifyGateway   shopify;
    @MockBean  BostaGateway     bosta;
    @MockBean  JobScheduler     jobScheduler;
    @MockBean  ShopifyTokenProvider tokens;

    JdbcTemplate owner;

    record Tenant(UUID id, UUID location, UUID owner, UUID variant, UUID otherVariant, UUID store) {}

    @BeforeAll
    void setUp() {
        owner = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @Test
    void e1_returnScan_noLocation_landsAtTheMainWarehouse() {
        Tenant t = tenant("e1");
        String piece = returningPiece(t);
        String rs = (String) call(t, HttpMethod.POST, "/api/v1/returns/sessions", Map.of()).get("sessionId");
        Map<String, Object> body = new HashMap<>();
        body.put("scan", "PC-" + piece);
        body.put("locationId", null);
        call(t, HttpMethod.POST, "/api/v1/returns/sessions/" + rs + "/scan", body);

        assertThat(eventLocation(piece, "return_received")).as("e1: the event").isEqualTo(t.location());
        assertThat(owner.queryForObject("SELECT current_location_id FROM pieces WHERE id = ?", UUID.class, piece))
            .as("e1: the piece").isEqualTo(t.location());
    }

    @Test
    void e2_foundIt_recordsThePiecesLocation() {
        Tenant t = tenant("e2");
        String piece = piece(t, "available");
        post(t, "/api/v1/pieces/" + piece + "/adjust", Map.of("toStatus", "lost", "reason", "cycle_count_missing"));
        post(t, "/api/v1/pieces/" + piece + "/adjust", Map.of("toStatus", "available", "reason", "other", "note", "found"));
        assertThat(owner.queryForObject("SELECT location_id FROM piece_events WHERE piece_id = ? AND from_status = 'lost' " +
            "AND to_status = 'available'", UUID.class, piece)).as("e2").isEqualTo(t.location());
        assertThat(owner.queryForObject("SELECT location_id FROM piece_events WHERE piece_id = ? AND to_status = 'lost'",
            UUID.class, piece)).as("e2: other adjustments unchanged (no location)").isNull();
    }

    @Test
    void e3_notSold_recordsThePiecesLocation() {
        Tenant t = tenant("e3");
        String piece = piece(t, "available");
        post(t, "/api/v1/pieces/" + piece + "/sold", Map.of());
        post(t, "/api/v1/pieces/" + piece + "/not-sold", Map.of());
        assertThat(eventLocation(piece, "not_sold")).as("e3").isEqualTo(t.location());
    }

    @Test
    void e4_foundIt_noCurrentLocation_fallsBackToMain() {
        Tenant t = tenant("e4");
        String piece = piece(t, "lost");
        owner.update("UPDATE pieces SET current_location_id = NULL WHERE id = ?", piece);
        post(t, "/api/v1/pieces/" + piece + "/adjust", Map.of("toStatus", "available", "reason", "other", "note", "found"));
        assertThat(owner.queryForObject("SELECT location_id FROM piece_events WHERE piece_id = ? AND from_status = 'lost' " +
            "AND to_status = 'available'", UUID.class, piece)).as("e4").isEqualTo(t.location());
    }

    private UUID eventLocation(String piece, String eventType) {
        return owner.queryForObject("SELECT location_id FROM piece_events WHERE piece_id = ? AND event_type = ? " +
            "ORDER BY created_at DESC, id DESC LIMIT 1", UUID.class, piece, eventType);
    }

    // ── helpers (same fixtures as StockTakeMovedDuringCountTest) ─────────────

    /** A piece coming back (RTO, return_in_transit) on its own order, packed allocation, no current location. */
    private String returningPiece(Tenant t) {
        UUID order = owner.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, customer_name, customer_phone, payment_method, placed_at) " +
            "VALUES (?, ?, ?, ?, 'returning'::order_status, 'Buyer', '01000000001', 'cod', now()) RETURNING id",
            UUID.class, t.id(), t.store(), "EXT-" + UUID.randomUUID(), "#" + (10000 + new java.util.Random().nextInt(89999)));
        owner.update("INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state) VALUES (?, ?, ?, ?, 'returning'::shipment_internal_state)",
            UUID.randomUUID(), t.id(), order, String.valueOf(9_000_000_000L + new java.util.Random().nextInt(999_999_999)));
        String id = UlidGenerator.generate();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, last_event_at) " +
            "VALUES (?, ?, ?, ?, 'M' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'return_in_transit', ?, now())",
            id, t.id(), t.variant(), "PC-" + id, id, order);
        UUID item = UUID.randomUUID();
        owner.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)", item, t.id(), order, t.variant());
        owner.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", t.id(), item, id);
        return id;
    }

    private void post(Tenant t, String path, Map<String, Object> body) {
        ResponseEntity<String> r = rest.exchange(url(path), HttpMethod.POST, new HttpEntity<>(body, headers(t)), String.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as(path + " → " + r.getBody()).isTrue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(Tenant t, HttpMethod method, String path, Object body) {
        ResponseEntity<Map> r = rest.exchange(url(path), method, new HttpEntity<>(body, headers(t)), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as(path + " → " + r.getBody()).isTrue();
        return r.getBody() == null ? Map.of() : r.getBody();
    }

    private String piece(Tenant t, String status) {
        String id = UlidGenerator.generate();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                     "VALUES (?, ?, ?, ?, 'K' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), ?::piece_status, ?)",
            id, t.id(), t.variant(), "PC-" + id, id, status, t.location());
        return id;
    }

    private Tenant tenant(String tag) {
        UUID id = UUID.randomUUID(), loc = UUID.randomUUID(), store = UUID.randomUUID();
        UUID product = UUID.randomUUID(), variant = UUID.randomUUID(), other = UUID.randomUUID(), user = UUID.randomUUID();
        owner.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Moved " + tag);
        owner.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
                     "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", loc, id, "gid://shopify/Location/" + loc);
        owner.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) " +
                     "VALUES (?, ?, ?, ?, 'h', 'owner'::user_role, true)", user, id, "Owner " + tag, tag + "-" + user + "@test.local");
        owner.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes, last_sync_at) " +
                     "VALUES (?, ?, 'shopify', ?, 'connected', 'idle', 'read_products,write_inventory', now())",
            store, id, "moved-" + store + ".myshopify.com");
        owner.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Moved Product', 'active')",
            product, id, store, "gid://shopify/Product/" + product);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'Blue / M', ?)",
            variant, id, product, "gid://shopify/ProductVariant/" + variant, "MV-" + tag);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'Red / L', ?)",
            other, id, product, "gid://shopify/ProductVariant/" + other, "MV2-" + tag);
        return new Tenant(id, loc, user, variant, other, store);
    }

    private HttpHeaders headers(Tenant t) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(jwt.issueAccessToken(t.owner(), t.id(), "owner"));
        return h;
    }

    private String url(String path) { return "http://localhost:" + port + path; }
}
