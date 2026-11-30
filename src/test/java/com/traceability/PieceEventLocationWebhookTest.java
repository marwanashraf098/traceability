package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.integrations.bosta.BostaDelivery;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaWebhookJob;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * 123ru7v2cc0 commit 2 — a Bosta courier update that brings a piece back (with_courier → return_pending_inspection,
 * event courier_update) records where it lands: the piece's current location, else the main warehouse. Every other
 * courier state still records no location. Fixture shape: RtoRouteAssignedTest r3.
 *
 *   w1  piece with no current location → the event records the main warehouse
 *   w2  piece at a location → the event records that location
 *   w3  a forward courier state (packed → with_courier) still records no location (unchanged)
 */
@SpringBootTest
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PieceEventLocationWebhookTest {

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
        r.add("bosta.backfill.inter-fetch-delay-ms", () -> "0");
        r.add("bosta.poll.inter-fetch-delay-ms",     () -> "0");
    }

    private static final String SEND = "SEND";
    private static final String RTO  = "RETURN TO ORIGIN";

    @Autowired JdbcTemplate      jdbc;
    @Autowired ObjectMapper      mapper;
    @Autowired EncryptionService encryptionService;
    @Autowired BostaWebhookJob   webhookJob;
    @MockBean  BostaGateway      bostaGateway;
    @MockBean  JobScheduler      jobScheduler;

    private UUID tenantId, storeId, variantId, mainId, otherId;
    private int clock, pieceSeq;

    @BeforeAll
    void fixtures() {
        tenantId = UUID.randomUUID(); storeId = UUID.randomUUID(); variantId = UUID.randomUUID();
        mainId = UUID.randomUUID(); otherId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'EventLocTenant')", tenantId);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Owner', 'evloc_owner@test.local', 'h', 'owner')", UUID.randomUUID(), tenantId);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", mainId, tenantId);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Shop', false)", otherId, tenantId);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'evloc-test.myshopify.com', 'disconnected')", storeId, tenantId);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'EVLOC-PROD', 'P', 'active')", productId, tenantId, storeId);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title) " +
                    "VALUES (?, ?, ?, 'EVLOC-VAR', 'V')", variantId, tenantId, productId);
        jdbc.update("INSERT INTO courier_accounts (tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
                    "VALUES (?, 'bosta', ?, 'hash', 'active')", tenantId, encryptionService.encrypt("evloc-key"));
    }

    @BeforeEach
    void cleanup() {
        jdbc.execute("DELETE FROM shipment_status_history");
        jdbc.execute("DELETE FROM unlinked_bosta_deliveries");
        jdbc.execute("DELETE FROM piece_events");
        jdbc.execute("DELETE FROM allocations");
        jdbc.execute("DELETE FROM pieces");
        jdbc.execute("DELETE FROM shipments");
        jdbc.execute("DELETE FROM order_items");
        jdbc.execute("DELETE FROM orders");
        jdbc.execute("DELETE FROM webhook_events");
        reset(bostaGateway);
    }

    @AfterEach
    void clearTenant() { TenantContext.clear(); }

    @Test
    void w1_courierBringsBack_noCurrentLocation_recordsMain() {
        String piece = returnedBy("7301550434", "2001", null);
        assertThat(eventLocation(piece)).as("w1").isEqualTo(mainId);
    }

    @Test
    void w2_courierBringsBack_recordsThePiecesLocation() {
        String piece = returnedBy("7301550435", "2002", otherId);
        assertThat(eventLocation(piece)).as("w2").isEqualTo(otherId);
    }

    @Test
    void w3_forwardCourierState_stillRecordsNoLocation() {
        String tn = "7301550436";
        UUID orderId = createOrder("2003");
        String piece = addPiece(orderId, null);
        deliver(tn, "2003", 10, SEND);
        deliver(tn, "2003", 21, SEND);
        assertThat(pieceStatus(piece)).isEqualTo("with_courier");
        assertThat(jdbc.queryForObject("SELECT location_id FROM piece_events WHERE piece_id = ? AND event_type = 'courier_update' " +
            "AND to_status = 'with_courier'", UUID.class, piece)).as("w3").isNull();
    }

    /** RtoRouteAssignedTest r3's sequence: SEND 10 → 21 → 24, RTO 24 → 20 → 46 → piece return_pending_inspection. */
    private String returnedBy(String tn, String ref, UUID currentLocation) {
        UUID orderId = createOrder(ref);
        String piece = addPiece(orderId, currentLocation);
        deliver(tn, ref, 10, SEND);
        deliver(tn, ref, 21, SEND);
        deliver(tn, ref, 24, SEND);
        deliver(tn, ref, 24, RTO);
        deliver(tn, ref, 20, RTO);
        deliver(tn, ref, 46, RTO);
        assertThat(pieceStatus(piece)).isEqualTo("return_pending_inspection");
        return piece;
    }

    private UUID eventLocation(String piece) {
        return jdbc.queryForObject("SELECT location_id FROM piece_events WHERE piece_id = ? AND event_type = 'courier_update' " +
            "AND to_status = 'return_pending_inspection'", UUID.class, piece);
    }

    private long deliver(String tn, String ref, int state, String type) {
        String updatedAt = String.format("2026-09-%02dT%02d:00:00.000Z", 20 + (clock / 24), clock % 24);
        clock++;
        ObjectNode raw = mapper.createObjectNode();
        raw.put("trackingNumber", tn);
        raw.putObject("type").put("code", RTO.equals(type) ? 20 : 10)
            .put("value", RTO.equals(type) ? "Return to Origin" : "Send");
        raw.putObject("state").put("code", state);
        raw.put("businessReference", ref);
        raw.put("updatedAt", updatedAt);
        when(bostaGateway.fetchDelivery(anyString(), eq(tn)))
            .thenReturn(new BostaDelivery(tn, state, type, 1, ref, null, raw));
        long ev = jdbc.queryForObject(
            "INSERT INTO webhook_events (source, tenant_id, topic, payload, status) " +
            "VALUES ('bosta_poll'::webhook_source, ?, 'delivery_update', ?::jsonb, 'pending') RETURNING id",
            Long.class, tenantId,
            String.format("{\"trackingNumber\":\"%s\",\"state\":%d,\"type\":\"%s\",\"updatedAt\":\"%s\"}",
                tn, state, type, updatedAt));
        webhookJob.process(ev, tenantId);
        return ev;
    }

    private UUID createOrder(String ref) {
        return jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'new'::order_status, now()) RETURNING id",
            UUID.class, tenantId, storeId, ref, "#" + ref);
    }

    private String addPiece(UUID orderId, UUID currentLocation) {
        String pieceId = "EVLOCPIECE" + String.format("%04d", ++pieceSeq);
        UUID itemId = jdbc.queryForObject(
            "INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 1) RETURNING id",
            UUID.class, tenantId, orderId, variantId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, ?, 'packed'::piece_status, ?)",
                    pieceId, tenantId, variantId, "PC-" + pieceId, "EV" + String.format("%06d", pieceSeq), currentLocation);
        jdbc.update("INSERT INTO allocations (id, tenant_id, order_item_id, piece_id, status) " +
                    "VALUES (gen_random_uuid(), ?, ?, ?, 'packed'::allocation_status)", tenantId, itemId, pieceId);
        return pieceId;
    }

    private String pieceStatus(String pieceId) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, pieceId);
    }
}
