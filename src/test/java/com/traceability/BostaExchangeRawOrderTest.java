package com.traceability;

import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaWebhookJob;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.UlidGenerator;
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
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 2026-12-03 — the exchange leg repair read the wrong stored payload (prod 7691061285, Dolt.eg): newerRaw compared
 * Bosta's JS-date updatedAt as text ("Sat Nov 21 …" < "Thu Nov 05 …"), picked the exchanges snapshot of 5 Nov
 * (code 10) over the leg's own 21 Nov on-hold payload (code 105), reported bosta=10 with no on-hold note, and on apply
 * wrote that snapshot over shipments.raw and provider_state.
 *
 * <ul>
 *   <li>r1  restore with the exact prod pair: bosta=105 + on-hold note; apply changes internal_state only — raw and
 *           provider_state byte-equal, no piece write, no Step-5a claim (fix a)</li>
 *   <li>r1b restore when the exchanges snapshot really is newer: still the leg's own payload, never the snapshot (fix a)</li>
 *   <li>r3  created-leg advance, shipments payload older than the snapshot: the real newer one is read (fix b)</li>
 * </ul>
 * No Bosta call in any of them (the repair reads stored payloads only).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BostaExchangeRawOrderTest {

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

    /** prod 7691061285 shipments.raw before the 2026-12-03 13:08 repair. */
    static final String PROD_SHIP_RAW = """
        {"_id":"rawfix-%1$s","trackingNumber":"%1$s",
         "type":{"code":30,"value":"Exchange"},
         "state":{"code":105,"value":"On hold",
                  "exception":[{"code":24,"reason":"Business refused to receive the shipment.","attemptType":"return"}]},
         "updatedAt":"Sat Nov 21 2026 21:45:25 GMT+0000 (Coordinated Universal Time)",
         "timeline":[
           {"value":"new","code":10,"done":true,"date":"2026-11-05T14:16:56.923Z"},
           {"value":"picked_up","code":21,"done":true,"date":"2026-11-07T10:12:00.000Z"},
           {"value":"in_transit","code":30,"done":true,"date":"2026-11-10T09:30:00.000Z"},
           {"value":"out_for_exchange","code":41,"done":true,"date":"2026-11-08T11:00:00.000Z"},
           {"value":"on_hold","code":105,"done":true,"date":"2026-11-21T21:45:25.933Z"},
           {"value":"exchanged_returned","code":46,"done":false}]}
        """;

    /** prod 7691061285 exchanges.raw — the snapshot taken when the exchange row was made (5 Nov). */
    static final String PROD_EX_RAW = """
        {"_id":"rawfix-%1$s","trackingNumber":"%1$s",
         "type":{"code":30,"value":"Exchange"},
         "state":{"code":10,"value":"Pickup requested"},
         "updatedAt":"%2$s",
         "timeline":[
           {"value":"new","code":10,"done":true,"date":"2026-11-05T14:16:56.923Z"},
           {"value":"picked_up","code":21,"done":false},
           {"value":"in_transit","code":30,"done":false},
           {"value":"out_for_exchange","code":41,"done":false},
           {"value":"out_for_return","code":41,"done":false},
           {"value":"exchanged_returned","code":46,"done":false}]}
        """;
    static final String EX_5_NOV = "Thu Nov 05 2026 14:16:58 GMT+0000 (Coordinated Universal Time)";

    @MockBean JobScheduler         jobScheduler;
    @MockBean ShopifyGateway       shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean BostaGateway         bostaGateway;

    @Autowired JdbcTemplate    jdbc;
    @Autowired BostaWebhookJob webhookJob;

    UUID tenantId, storeId, variantId, mainLoc;

    @BeforeAll
    void setup() {
        tenantId = UUID.randomUUID(); storeId = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Raw Order Tenant')", tenantId);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, access_token_scopes) " +
            "VALUES (?, ?, 'raw-order.myshopify.com', 'connected', 'idle', 'read_orders,write_inventory')", storeId, tenantId);
        UUID productId = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, 'gid://shopify/Product/9301', 'Linen Set', 'active')",
            productId, tenantId, storeId);
        variantId = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, 'gid://shopify/ProductVariant/9301', 'Beige / M', 'LIN-B-M')",
            variantId, tenantId, productId);
        mainLoc = UUID.randomUUID();
        jdbc.update("INSERT INTO locations (id, tenant_id, name, shopify_location_id, shopify_sync_status, is_fulfillment) " +
            "VALUES (?, ?, 'Main Warehouse', 'gid://shopify/Location/9301', 'linked', true)", mainLoc, tenantId);
    }

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        UUID t = tenantId;
        jdbc.update("DELETE FROM shopify_inventory_adjustments WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM piece_events WHERE tenant_id = ?", t);
        jdbc.update("UPDATE exchanges SET outbound_order_id = NULL WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM exchanges WHERE tenant_id = ?", t);
        jdbc.update("UPDATE pieces SET current_order_id = NULL WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM allocations WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM pieces WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shipment_status_history WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shipments WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM order_items WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM orders WHERE tenant_id = ?", t);
    }

    @Test
    void r1_restore_prodPair_ownPayload_bosta105_onHoldNote_onlyInternalStateChanges() {
        Leg l = regressedLeg(EX_5_NOV);
        String rawBefore = jdbc.queryForObject("SELECT raw::text FROM shipments WHERE id = ?", String.class, l.shipment());
        int eventsBefore = pieceEvents(l.piece());

        BostaWebhookJob.LegRepair dry = repair(l.tn(), false);
        assertThat(dry.verdict()).isEqualTo("WOULD_RESTORE_DELIVERED");
        assertThat(dry.bostaCode()).isEqualTo(105);
        assertThat(dry.detail()).contains("on hold at Bosta");

        BostaWebhookJob.LegRepair applied = repair(l.tn(), true);
        assertThat(applied.verdict()).isEqualTo("RESTORED_DELIVERED");
        assertThat(applied.bostaCode()).isEqualTo(105);
        assertThat(applied.detail()).contains("on hold at Bosta");
        assertThat(jdbc.queryForObject("SELECT internal_state::text FROM shipments WHERE id = ?", String.class, l.shipment()))
            .isEqualTo("delivered");
        assertThat(jdbc.queryForObject("SELECT provider_state FROM shipments WHERE id = ?", Integer.class, l.shipment()))
            .as("provider_state left as it was").isEqualTo(24);
        assertThat(jdbc.queryForObject("SELECT raw::text FROM shipments WHERE id = ?", String.class, l.shipment()))
            .as("shipments.raw left byte-equal").isEqualTo(rawBefore);
        assertThat(pieceEvents(l.piece())).as("no piece write").isEqualTo(eventsBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE trigger_type = 'exchange_dispatch'",
            Integer.class)).as("no Step-5a claim").isZero();
        verify(bostaGateway, never()).fetchDelivery(anyString(), anyString());
    }

    @Test
    void r1b_restore_exchangesSnapshotReallyNewer_stillTheLegsOwnPayload() {
        Leg l = regressedLeg("2026-11-30T08:00:00.000Z");   // a snapshot dated after the leg's payload
        String rawBefore = jdbc.queryForObject("SELECT raw::text FROM shipments WHERE id = ?", String.class, l.shipment());

        assertThat(repair(l.tn(), false).bostaCode()).isEqualTo(105);
        BostaWebhookJob.LegRepair applied = repair(l.tn(), true);
        assertThat(applied.verdict()).isEqualTo("RESTORED_DELIVERED");
        assertThat(jdbc.queryForObject("SELECT raw::text FROM shipments WHERE id = ?", String.class, l.shipment()))
            .isEqualTo(rawBefore);
        assertThat(jdbc.queryForObject("SELECT provider_state FROM shipments WHERE id = ?", Integer.class, l.shipment()))
            .isEqualTo(24);
    }

    @Test
    void r3_createdLegAdvance_shipmentsPayloadOlder_readsTheRealNewerSnapshot() {
        String tn = tracking();
        UUID orderId = order(tn);
        // Leg still 'created', its stored payload Bosta's 5 Nov "Pickup requested"; the exchanges snapshot is 7 Nov,
        // picked up. As text "Thu…" >= "Sat…" and the older payload won (PICKUP_REQUESTED).
        String shipRaw = PROD_EX_RAW.formatted(tn, EX_5_NOV);
        String exRaw = """
            {"trackingNumber":"%s","type":{"code":30,"value":"Exchange"},
             "state":{"code":21,"value":"Picked up"},
             "updatedAt":"Sat Nov 07 2026 10:12:00 GMT+0000 (Coordinated Universal Time)",
             "timeline":[{"value":"new","code":10,"done":true,"date":"2026-11-05T14:16:56.923Z"},
                         {"value":"picked_up","code":21,"done":true,"date":"2026-11-07T10:12:00.000Z"},
                         {"value":"in_transit","code":30,"done":false}]}
            """.formatted(tn);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, provider_state, raw) " +
            "VALUES (?, ?, 'bosta', ?, 'created'::shipment_internal_state, 'forward', 10, ?::jsonb)", tenantId, orderId, tn, shipRaw);
        jdbc.update("INSERT INTO exchanges (tenant_id, tracking_number, status, outbound_order_id, outbound_variant_id, raw) " +
            "VALUES (?, ?, 'matched', ?, ?, ?::jsonb)", tenantId, tn, orderId, variantId, exRaw);

        BostaWebhookJob.LegRepair dry = repair(tn, false);
        assertThat(dry.verdict()).isEqualTo("WOULD_ADVANCE");
        assertThat(dry.state()).isEqualTo("with_courier");
        assertThat(dry.bostaCode()).isEqualTo(21);
        assertThat(repair(tn, true).verdict()).isEqualTo("ADVANCED");
        assertThat(jdbc.queryForObject("SELECT internal_state::text FROM shipments WHERE tracking_number = ?", String.class, tn))
            .isEqualTo("with_courier");
        verify(bostaGateway, never()).fetchDelivery(anyString(), anyString());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────────

    record Leg(String tn, UUID shipment, String piece) {}

    /** prod 7691061285 before the repair: delivered 10 Nov, back to with_courier 11 Nov (ps 24), piece delivered. */
    private Leg regressedLeg(String exchangesUpdatedAt) {
        String tn = tracking();
        UUID orderId = order(tn);
        UUID item = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
            item, tenantId, orderId, variantId);
        UUID shipment = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, provider_state, raw) " +
            "VALUES (?, ?, 'bosta', ?, 'with_courier'::shipment_internal_state, 'forward', 24, ?::jsonb) RETURNING id",
            UUID.class, tenantId, orderId, tn, PROD_SHIP_RAW.formatted(tn));
        jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, provider_state, occurred_at) " +
            "VALUES (?, ?, 'delivered', 47, '2026-11-10T16:45:17+02')", tenantId, shipment);
        jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, provider_state, occurred_at) " +
            "VALUES (?, ?, 'with_courier', 24, '2026-11-11T16:23:35+02')", tenantId, shipment);
        jdbc.update("INSERT INTO exchanges (tenant_id, tracking_number, status, outbound_order_id, outbound_variant_id, raw) " +
            "VALUES (?, ?, 'matched', ?, ?, ?::jsonb)", tenantId, tn, orderId, variantId, PROD_EX_RAW.formatted(tn, exchangesUpdatedAt));
        String piece = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, current_order_id) " +
            "VALUES (?, ?, ?, ?, 'R' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'delivered'::piece_status, ?, ?)",
            piece, tenantId, variantId, "PC-" + piece, piece, mainLoc, orderId);
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", tenantId, item, piece);
        return new Leg(tn, shipment, piece);
    }

    private UUID order(String tn) {
        return jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'awaiting_pickup'::order_status, now()) RETURNING id",
            UUID.class, tenantId, storeId, "internal:exchange:" + tn, "EXC-" + tn);
    }

    private BostaWebhookJob.LegRepair repair(String tn, boolean apply) {
        return TenantContext.runAs(tenantId, () -> webhookJob.repairExchangeLeg(tenantId, tn, apply));
    }

    private static String tracking() {
        return String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
    }

    private int pieceEvents(String piece) {
        return jdbc.queryForObject("SELECT count(*) FROM piece_events WHERE piece_id = ?", Integer.class, piece);
    }
}
