package com.traceability;

import com.traceability.inventory.PickupSessionService;
import com.traceability.inventory.PickupSessionService.ScanOutcome;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S0 (ClickUp 123ru7v3m7g, approved 2026-11-30) — the pickup session never hands over a CANCELLED order whose
 * waybill is still live in Bosta. Fixtures shaped like prod Tirenti #1414: order cancelled in Shopify
 * (cancelled_at, financial_status voided), status 'cancelled', piece awaiting_pickup on a packed allocation,
 * newest forward leg 'created', bare 10-digit tracking number, scanned as the raw label "N-07-<tn>".
 *
 *   c1 — cancelled order, live waybill → ORDER_CANCELLED, nothing recorded, piece untouched
 *   c2 — cancel requested in Traced (cancel_requested_at, status packed) → ORDER_CANCELLED
 *   c3 — Shopify's cancelled_at on the stored order while Traced's status is still awaiting_pickup → ORDER_CANCELLED
 *   c4 — Shopify's in-flight cancel flag (shopify_cancel_requested_at) → ORDER_CANCELLED
 *   c5 — scanned, THEN cancelled, then closed: left out (reason order_cancelled, audit row), pieces stay
 *        awaiting_pickup, no history / lock; the live control in the same session is handed over as before
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PickupCancelledOrderTest {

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

    @Autowired JdbcTemplate         jdbc;
    @Autowired PickupSessionService service;
    @MockBean  JobScheduler         jobScheduler;

    private static final AtomicLong TN = new AtomicLong(1_591_247_100L);

    /** A real-shaped Shopify REST order cancelled before fulfilment reached the courier. */
    private static final String CANCELLED_RAW =
        "{\"id\": 6011234567890, \"name\": \"#1414\", \"cancelled_at\": \"2026-11-23T01:23:16+02:00\", " +
        "\"cancel_reason\": \"customer\", \"financial_status\": \"voided\", \"fulfillment_status\": \"fulfilled\", " +
        "\"updated_at\": \"2026-11-23T01:23:17+02:00\"}";

    private UUID tenantId, actorId, storeId;

    @BeforeAll
    void seed() {
        tenantId = UUID.randomUUID();
        actorId  = UUID.randomUUID();
        storeId  = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'PickupCancelledTenant')", tenantId);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Worker One', 'worker@pickup-cancelled.test', '$2a$x', 'worker')", actorId, tenantId);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'pickup-cancelled.myshopify.com', 'disconnected')", storeId, tenantId);
    }

    @Test
    void c1_cancelledOrder_liveWaybill_refused() {
        UUID s = shipment("cancelled", CANCELLED_RAW, "awaiting_pickup");
        assertRefused(s, "awaiting_pickup");
    }

    @Test
    void c2_cancelRequestedInTraced_refused() {
        UUID s = shipment("packed", "{}", "packed");
        jdbc.update("UPDATE orders SET cancel_requested_at = now() WHERE id = (SELECT order_id FROM shipments WHERE id = ?)", s);
        assertRefused(s, "packed");
    }

    @Test
    void c3_shopifyCancelledAtOnly_refused() {
        UUID s = shipment("awaiting_pickup", CANCELLED_RAW, "awaiting_pickup");
        assertRefused(s, "awaiting_pickup");
    }

    @Test
    void c4_shopifyInFlightCancelFlag_refused() {
        UUID s = shipment("awaiting_pickup", "{}", "awaiting_pickup");
        jdbc.update("UPDATE orders SET shopify_cancel_requested_at = now() WHERE id = (SELECT order_id FROM shipments WHERE id = ?)", s);
        assertRefused(s, "awaiting_pickup");
    }

    @Test
    void c5_cancelledAfterScan_leftOutAtClose_controlHandedOver() {
        UUID live = shipment("awaiting_pickup", "{}", "awaiting_pickup");
        UUID later = shipment("awaiting_pickup", "{}", "awaiting_pickup");
        UUID session = service.openSession(tenantId, actorId, LocalDate.now(), "10:00 to 13:00", null);
        assertThat(service.scan(tenantId, session, actorId, label(live)).outcome()).isEqualTo(ScanOutcome.ACCEPTED);
        assertThat(service.scan(tenantId, session, actorId, label(later)).outcome()).isEqualTo(ScanOutcome.ACCEPTED);

        // Shopify cancels the second order after its scan, before the close (the stored raw + Traced's status).
        jdbc.update("UPDATE orders SET status = 'cancelled'::order_status, raw = ?::jsonb " +
                    "WHERE id = (SELECT order_id FROM shipments WHERE id = ?)", CANCELLED_RAW, later);

        PickupSessionService.CloseResult close = service.closeSession(tenantId, session, actorId);

        assertThat(close.shipmentsClosed()).isEqualTo(1);
        assertThat(close.leftOut()).extracting(PickupSessionService.LeftOut::trackingNumber).containsExactly(tn(later));
        assertThat(close.leftOut()).extracting(PickupSessionService.LeftOut::reason).containsExactly("order_cancelled");
        assertThat(jdbc.queryForObject(
            "SELECT metadata->>'reason' FROM audit_log WHERE tenant_id = ? AND action = 'pickup_leg_left_out' " +
            "AND metadata->>'shipment_id' = ?", String.class, tenantId, later.toString())).isEqualTo("order_cancelled");

        assertThat(state(later)).isEqualTo("created");
        assertThat(historyRows(later)).isZero();
        assertThat(pieceStatus(later)).isEqualTo("awaiting_pickup");
        assertThat(jdbc.queryForList("SELECT shipment_id FROM pickup_shipments WHERE pickup_id = ?", UUID.class, session))
            .containsExactly(live);

        assertThat(state(live)).isEqualTo("with_courier");
        assertThat(historyRows(live)).isEqualTo(1);
        assertThat(pieceStatus(live)).isEqualTo("with_courier");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void assertRefused(UUID shipment, String pieceBefore) {
        UUID session = service.openSession(tenantId, actorId, LocalDate.now(), "10:00 to 13:00", null);
        PickupSessionService.ScanResult r = service.scan(tenantId, session, actorId, label(shipment));
        assertThat(r.outcome()).isEqualTo(ScanOutcome.ORDER_CANCELLED);
        assertThat(r.entry()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pickup_shipments WHERE pickup_id = ?", Integer.class, session))
            .isZero();
        assertThat(pieceStatus(shipment)).isEqualTo(pieceBefore);
        assertThat(state(shipment)).isEqualTo("created");
    }

    private UUID shipment(String orderStatus, String raw, String pieceStatus) {
        UUID productId = UUID.randomUUID(), variantId = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, ?, 'Hoodie', 'active')", productId, tenantId, storeId, "gid://shopify/Product/" + productId);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, ?, 'L', ?)", variantId, tenantId, productId, "gid://shopify/ProductVariant/" + variantId,
                    "HD-" + variantId.toString().substring(0, 8));
        UUID orderId = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at, raw) " +
            "VALUES (?, ?, ?, ?, ?::order_status, now(), ?::jsonb) RETURNING id",
            UUID.class, tenantId, storeId, "gid://shopify/Order/" + UUID.randomUUID(),
            "#" + (1400 + TN.get() % 100), orderStatus, raw);
        UUID itemId = jdbc.queryForObject(
            "INSERT INTO order_items (id, order_id, tenant_id, variant_id, quantity) " +
            "VALUES (gen_random_uuid(), ?, ?, ?, 1) RETURNING id", UUID.class, orderId, tenantId, variantId);
        UUID shipmentId = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
            "VALUES (?, ?, 'bosta', ?, 'created'::shipment_internal_state, 'forward') RETURNING id",
            UUID.class, tenantId, orderId, String.valueOf(TN.incrementAndGet()));
        String pieceId = "PC-PC-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), ?::piece_status)",
                    pieceId, tenantId, variantId, "BC-" + pieceId, pieceId, pieceStatus);
        jdbc.update("INSERT INTO allocations (piece_id, order_item_id, tenant_id, status) " +
                    "VALUES (?, ?, ?, 'packed'::allocation_status)", pieceId, itemId, tenantId);
        return shipmentId;
    }

    private String tn(UUID shipment) {
        return jdbc.queryForObject("SELECT tracking_number FROM shipments WHERE id = ?", String.class, shipment);
    }

    /** What the scanner types for a Bosta label: hub prefix + tracking number. */
    private String label(UUID shipment) { return "N-07-" + tn(shipment); }

    private String state(UUID shipment) {
        return jdbc.queryForObject("SELECT internal_state::text FROM shipments WHERE id = ?", String.class, shipment);
    }

    private int historyRows(UUID shipment) {
        return jdbc.queryForObject("SELECT count(*) FROM shipment_status_history WHERE shipment_id = ?",
            Integer.class, shipment);
    }

    private String pieceStatus(UUID shipment) {
        return jdbc.queryForObject(
            "SELECT p.status::text FROM pieces p JOIN allocations a ON a.piece_id = p.id " +
            "JOIN order_items oi ON oi.id = a.order_item_id JOIN shipments s ON s.order_id = oi.order_id " +
            "WHERE s.id = ?", String.class, shipment);
    }
}
