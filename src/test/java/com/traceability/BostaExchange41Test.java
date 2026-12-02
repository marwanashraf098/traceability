package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.integrations.bosta.BostaDelivery;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaIngestionHelper;
import com.traceability.integrations.bosta.BostaWebhookJob;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.ExceptionService;
import com.traceability.inventory.UlidGenerator;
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

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Bosta state 41 on an EXCHANGE (type 30) — ticket 2026-12-02 (D1 / D3 / D4), through the real ingest pipeline
 * (BostaIngestionHelper → webhook_events → BostaWebhookJob, Bosta's v0 GET stubbed) with prod-shaped payloads: bare
 * numeric tracking numbers, {@code type {code:30, value:"Exchange"}} and Bosta's exchange timeline template
 * (new 10 · picked_up 21 · in_transit 30 · out_for_exchange 41 · out_for_return 41 · exchanged_returned 46; the refusal
 * template has on_hold 105 in out_for_return's place).
 *
 * <ul>
 *   <li>p1 poll safety net at 41 (stored 24) → queued, leg with_courier, provider_state 41, no piece move (D1)</li>
 *   <li>p2 walk list item at 41 → queued (D1)</li>
 *   <li>p3 real Bosta webhook at 41: out_for_exchange → with_courier; out_for_return → delivered, one 5a claim (guard)</li>
 *   <li>p4 a delivered exchange leg never goes back; positive control advances (D3); the repair restores a leg that
 *       went back before D3, with no piece write and no new 5a claim</li>
 *   <li>p5 CRP (type 25) at 41 → returning, pieces untouched (guard)</li>
 *   <li>p6 on_hold → known (no unmapped note), one exchange_return_refused per shipment, no advance (D4)</li>
 *   <li>p7 SEND at 41 and SEND delivered → returned behave as before (D1 / D3 scoped to type 30)</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BostaExchange41Test {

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

    static final String SHOP_DOMAIN = "exchange-41.myshopify.com";
    static final String TRACED_GID  = "gid://shopify/Location/4141";
    static final String ITEM_GID    = "gid://shopify/InventoryItem/4142";
    static final String RAW_API_KEY = "exchange-41-key";

    /** Bosta's exchange timeline template (prod 2077313127 / 8095701738) and the refusal one (7691061285). */
    static final List<String> TEMPLATE = List.of("new", "picked_up", "in_transit", "out_for_exchange", "out_for_return", "exchanged_returned");
    static final List<String> HOLD_TEMPLATE = List.of("new", "picked_up", "in_transit", "out_for_exchange", "on_hold", "exchanged_returned");
    static final Map<String, Integer> STEP_CODE = Map.of("new", 10, "picked_up", 21, "in_transit", 30,
        "out_for_exchange", 41, "out_for_return", 41, "exchanged_returned", 46, "on_hold", 105);
    static final Instant T0 = Instant.parse("2026-11-26T12:15:00Z");

    @MockBean JobScheduler         jobScheduler;
    @MockBean ShopifyGateway       shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean BostaGateway         bostaGateway;

    @Autowired JdbcTemplate         jdbc;
    @Autowired ObjectMapper         mapper;
    @Autowired EncryptionService    encryptionService;
    @Autowired BostaWebhookJob      webhookJob;
    @Autowired BostaIngestionHelper ingestionHelper;
    @Autowired ExceptionService     exceptions;

    UUID tenantId, storeId, variantId, mainLoc;

    @BeforeAll
    void setup() {
        tenantId = UUID.randomUUID(); storeId = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Exchange 41 Tenant')", tenantId);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, access_token_scopes) " +
            "VALUES (?, ?, ?, 'connected', 'idle', 'read_orders,write_inventory,read_products,write_locations,read_locations')",
            storeId, tenantId, SHOP_DOMAIN);
        UUID productId = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, 'gid://shopify/Product/41', 'Cargo Pants', 'active')",
            productId, tenantId, storeId);
        variantId = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, 'gid://shopify/ProductVariant/4141', 'Black / 32', 'CRG-B-32')",
            variantId, tenantId, productId);
        mainLoc = UUID.randomUUID();
        jdbc.update("INSERT INTO locations (id, tenant_id, name, shopify_location_id, shopify_sync_status, is_fulfillment) " +
            "VALUES (?, ?, 'Main Warehouse', ?, 'linked', true)", mainLoc, tenantId, TRACED_GID);
        jdbc.update("INSERT INTO courier_accounts (id, tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
            "VALUES (gen_random_uuid(), ?, 'bosta', ?, 'ex41-hash', 'active')", tenantId, encryptionService.encrypt(RAW_API_KEY));
    }

    @BeforeEach
    void stubs() {
        reset(shopifyGateway, tokenProvider, bostaGateway);
        when(tokenProvider.getValidToken(any())).thenReturn("shpat-test");
        when(shopifyGateway.resolveInventoryItemId(anyString(), anyString(), anyString())).thenReturn(ITEM_GID);
    }

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        UUID t = tenantId;
        jdbc.update("DELETE FROM exception_resolutions WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shopify_inventory_adjustments WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM piece_events WHERE tenant_id = ?", t);
        jdbc.update("UPDATE exchanges SET outbound_order_id = NULL WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM exchanges WHERE tenant_id = ?", t);
        jdbc.update("UPDATE pieces SET current_order_id = NULL WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM allocations WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM pieces WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shipment_status_history WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shipments WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM webhook_events WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM unlinked_bosta_deliveries WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM order_items WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM orders WHERE tenant_id = ?", t);
    }

    // ── p1 / p2: D1 — the poll no longer drops an exchange at 41 ───────────────────────────────────────────────────

    @Test
    void p1_pollSafetyNet_storedAt24_fetchedAt41OutForExchange_queued_withCourier_noPieceMove() {
        Fixture f = exchangeOrder("with_courier", "with_courier", 24);
        int eventsBefore = pieceEvents(f.piece());

        // BostaStatusPollJob's safety net call (BostaStatusPollJob.pollTenant): the stored provider_state is passed in.
        stubFetch(f.tracking(), raw(f.tracking(), 41, "Picked up", TEMPLATE,
            done("new", 0, "picked_up", 3, "in_transit", 20, "out_for_exchange", 44), false));
        boolean queued = TenantContext.runAs(tenantId,
            () -> ingestionHelper.ingestDelivery(tenantId, RAW_API_KEY, f.tracking(), "bosta_poll", 24));
        assertThat(queued).as("a type-30 delivery at 41 is queued, not dropped as unmappable").isTrue();

        processLatest(f.tracking());
        assertThat(leg(f.tracking())).containsEntry("internal_state", "with_courier").containsEntry("provider_state", 41);
        assertThat(pieceStatus(f.piece())).isEqualTo("with_courier");
        assertThat(pieceEvents(f.piece())).as("out_for_exchange moves no piece").isEqualTo(eventsBefore);
    }

    @Test
    void p2_walkListItemAt41OnType30_queued() {
        Fixture f = exchangeOrder("with_courier", "with_courier", 24);
        ObjectNode item = raw(f.tracking(), 41, "Picked up", TEMPLATE,
            done("new", 0, "picked_up", 3, "in_transit", 20, "out_for_exchange", 44), false);
        // Before D1 the walk treated 41 on an exchange as unmappable and spent a v0 fetch on it (which guard 1 then
        // dropped); now the list item is queued as it is, with no fetch.
        stubFetch(f.tracking(), item.deepCopy());
        boolean queued = TenantContext.runAs(tenantId,
            () -> ingestionHelper.ingestListItem(tenantId, RAW_API_KEY, item, "bosta_poll"));
        assertThat(queued).isTrue();
        verify(bostaGateway, never()).fetchDelivery(anyString(), anyString());   // queued from the list item itself
        assertThat(jdbc.queryForObject("SELECT count(*) FROM webhook_events WHERE tenant_id = ? AND payload->>'trackingNumber' = ? " +
            "AND (payload->>'state')::int = 41", Integer.class, tenantId, f.tracking())).isEqualTo(1);
    }

    // ── p3: a real Bosta webhook at 41 (unchanged path) ─────────────────────────────────────────────────────────────

    @Test
    void p3_realWebhookAt41_outForExchange_withCourier_thenOutForReturn_delivered_oneDispatchClaim() throws Exception {
        Fixture f = exchangeOrder("packed", "created", null);

        stubFetch(f.tracking(), raw(f.tracking(), 41, "Picked up", TEMPLATE,
            done("new", 0, "out_for_exchange", 44), false));
        processRealWebhook(f.tracking(), 41);
        assertThat(leg(f.tracking())).containsEntry("internal_state", "with_courier").containsEntry("provider_state", 41);
        assertThat(pieceStatus(f.piece())).as("out_for_exchange moves no piece").isEqualTo("packed");

        stubFetch(f.tracking(), raw(f.tracking(), 41, "Picked up", TEMPLATE,
            done("new", 0, "out_for_exchange", 44, "out_for_return", 90), false));
        processRealWebhook(f.tracking(), 41);
        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered").containsEntry("provider_state", 41);
        assertThat(pieceStatus(f.piece())).isEqualTo("delivered");
        awaitDispatchClaim(f.piece());
        assertThat(dispatchClaims(f.piece())).as("exactly one Step-5a claim").isEqualTo(1);
    }

    // ── p4: D3 — a delivered exchange leg never goes back ───────────────────────────────────────────────────────────

    @Test
    void p4_deliveredExchangeLeg_laterEvents_staysDelivered_zeroPieceWrites() {
        Fixture f = exchangeOrder("delivered", "delivered", 41);
        int eventsBefore = pieceEvents(f.piece());
        int historyBefore = history(f.tracking());

        // (a) out_for_return lost its date (prod 1105682874) → latest dated step in_transit.
        feed(f, 24, "Received at warehouse", TEMPLATE, done("new", 0, "out_for_exchange", 44, "in_transit", 200),
            List.of("out_for_return"), false, 41);
        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered").containsEntry("provider_state", 24);
        // (b) in_transit again at 30.
        feed(f, 30, "In transit between Hubs", TEMPLATE, done("new", 0, "out_for_exchange", 44, "in_transit", 260),
            List.of(), false, 24);
        // (c) on hold after the merchant refused the returned item (prod 7691061285).
        feed(f, 105, "On hold", HOLD_TEMPLATE, done("new", 0, "out_for_exchange", 44, "in_transit", 260, "on_hold", 300),
            List.of(), true, 30);
        // (d) the settlement refresh's routed state-20 event (prod 1105682874, 25 Oct): ingestFetched, source bosta_poll.
        ObjectNode r20 = raw(f.tracking(), 20, "Route Assigned", TEMPLATE,
            done("new", 0, "out_for_exchange", 44, "in_transit", 400), false);
        BostaDelivery d20 = new BostaDelivery(f.tracking(), 20, "EXCHANGE", 1, null, null, r20);
        stubFetch(f.tracking(), r20);
        assertThat(TenantContext.runAs(tenantId, () -> ingestionHelper.ingestFetched(tenantId, d20, "bosta_poll", 105))).isTrue();
        processLatest(f.tracking());

        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered").containsEntry("provider_state", 20);
        assertThat(pieceStatus(f.piece())).isEqualTo("delivered");
        assertThat(pieceEvents(f.piece())).as("zero piece writes").isEqualTo(eventsBefore);
        assertThat(dispatchClaims(f.piece())).isZero();
        assertThat(history(f.tracking())).as("history still records what Bosta reported").isGreaterThan(historyBefore);

        // Stored-raw writers: the leg repair leaves a delivered leg alone.
        BostaWebhookJob.LegRepair r = TenantContext.runAs(tenantId, () -> webhookJob.repairExchangeLeg(tenantId, f.tracking(), true));
        assertThat(r.verdict()).isEqualTo("ALREADY_PLACED");
        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered");
    }

    @Test
    void p4_positiveControl_notDeliveredLeg_stillAdvancesNormally() {
        Fixture f = exchangeOrder("with_courier", "with_courier", 30);
        feed(f, 41, "Picked up", TEMPLATE, done("new", 0, "out_for_exchange", 44, "out_for_return", 90), List.of(), false, 30);
        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered");
        assertThat(pieceStatus(f.piece())).isEqualTo("delivered");
    }

    @Test
    void p4_repair_restoresALegThatWentBackBeforeD3_noPieceWrite_noNewDispatchClaim() {
        Fixture f = exchangeOrder("delivered", "with_courier", 24);   // prod 1105682874: went delivered → with_courier
        UUID shipmentId = (UUID) leg(f.tracking()).get("id");
        jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, provider_state, occurred_at) " +
            "VALUES (?, ?, 'delivered', 41, now() - interval '30 days')", tenantId, shipmentId);
        jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, provider_state, occurred_at) " +
            "VALUES (?, ?, 'with_courier', 24, now() - interval '20 days')", tenantId, shipmentId);
        jdbc.update("UPDATE shipments SET raw = ?::jsonb WHERE id = ?", raw(f.tracking(), 24, "Received at warehouse", TEMPLATE,
            done("new", 0, "out_for_exchange", 44, "in_transit", 200), true).toString(), shipmentId);
        int eventsBefore = pieceEvents(f.piece());

        BostaWebhookJob.LegRepair dry = TenantContext.runAs(tenantId, () -> webhookJob.repairExchangeLeg(tenantId, f.tracking(), false));
        assertThat(dry.verdict()).isEqualTo("WOULD_RESTORE_DELIVERED");
        assertThat(leg(f.tracking())).containsEntry("internal_state", "with_courier");

        BostaWebhookJob.LegRepair applied = TenantContext.runAs(tenantId, () -> webhookJob.repairExchangeLeg(tenantId, f.tracking(), true));
        assertThat(applied.verdict()).isEqualTo("RESTORED_DELIVERED");
        assertThat(applied.state()).isEqualTo("delivered");
        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered");
        assertThat(pieceEvents(f.piece())).isEqualTo(eventsBefore);
        assertThat(dispatchClaims(f.piece())).isZero();
        verify(shopifyGateway, never()).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), anyInt(), anyString(), anyString());

        // Idempotent: a second run finds nothing to restore.
        assertThat(TenantContext.runAs(tenantId, () -> webhookJob.repairExchangeLeg(tenantId, f.tracking(), true)).verdict())
            .isEqualTo("ALREADY_PLACED");
    }

    // ── p5: CRP (type 25) at 41 — return legs never move pieces ─────────────────────────────────────────────────────

    @Test
    void p5_crpAt41_returning_piecesUntouched() {
        Fixture f = exchangeOrder("delivered", "delivered", 45);   // any order with a delivered piece
        String crp = tracking();
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, provider_state) " +
            "VALUES (?, ?, 'bosta', ?, 'with_courier'::shipment_internal_state, 'return', 24)", tenantId, f.orderId(), crp);
        int eventsBefore = pieceEvents(f.piece());
        ObjectNode r = mapper.createObjectNode();
        r.put("trackingNumber", crp);
        r.putObject("type").put("code", 25).put("value", "Customer Return Pickup");
        r.putObject("state").put("code", 41).put("value", "Picked up");
        r.put("updatedAt", T0.plusSeconds(3600).toString());
        stubFetch(crp, r);
        processRealWebhook(crp, 41);
        assertThat(leg(crp)).containsEntry("internal_state", "returning").containsEntry("provider_state", 41);
        assertThat(pieceStatus(f.piece())).isEqualTo("delivered");
        assertThat(pieceEvents(f.piece())).isEqualTo(eventsBefore);
    }

    // ── p6: D4 — on_hold ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void p6_onHold_deliveredLeg_oneAlertPerShipment_dedupedOnASecondEvent_noUnmappedNote() {
        Fixture f = exchangeOrder("delivered", "delivered", 41);
        int eventsBefore = pieceEvents(f.piece());
        feed(f, 105, "On hold", HOLD_TEMPLATE, done("new", 0, "out_for_exchange", 44, "in_transit", 200, "on_hold", 300),
            List.of(), true, 41);
        assertThat(lastNote(f.tracking())).startsWith("exchange_on_hold:");
        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered").containsEntry("provider_state", 105);

        List<Map<String, Object>> alerts = refusedAlerts();
        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0)).containsEntry("severity", "HIGH")
            .containsEntry("subject_key", "exchange_return_refused:" + leg(f.tracking()).get("id"))
            .containsEntry("bosta_reason", "Business refused to receive the shipment.");
        assertThat((String) alerts.get(0).get("descriptionEn")).contains("Bosta is holding the returned item")
            .contains("Business refused to receive the shipment.");

        // A second Bosta event on hold (later updatedAt) → still one alert for the shipment.
        feed(f, 105, "On hold", HOLD_TEMPLATE, done("new", 0, "out_for_exchange", 44, "in_transit", 200, "on_hold", 360),
            List.of(), true, 24);
        assertThat(refusedAlerts()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM webhook_events WHERE tenant_id = ? AND error LIKE 'unlinked:exchange_unmapped_state%'",
            Integer.class, tenantId)).isZero();
        assertThat(pieceEvents(f.piece())).isEqualTo(eventsBefore);
    }

    @Test
    void p6_onHold_undeliveredLeg_alert_noAdvance_noPieceMove() {
        Fixture f = exchangeOrder("with_courier", "with_courier", 30);   // prod 2613051320: furthest dated step in_transit
        int eventsBefore = pieceEvents(f.piece());
        feed(f, 105, "On hold", HOLD_TEMPLATE, done("new", 0, "picked_up", 3, "out_for_exchange", 44, "in_transit", 200, "on_hold", 300),
            List.of(), true, 30);
        assertThat(lastNote(f.tracking())).startsWith("exchange_on_hold:");
        assertThat(leg(f.tracking())).containsEntry("internal_state", "with_courier");
        assertThat(pieceStatus(f.piece())).isEqualTo("with_courier");
        assertThat(pieceEvents(f.piece())).isEqualTo(eventsBefore);
        assertThat(refusedAlerts()).hasSize(1);
    }

    // ── p7: SEND unchanged ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void p7_sendAt41_andSendDeliveredThenReturned_unchanged() {
        Fixture f = order("gid://shopify/Order/" + ThreadLocalRandom.current().nextLong(1_000_000, 9_999_999), "packed", "created", null);

        stubFetch(f.tracking(), sendRaw(f.tracking(), 41, "Out for delivery", 1));
        processRealWebhook(f.tracking(), 41);
        assertThat(leg(f.tracking())).containsEntry("internal_state", "with_courier");
        assertThat(pieceStatus(f.piece())).isEqualTo("with_courier");

        // An unmappable SEND state is still refused by the poll guard (D1 is type 30 only).
        stubFetch(f.tracking(), sendRaw(f.tracking(), 999, "Made up", 2));
        assertThat(TenantContext.runAs(tenantId,
            () -> ingestionHelper.ingestDelivery(tenantId, RAW_API_KEY, f.tracking(), "bosta_poll", 41))).isFalse();

        stubFetch(f.tracking(), sendRaw(f.tracking(), 45, "Delivered", 3));
        processRealWebhook(f.tracking(), 45);
        assertThat(leg(f.tracking())).containsEntry("internal_state", "delivered");

        // A SEND is not frozen at delivered (D3 is type 30 only): 46 still returns it, and the piece comes back.
        stubFetch(f.tracking(), sendRaw(f.tracking(), 46, "Returned to business", 4));
        processRealWebhook(f.tracking(), 46);
        assertThat(leg(f.tracking())).containsEntry("internal_state", "returned");
        assertThat(pieceStatus(f.piece())).isEqualTo("return_pending_inspection");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────────

    record Fixture(UUID orderId, String tracking, String piece) {}

    private Fixture exchangeOrder(String pieceStatus, String legState, Integer providerState) {
        return order(null, pieceStatus, legState, providerState);
    }

    /** One order (an internal:exchange: replacement when externalId is null, with its exchanges row), one line, one
     *  allocated piece, one Bosta forward leg. */
    private Fixture order(String externalId, String pieceStatus, String legState, Integer providerState) {
        String tn = tracking();
        boolean exchange = externalId == null;
        String ext = exchange ? "internal:exchange:" + tn : externalId;
        UUID orderId = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'awaiting_pickup'::order_status, now()) RETURNING id",
            UUID.class, tenantId, storeId, ext, (exchange ? "EXC-" : "#") + tn);
        UUID item = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
            item, tenantId, orderId, variantId);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, provider_state, raw) " +
            "VALUES (?, ?, 'bosta', ?, ?::shipment_internal_state, 'forward', ?, ?::jsonb)", tenantId, orderId, tn, legState, providerState,
            exchange ? "{\"type\":{\"code\":30,\"value\":\"Exchange\"}}" : "{\"type\":{\"code\":10,\"value\":\"Send\"}}");
        String piece = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, current_order_id) " +
            "VALUES (?, ?, ?, ?, 'X' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), ?::piece_status, ?, ?)",
            piece, tenantId, variantId, "PC-" + piece, piece, pieceStatus, mainLoc, orderId);
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", tenantId, item, piece);
        if (exchange) {
            jdbc.update("INSERT INTO exchanges (tenant_id, tracking_number, status, outbound_order_id, outbound_variant_id, raw) " +
                "VALUES (?, ?, 'matched', ?, ?, '{}'::jsonb)", tenantId, tn, orderId, variantId);
        }
        return new Fixture(orderId, tn, piece);
    }

    private static String tracking() {
        return String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
    }

    /** step → minutes after T0 (completed, dated). */
    private static Map<String, Integer> done(Object... stepMinutes) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < stepMinutes.length; i += 2) m.put((String) stepMinutes[i], (Integer) stepMinutes[i + 1]);
        return m;
    }

    private ObjectNode raw(String tn, int code, String stateValue, List<String> template, Map<String, Integer> done, boolean refusal) {
        return raw(tn, code, stateValue, template, done, List.of(), refusal);
    }

    /** A Bosta v0 exchange payload in prod's shape; {@code undated} = steps Bosta marks done but without a date. */
    private ObjectNode raw(String tn, int code, String stateValue, List<String> template, Map<String, Integer> done,
                           List<String> undated, boolean refusal) {
        ObjectNode r = mapper.createObjectNode();
        r.put("_id", "ex41-" + tn);
        r.put("trackingNumber", tn);
        r.putObject("type").put("code", 30).put("value", "Exchange");
        ObjectNode state = r.putObject("state");
        state.put("code", code).put("value", stateValue);
        if (refusal) {
            ObjectNode ex = state.putArray("exception").addObject();
            ex.put("code", 24).put("reason", "Business refused to receive the shipment.")
              .put("subReason", "SHIPMENT_MISMATCH").put("attemptType", "return");
        }
        r.putObject("specs").putObject("packageDetails").put("itemsCount", 1).put("description", "Cargo Pants Black 32");
        r.putObject("returnSpecs").putObject("packageDetails").put("itemsCount", 1).put("description", "Cargo Pants Black 30");
        ArrayNode tl = r.putArray("timeline");
        Instant latest = T0;
        for (String step : template) {
            ObjectNode e = tl.addObject().put("value", step).put("code", STEP_CODE.get(step));
            if (done.containsKey(step)) {
                Instant at = T0.plusSeconds(60L * done.get(step));
                if (at.isAfter(latest)) latest = at;
                e.put("done", true).put("date", at.toString());
            } else if (undated.contains(step)) {
                e.put("done", true);
            } else {
                e.put("done", false);
            }
        }
        r.put("updatedAt", latest.toString());
        return r;
    }

    private ObjectNode sendRaw(String tn, int code, String value, int minute) {
        ObjectNode r = mapper.createObjectNode();
        r.put("trackingNumber", tn);
        r.putObject("type").put("code", 10).put("value", "Send");
        r.putObject("state").put("code", code).put("value", value);
        r.put("updatedAt", T0.plusSeconds(60L * minute).toString());
        return r;
    }

    private void stubFetch(String tn, ObjectNode raw) {
        when(bostaGateway.fetchDelivery(anyString(), eq(tn))).thenReturn(BostaDelivery.fromRaw(tn, raw));
    }

    /** A Bosta fetch through the poll's ingest (stored provider_state passed in), then the job. */
    private void feed(Fixture f, int code, String stateValue, List<String> template, Map<String, Integer> done,
                      List<String> undated, boolean refusal, int storedState) {
        stubFetch(f.tracking(), raw(f.tracking(), code, stateValue, template, done, undated, refusal));
        assertThat(TenantContext.runAs(tenantId,
            () -> ingestionHelper.ingestDelivery(tenantId, RAW_API_KEY, f.tracking(), "bosta_poll", storedState))).isTrue();
        processLatest(f.tracking());
    }

    /** What BostaController stores for a real Bosta webhook, then the job (which verifies by fetch). */
    private void processRealWebhook(String tn, int state) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("_id", "wh-" + UUID.randomUUID());
        payload.put("trackingNumber", tn);
        payload.put("state", state);
        payload.put("updatedAt", Instant.now().plusNanos(++webhookSeq).toString());   // Bosta sends it; part of the idem key
        Long id = jdbc.queryForObject("INSERT INTO webhook_events (source, tenant_id, topic, payload, status, received_at) " +
            "VALUES ('bosta', ?, 'delivery_update', ?::jsonb, 'pending', now()) RETURNING id", Long.class, tenantId, payload.toString());
        webhookJob.process(id, tenantId);
        TenantContext.clear();
    }

    private long webhookSeq = 0;

    private void processLatest(String tn) {
        Long id = jdbc.queryForObject("SELECT id FROM webhook_events WHERE tenant_id = ? AND payload->>'trackingNumber' = ? " +
            "ORDER BY received_at DESC, id DESC LIMIT 1", Long.class, tenantId, tn);
        webhookJob.process(id, tenantId);
        TenantContext.clear();
    }

    private Map<String, Object> leg(String tn) {
        return jdbc.queryForMap("SELECT id, internal_state::text AS internal_state, provider_state FROM shipments " +
            "WHERE tenant_id = ? AND tracking_number = ?", tenantId, tn);
    }

    private String lastNote(String tn) {
        return jdbc.queryForObject("SELECT error FROM webhook_events WHERE tenant_id = ? AND payload->>'trackingNumber' = ? " +
            "ORDER BY received_at DESC, id DESC LIMIT 1", String.class, tenantId, tn);
    }

    private int history(String tn) {
        return jdbc.queryForObject("SELECT count(*) FROM shipment_status_history h JOIN shipments s ON s.id = h.shipment_id " +
            "WHERE s.tenant_id = ? AND s.tracking_number = ?", Integer.class, tenantId, tn);
    }

    private String pieceStatus(String piece) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, piece);
    }

    private int pieceEvents(String piece) {
        return jdbc.queryForObject("SELECT count(*) FROM piece_events WHERE piece_id = ?", Integer.class, piece);
    }

    private int dispatchClaims(String piece) {
        return jdbc.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE trigger_type = 'exchange_dispatch' " +
            "AND trigger_id = ?", Integer.class, piece);
    }

    private void awaitDispatchClaim(String piece) throws InterruptedException {
        for (int i = 0; i < 100 && dispatchClaims(piece) == 0; i++) Thread.sleep(50);
        Thread.sleep(300);   // let any stray second trigger land before counting
    }

    private List<Map<String, Object>> refusedAlerts() {
        List<Map<String, Object>> all = TenantContext.runAs(tenantId, () -> exceptions.detectAllOpen());
        return all.stream().filter(a -> "exchange_return_refused".equals(a.get("type"))).toList();
    }
}
