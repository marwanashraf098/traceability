package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyWebhookProcessorJob;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Packed orders that were cancelled, or whose Bosta waybill was deleted (ClickUp 123ru7v3m7g, approved 2026-11-30).
 * Fixtures are prod-shaped: storm-eg #3290 (Shopify-cancelled, voided, waybill deleted in Bosta), Tirenti #1414
 * (Shopify-cancelled, live 'created' waybill), hs-sparkle #3172 (not cancelled, waybill deleted) — two pieces
 * awaiting_pickup on packed allocations, bare 10-digit tracking numbers, the label scanned as "N-07-<tn>".
 *
 * Cancel flag (slice 2):
 *   k1 — Traced's Cancel on an awaiting_pickup order with packed pieces flags it (cancel_requested), never 'cancelled'
 *   k2 — Shopify's orders/cancelled webhook does the same
 *   k3 — guided per-piece unpack takes an awaiting_pickup piece; the last one cancels the order
 *   k4 — guided per-piece unpack of a pre-fix stuck order (status 'cancelled', pieces still packed)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CancelledPackedOrdersTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate           rest;
    @Autowired JdbcTemplate               jdbc;
    @Autowired JwtService                 jwt;
    @Autowired ShopifyWebhookProcessorJob processorJob;
    @MockBean  BostaGateway               bostaGateway;
    @MockBean  ShopifyGateway             shopifyGateway;
    @MockBean  JobScheduler               jobScheduler;

    /** Shopify's REST order after a cancel before the courier took it (shape of prod #3290). */
    static String cancelledRaw(String gid, String number) {
        return "{\"id\": " + gid.substring(gid.lastIndexOf('/') + 1) + ", \"admin_graphql_api_id\": \"" + gid + "\", " +
               "\"name\": \"" + number + "\", \"cancelled_at\": \"2026-11-26T15:19:30+02:00\", \"cancel_reason\": \"customer\", " +
               "\"financial_status\": \"voided\", \"fulfillment_status\": \"fulfilled\", " +
               "\"updated_at\": \"2026-11-26T15:19:31+02:00\", \"line_items\": []}";
    }

    final class Shop {
        final PackFixtures f;
        final UUID manager, worker;
        final String managerToken, workerToken;
        final UUID variantA, variantB;
        Shop(String name) {
            f = new PackFixtures(jdbc, name);
            jdbc.update("UPDATE locations SET is_fulfillment = true WHERE id = ?", f.location);
            manager = f.user("Mona", "manager");
            worker = f.user("Ahmed", "worker");
            managerToken = jwt.issueAccessToken(manager, f.tenant, "manager");
            workerToken = jwt.issueAccessToken(worker, f.tenant, "worker");
            variantA = f.variant("Hoodie 2270", "2270-" + name, null);
            variantB = f.variant("Jogger 2402", "2402-" + name, null);
        }

        /** Packed in waybill mode: status awaiting_pickup, two pieces awaiting_pickup on packed allocations,
         *  a 'created' Bosta forward leg with a bare numeric tracking number, a 'pack' event per piece. */
        Order awaitingPickup(String number) {
            String gid = "gid://shopify/Order/" + (6_000_000_000L + Math.abs(number.hashCode() % 1_000_000));
            UUID id = f.orderWith(number, "awaiting_pickup", 4, gid);
            String tn = f.forward(id);
            String a = packedPiece(id, variantA), b = packedPiece(id, variantB);
            return new Order(id, gid, tn, a, b);
        }

        private String packedPiece(UUID orderId, UUID variant) {
            String code = f.piece(variant, worker);
            String pieceId = f.pieceId(code);
            UUID item = jdbc.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) " +
                "VALUES (?, ?, ?, 1) RETURNING id", UUID.class, f.tenant, orderId, variant);
            jdbc.update("UPDATE pieces SET status = 'awaiting_pickup' WHERE id = ?", pieceId);
            jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status, allocated_by, allocated_at) " +
                "VALUES (?, ?, ?, 'packed', ?, now() - interval '4 days')", f.tenant, item, pieceId, worker);
            jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, actor_user_id, order_id, from_status, to_status) " +
                "VALUES (?, ?, 'pack', ?, ?, 'reserved', 'awaiting_pickup')", f.tenant, pieceId, worker, orderId);
            return code;
        }

        /** How the pre-fix awaiting_pickup cancel left prod #3290 / #1414: status 'cancelled', pieces still packed. */
        Order stuckCancelled(String number) {
            Order o = awaitingPickup(number);
            jdbc.update("UPDATE orders SET status = 'cancelled', raw = ?::jsonb WHERE id = ?", cancelledRaw(o.gid(), number), o.id());
            return o;
        }
    }

    record Order(UUID id, String gid, String tracking, String pieceA, String pieceB) {}

    @BeforeEach
    void resetMocks() { reset(bostaGateway, shopifyGateway); }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── cancel flag (slice 2) ────────────────────────────────────────────────

    @Test
    void k1_tracedCancel_awaitingPickupWithPackedPieces_isFlagged_notCancelled() {
        Shop s = new Shop("K1");
        Order o = s.awaitingPickup("#1414");
        ResponseEntity<Map> r = call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/cancel", Map.of());
        assertThat(r.getBody().get("status")).as(String.valueOf(r.getBody())).isEqualTo("cancel_requested");
        assertFlagged(s, o);
        verifyNoInteractions(shopifyGateway, bostaGateway);
    }

    @Test
    void k2_shopifyCancelWebhook_awaitingPickupWithPackedPieces_isFlagged_notCancelled() {
        Shop s = new Shop("K2");
        Order o = s.awaitingPickup("#3290");
        String shop = jdbc.queryForObject("SELECT shop_domain FROM stores WHERE id = ?", String.class, s.f.store);
        UUID event = jdbc.queryForObject(
            "INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw) " +
            "VALUES (?, 'orders/cancelled', ?, ?, ?::jsonb) RETURNING id",
            UUID.class, s.f.tenant, shop, UUID.randomUUID().toString(), cancelledRaw(o.gid(), "#3290"));
        processorJob.process(event, s.f.tenant);
        assertThat(jdbc.queryForObject("SELECT process_error FROM shopify_webhook_events WHERE id = ?", String.class, event))
            .isNull();
        assertFlagged(s, o);
    }

    @Test
    void k3_guidedUnpack_awaitingPickupPieces_lastOneCancelsTheOrder() {
        Shop s = new Shop("K3");
        Order o = s.awaitingPickup("#K3");
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/cancel", Map.of());
        unpackPiece(s, o, o.pieceA(), false);
        assertThat(status(o.id())).isEqualTo("awaiting_pickup");
        unpackPiece(s, o, o.pieceB(), true);
        assertThat(status(o.id())).isEqualTo("cancelled");
        assertThat(pieceStatus(s, o.pieceA())).isEqualTo("available");
        assertThat(pieceStatus(s, o.pieceB())).isEqualTo("available");
        assertThat(jdbc.queryForList("SELECT from_status::text FROM piece_events WHERE order_id = ? AND event_type = 'unpacked'",
            String.class, o.id())).containsExactly("awaiting_pickup", "awaiting_pickup");
    }

    @Test
    void k4_guidedUnpack_preFixStuckCancelledOrder() {
        Shop s = new Shop("K4");
        Order o = s.stuckCancelled("#K4");
        unpackPiece(s, o, o.pieceA(), false);
        unpackPiece(s, o, o.pieceB(), true);
        assertThat(status(o.id())).isEqualTo("cancelled");
        assertThat(pieceStatus(s, o.pieceB())).isEqualTo("available");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void assertFlagged(Shop s, Order o) {
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT status::text AS status, cancel_requested_at FROM orders WHERE id = ?", o.id());
        assertThat(row.get("status")).as("never straight to cancelled while pieces are packed").isEqualTo("awaiting_pickup");
        assertThat(row.get("cancel_requested_at")).isNotNull();
        assertThat(pieceStatus(s, o.pieceA())).isEqualTo("awaiting_pickup");
        assertThat(pieceStatus(s, o.pieceB())).isEqualTo("awaiting_pickup");
        assertThat(count("SELECT COUNT(*) FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id " +
                         "WHERE oi.order_id = ? AND a.status = 'packed'", o.id())).isEqualTo(2);
    }

    @SuppressWarnings("unchecked")
    private void unpackPiece(Shop s, Order o, String code, boolean last) {
        ResponseEntity<Map> r = call(s.managerToken, HttpMethod.POST,
            "/api/v1/fulfill/" + o.id() + "/unpack/" + s.f.pieceId(code), Map.of());
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("cancelled")).isEqualTo(last);
    }

    ResponseEntity<Map> call(String token, HttpMethod method, String path, Object body) {
        return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, headers(token)), Map.class);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    List<Map<String, Object>> getList(String token, String path) {
        ResponseEntity<List> r = rest.exchange("http://localhost:" + port + path, HttpMethod.GET,
            new HttpEntity<>(headers(token)), List.class);
        assertThat(r.getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody();
    }

    static HttpHeaders headers(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    String status(UUID orderId) {
        return jdbc.queryForObject("SELECT status::text FROM orders WHERE id = ?", String.class, orderId);
    }

    String pieceStatus(Shop s, String shortCode) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, s.f.pieceId(shortCode));
    }

    int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }
}
