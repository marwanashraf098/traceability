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
 *
 * Packed list (S1):
 *   l1 — stuck cancelled (#3290 deleted waybill, #1414 live waybill) and flagged orders are listed as 'cancelled',
 *        a deleted-waybill-only order as 'waybill_deleted', a normal packed order with no reason
 *   l2 — they stay out of the pick queue; their pickup scans are refused (ORDER_CANCELLED / LEG_ENDED)
 *   x1 — app_user under RLS: own rows listed with their reason (positive control), another tenant's never
 *
 * Unpack (S2):
 *   u1 — stuck cancelled #3290 (waybill deleted, Shopify restocked at Main): pieces → available through the ledger
 *        ('unpacked' from awaiting_pickup), allocations released, order ends 'cancelled', off the packed list, not in
 *        the queue, NO Shopify call and no Shopify claim of any kind (no double +1), audit says why
 *   u2 — flagged #1414 (live waybill): ends 'cancelled', flag cleared, still out of the queue, pickup refused
 *   u3 — deleted-waybill-only #3172 keeps D3: back to 'new' (control)
 *   u4 — a worker can't unpack (403), nothing changes
 *
 * Needs attention (S4):
 *   a1 — guided_unpack lists every packed order that can't go out (stuck cancelled, flagged, deleted waybill) with an
 *        Unpack link to the packed row; a normal packed order isn't listed; the alert clears once unpacked
 *   a2 — cancelled_live_shipment (#1414, live waybill) reads "Cancel waybill <tn> in Bosta" after the unpack and
 *        stays until the waybill ends; it clears when Bosta cancels the waybill
 *
 * Cancel pending everywhere else (follow-up, 2026-11-30) — a flagged order stays awaiting_pickup until unpacked:
 *   o1 — Orders list badge "Cancelled", Cancelled tab (not To ship), drawer "Cancelled"; an unflagged control keeps
 *        its "Label created" badge in To ship
 *   o2 — analytics, finances and Overview top SKUs count it as cancelled from the moment it is flagged (no expected
 *        COD, no units sold); the unflagged control is counted
 *   a3 — waybill_deleted_in_bosta ("find the parcel and book a new waybill") never fires for a cancelled order whose
 *        pieces are still in the warehouse (stuck #3290, a flagged one) — guided_unpack says unpack; it still fires for
 *        a deleted-waybill-only order (#3172, control)
 *
 * Fulfill search (S5) — server-side, each section's own predicate:
 *   s1 — packed list: "#3290", "3290", the raw label "N-07-<tn>", the bare tn, Arabic-Indic digits and stray spaces
 *        each find #3290 (badge + reason kept); exact before prefix; no match → []
 *   s2 — printed-not-packed and today's print batches filter by order number and by waybill
 *   x2 — app_user under RLS: the search finds own #3290 (positive control), never another tenant's #3290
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


    // ── cancel pending elsewhere (follow-up) ─────────────────────────────────

    @Test
    void o1_ordersList_flaggedOrder_isCancelled_badgeTabAndDrawer() {
        Shop s = new Shop("O1");
        Order flagged = s.awaitingPickup("#O1-1414");
        Order control = s.awaitingPickup("#O1-1600");
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + flagged.id() + "/cancel", Map.of());
        assertThat(status(flagged.id())).isEqualTo("awaiting_pickup");

        List<Map<String, Object>> cancelled = orderItems(s, "cancelled");
        assertThat(cancelled).extracting(r -> r.get("number")).containsExactly("#O1-1414");
        assertThat(primaryKey(cancelled.get(0))).isEqualTo("status.cancelled");
        List<Map<String, Object>> toShip = orderItems(s, "toShip");
        assertThat(toShip).extracting(r -> r.get("number")).containsExactly("#O1-1600");
        assertThat(primaryKey(toShip.get(0))).as("control").isEqualTo("status.label_created");

        assertThat(primaryKey(call(s.managerToken, HttpMethod.GET, "/api/v1/orders/" + flagged.id(), null).getBody()))
            .isEqualTo("status.cancelled");
        assertThat(primaryKey(call(s.managerToken, HttpMethod.GET, "/api/v1/orders/" + control.id(), null).getBody()))
            .isEqualTo("status.label_created");
    }

    @Test
    @SuppressWarnings("unchecked")
    void o2_analyticsFinancesAndTopSkus_countAFlaggedOrderAsCancelled() {
        Shop s = new Shop("O2");
        String owner = jwt.issueAccessToken(s.f.user("Owner", "owner"), s.f.tenant, "owner");
        Order flagged = s.awaitingPickup("#O2-1414");
        s.awaitingPickup("#O2-1600");                     // control
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + flagged.id() + "/cancel", Map.of());
        assertThat(status(flagged.id())).isEqualTo("awaiting_pickup");
        String period = "from=" + java.time.LocalDate.now(java.time.ZoneId.of("Africa/Cairo")).minusDays(29)
            + "&to=" + java.time.LocalDate.now(java.time.ZoneId.of("Africa/Cairo"));

        ResponseEntity<Map> fin = call(owner, HttpMethod.GET, "/api/v1/analytics/orders?" + period, null);
        assertThat(fin.getStatusCode()).as(String.valueOf(fin.getBody())).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) fin.getBody().get("orders");
        assertThat(rows).extracting(r -> r.get("name")).containsExactly("#O2-1600");
        assertThat(rows.get(0).get("financialStatus")).as("control: COD still expected").isEqualTo("expected");

        ResponseEntity<Map> sales = call(owner, HttpMethod.GET, "/api/v1/analytics/sales/variants?" + period, null);
        assertThat(sales.getStatusCode()).as(String.valueOf(sales.getBody())).isEqualTo(HttpStatus.OK);
        assertThat((List<Map<String, Object>>) sales.getBody().get("variants")).as("sold units: the control's only")
            .hasSize(2).extracting(v -> v.get("soldUnits")).containsOnly(1);

        ResponseEntity<List> top = rest.exchange("http://localhost:" + port + "/api/v1/overview/top-skus", HttpMethod.GET,
            new HttpEntity<>(headers(owner)), List.class);
        assertThat(top.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<Map<String, Object>>) top.getBody()).extracting(r -> r.get("units")).containsOnly(1);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> orderItems(Shop s, String tab) {
        ResponseEntity<Map> r = call(s.managerToken, HttpMethod.GET, "/api/v1/orders?tab=" + tab + "&size=50", null);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    @SuppressWarnings("unchecked")
    private static Object primaryKey(Map<String, Object> row) {
        return ((Map<String, Object>) row.get("derivedStatus")).get("primaryKey");
    }

    // ── packed list (S1) ─────────────────────────────────────────────────────

    @Test
    void l1_packedList_listsCancelledAndDeletedWaybillOrders_withTheirReason() {
        Shop s = new Shop("L1");
        Order storm = s.stuckCancelled("#3290");
        deleteWaybill(storm);
        Order tirenti = s.stuckCancelled("#1414");
        Order flagged = s.awaitingPickup("#1500");
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + flagged.id() + "/cancel", Map.of());
        Order sparkle = s.awaitingPickup("#3172");
        deleteWaybill(sparkle);
        s.awaitingPickup("#1600");

        List<Map<String, Object>> rows = getList(s.workerToken, "/api/v1/fulfill/packed");
        assertThat(rows).extracting(r -> r.get("orderNumber"))
            .containsExactlyInAnyOrder("#3290", "#1414", "#1500", "#3172", "#1600");
        assertThat(reason(rows, "#3290")).as("cancelled wins over waybill_deleted").isEqualTo("cancelled");
        assertThat(reason(rows, "#1414")).isEqualTo("cancelled");
        assertThat(reason(rows, "#1500")).isEqualTo("cancelled");
        assertThat(reason(rows, "#3172")).isEqualTo("waybill_deleted");
        assertThat(reason(rows, "#1600")).isNull();
        assertThat(row(rows, "#3290").get("pieces")).isEqualTo(2);
        assertThat(row(rows, "#3290").get("trackingNumber")).isEqualTo(storm.tracking());
    }

    @Test
    @SuppressWarnings("unchecked")
    void l2_cancelledRows_stayOutOfTheQueueAndPickup() {
        Shop s = new Shop("L2");
        Order storm = s.stuckCancelled("#3290");
        deleteWaybill(storm);
        Order tirenti = s.stuckCancelled("#1414");
        Order flagged = s.awaitingPickup("#1500");
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + flagged.id() + "/cancel", Map.of());

        assertThat(getList(s.workerToken, "/api/v1/fulfill/queue")).extracting(q -> q.get("id"))
            .doesNotContain(storm.id().toString(), tirenti.id().toString(), flagged.id().toString());
        UUID pickup = openPickup(s);
        assertThat(pickupScan(s, pickup, "N-07-" + tirenti.tracking())).isEqualTo("ORDER_CANCELLED");
        assertThat(pickupScan(s, pickup, "N-07-" + flagged.tracking())).isEqualTo("ORDER_CANCELLED");
        assertThat(pickupScan(s, pickup, "N-07-" + storm.tracking())).isEqualTo("LEG_ENDED");
        assertThat(count("SELECT COUNT(*) FROM pickup_shipments WHERE pickup_id = ?", pickup)).isZero();
    }

    @Test
    void x1_appUser_underRls_packedList_ownRowsWithReason_otherTenantNot() {
        Shop mine = new Shop("X1a");
        Shop theirs = new Shop("X1b");
        mine.stuckCancelled("#3290");
        theirs.stuckCancelled("#9001");
        theirs.awaitingPickup("#9002");

        TenantContext.set(mine.f.tenant);
        try {
            List<com.traceability.inventory.PackedOrderService.PackedOrderRow> rows =
                appUserTx().execute(st -> new com.traceability.inventory.PackedOrderService(appUserJdbc()).list());
            assertThat(rows).as("same-tenant positive control")
                .extracting(com.traceability.inventory.PackedOrderService.PackedOrderRow::orderNumber).containsExactly("#3290");
            assertThat(rows.get(0).reason()).isEqualTo("cancelled");
        } finally {
            TenantContext.clear();
        }
    }

    // ── unpack (S2) ──────────────────────────────────────────────────────────

    @Test
    void u1_unpackStuckCancelled_piecesBackThroughTheLedger_endsCancelled_noShopifyWrite() {
        Shop s = new Shop("U1");
        Order o = s.stuckCancelled("#3290");
        deleteWaybill(o);
        // Shopify's side of prod #3290: fulfilled at the Traced Main location, then restocked there by the cancel.
        jdbc.update("UPDATE orders SET raw = raw || '{\"refunds\": [{\"refund_line_items\": [{\"restock_type\": \"return\", " +
                    "\"quantity\": 1}, {\"restock_type\": \"return\", \"quantity\": 1}]}]}'::jsonb WHERE id = ?", o.id());

        ResponseEntity<Map> r = unpack(s.managerToken, o);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("status")).isEqualTo("cancelled");
        assertThat(r.getBody().get("pieces")).isEqualTo(2);

        assertThat(status(o.id())).isEqualTo("cancelled");
        assertThat(pieceStatus(s, o.pieceA())).isEqualTo("available");
        assertThat(pieceStatus(s, o.pieceB())).isEqualTo("available");
        assertThat(jdbc.queryForList("SELECT from_status::text || '>' || to_status::text FROM piece_events " +
            "WHERE order_id = ? AND event_type = 'unpacked'", String.class, o.id()))
            .containsExactly("awaiting_pickup>available", "awaiting_pickup>available");
        assertThat(count("SELECT COUNT(*) FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id " +
                         "WHERE oi.order_id = ? AND a.status IN ('active','packed')", o.id())).isZero();
        assertThat(count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ?", s.f.tenant))
            .as("no Shopify claim of any kind — no +1 on top of Shopify's own restock").isZero();
        assertThat(jdbc.queryForObject("SELECT metadata->>'shopify' FROM audit_log WHERE action = 'order_unpacked' " +
            "AND target_id = ?", String.class, o.id().toString())).startsWith("no_write");
        assertThat(jdbc.queryForObject("SELECT metadata->>'reason' FROM audit_log WHERE action = 'order_unpacked' " +
            "AND target_id = ?", String.class, o.id().toString())).as("default reason on a cancelled order").isEqualTo("order_cancelled");
        verifyNoInteractions(shopifyGateway, bostaGateway);

        assertThat(getList(s.workerToken, "/api/v1/fulfill/packed")).extracting(x -> x.get("orderId"))
            .doesNotContain(o.id().toString());
        assertThat(getList(s.workerToken, "/api/v1/fulfill/queue")).extracting(q -> q.get("id"))
            .doesNotContain(o.id().toString());
    }

    @Test
    void u2_unpackFlagged_liveWaybill_endsCancelled_stillOutOfQueueAndPickup() {
        Shop s = new Shop("U2");
        Order o = s.awaitingPickup("#1414");
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/cancel", Map.of());

        ResponseEntity<Map> r = unpack(s.managerToken, o);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        Map<String, Object> row = jdbc.queryForMap("SELECT status::text AS status, cancel_requested_at FROM orders WHERE id = ?", o.id());
        assertThat(row.get("status")).isEqualTo("cancelled");
        assertThat(row.get("cancel_requested_at")).isNull();
        assertThat(pieceStatus(s, o.pieceA())).isEqualTo("available");

        assertThat(getList(s.workerToken, "/api/v1/fulfill/queue")).extracting(q -> q.get("id"))
            .doesNotContain(o.id().toString());
        UUID pickup = openPickup(s);
        assertThat(pickupScan(s, pickup, "N-07-" + o.tracking())).isEqualTo("ORDER_CANCELLED");
        verifyNoInteractions(shopifyGateway, bostaGateway);
    }

    @Test
    void u3_deletedWaybillOnly_keepsD3_backToNew() {
        Shop s = new Shop("U3");
        Order o = s.awaitingPickup("#3172");
        deleteWaybill(o);
        ResponseEntity<Map> r = unpack(s.managerToken, o);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("status")).isEqualTo("new");
        assertThat(status(o.id())).isEqualTo("new");
        assertThat(pieceStatus(s, o.pieceA())).isEqualTo("available");
    }

    @Test
    void u4_workerCantUnpack() {
        Shop s = new Shop("U4");
        Order o = s.stuckCancelled("#U4");
        assertThat(unpack(s.workerToken, o).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(pieceStatus(s, o.pieceA())).isEqualTo("awaiting_pickup");
    }

    // ── Needs attention (S4) ─────────────────────────────────────────────────

    @Test
    void a1_guidedUnpack_listsEveryPackedOrderThatCantGoOut_withUnpackLink_clearsOnUnpack() {
        Shop s = new Shop("A1");
        Order storm = s.stuckCancelled("#3290");
        deleteWaybill(storm);
        Order flagged = s.awaitingPickup("#1500");
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + flagged.id() + "/cancel", Map.of());
        Order sparkle = s.awaitingPickup("#3172");
        deleteWaybill(sparkle);
        s.awaitingPickup("#1600");

        Map<String, Map<String, Object>> alerts = alerts(s, "guided_unpack");
        assertThat(alerts).containsOnlyKeys("#3290", "#1500", "#3172");
        assertThat(alerts.get("#3290").get("unpackUrl")).isEqualTo("/fulfill?tab=packed&order=" + storm.id() + "&unpack=1");
        assertThat((String) alerts.get("#3290").get("descriptionEn")).contains("cancelled");
        assertThat((String) alerts.get("#3172").get("descriptionEn")).startsWith("Waybill of order #3172 was deleted in Bosta");
        assertThat(alerts.get("#3172").get("unpackUrl")).isEqualTo("/fulfill?tab=packed&order=" + sparkle.id() + "&unpack=1");
        assertThat(alerts.get("#3172")).doesNotContainKey("order_cancelled");

        assertThat(unpack(s.managerToken, storm).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(alerts(s, "guided_unpack")).containsOnlyKeys("#1500", "#3172");
    }

    @Test
    void a2_cancelledLiveShipment_afterUnpack_saysCancelTheWaybill_untilItEnds() {
        Shop s = new Shop("A2");
        Order o = s.stuckCancelled("#1414");
        assertThat((String) alerts(s, "cancelled_live_shipment").get("#1414").get("descriptionEn"))
            .startsWith("This order is cancelled but its Bosta shipment");

        assertThat(unpack(s.managerToken, o).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> after = alerts(s, "cancelled_live_shipment").get("#1414");
        assertThat(after).as("stays open while the waybill is live").isNotNull();
        assertThat(after.get("descriptionEn")).isEqualTo("Cancel waybill " + o.tracking() + " in Bosta");
        assertThat(after.get("descriptionAr")).isEqualTo("ألغِ البوليصة " + o.tracking() + " في بوسطة");
        assertThat(after).doesNotContainKey("unpacked");

        jdbc.update("UPDATE shipments SET internal_state = 'cancelled' WHERE tracking_number = ?", o.tracking());
        assertThat(alerts(s, "cancelled_live_shipment")).doesNotContainKey("#1414");
    }

    @Test
    void a3_waybillDeletedInBosta_neverAsksToRebookACancelledOrder_stillDoesForALiveOne() {
        Shop s = new Shop("A3");
        Order storm = s.stuckCancelled("#3290");
        deleteWaybill(storm);
        Order flagged = s.awaitingPickup("#1500");
        call(s.managerToken, HttpMethod.POST, "/api/v1/fulfill/" + flagged.id() + "/cancel", Map.of());
        deleteWaybill(flagged);
        Order sparkle = s.awaitingPickup("#3172");
        deleteWaybill(sparkle);

        Map<String, Map<String, Object>> rebook = alerts(s, "waybill_deleted_in_bosta");
        assertThat(rebook).as("control: a live order still gets it").containsOnlyKeys("#3172");
        assertThat(rebook.get("#3172").get("suggestedAction")).isEqualTo("recover_parcel_rebook");
        assertThat(alerts(s, "guided_unpack")).containsOnlyKeys("#3290", "#1500", "#3172");
    }

    // ── Fulfill search (S5) ──────────────────────────────────────────────────

    @Test
    void s1_packedSearch_byOrderNumberAndWaybill_throughTheScanNormalization() {
        Shop s = new Shop("S1");
        Order storm = s.stuckCancelled("#3290");
        deleteWaybill(storm);
        s.awaitingPickup("#32901");
        s.awaitingPickup("#1600");
        String tn = storm.tracking();
        String arabic = tn.chars().mapToObj(c -> String.valueOf((char) ('\u0660' + (c - '0')))).reduce("", String::concat);
        String spaced = " " + String.join(" ", tn.split("")) + " ";

        for (String q : List.of("#3290", "3290", "N-07-" + tn, tn, arabic, spaced, "BOSTA_" + tn)) {
            List<Map<String, Object>> rows = packedSearch(s, q);
            assertThat(rows).as("q=" + q).isNotEmpty();
            assertThat(rows.get(0).get("orderNumber")).as("q=" + q + " — the exact match first").isEqualTo("#3290");
            assertThat(rows.get(0).get("reason")).isEqualTo("cancelled");
        }
        assertThat(packedSearch(s, "3290")).extracting(r -> r.get("orderNumber")).containsExactly("#3290", "#32901");
        assertThat(packedSearch(s, "#329")).extracting(r -> r.get("orderNumber")).containsExactlyInAnyOrder("#3290", "#32901");
        assertThat(packedSearch(s, "N-07-" + tn)).extracting(r -> r.get("orderNumber")).containsExactly("#3290");
        assertThat(packedSearch(s, "9999")).isEmpty();
        assertThat(packedSearch(s, "  ")).hasSize(3);
    }

    @Test
    void s2_printedNotPackedAndBatches_filterByOrderNumberAndWaybill() {
        Shop s = new Shop("S2");
        UUID a = s.f.order("#4410", 0);
        s.f.item(a, s.variantA, 1);
        String tnA = s.f.forward(a);
        UUID b = s.f.order("#4411", 0);
        s.f.item(b, s.variantA, 1);
        String tnB = s.f.forward(b);
        UUID batch1 = batch(s, 1, a, tnA);
        UUID batch2 = batch(s, 2, b, tnB);

        assertThat(getList(s.workerToken, "/api/v1/fulfill/printed-not-packed?q=%234410")).extracting(r -> r.get("orderNumber"))
            .containsExactly("#4410");
        assertThat(getList(s.workerToken, "/api/v1/fulfill/printed-not-packed?q=N-07-" + tnB)).extracting(r -> r.get("orderNumber"))
            .containsExactly("#4411");
        assertThat(getList(s.workerToken, "/api/v1/fulfill/printed-not-packed?q=441")).hasSize(2);
        assertThat(getList(s.workerToken, "/api/v1/fulfill/print-batches/today?q=" + tnA)).extracting(r -> r.get("batchId"))
            .containsExactly(batch1.toString());
        assertThat(getList(s.workerToken, "/api/v1/fulfill/print-batches/today?q=4411")).extracting(r -> r.get("batchId"))
            .containsExactly(batch2.toString());
        assertThat(getList(s.workerToken, "/api/v1/fulfill/print-batches/today")).hasSize(2);
        assertThat(getList(s.workerToken, "/api/v1/fulfill/print-batches/today?q=9999")).isEmpty();
    }

    @Test
    void x2_appUser_underRls_search_findsOwn3290_neverAnotherTenants() {
        Shop mine = new Shop("X2a");
        Shop theirs = new Shop("X2b");
        Order m = mine.stuckCancelled("#3290");
        Order t = theirs.stuckCancelled("#3290");

        TenantContext.set(mine.f.tenant);
        try {
            var svc = new com.traceability.inventory.PackedOrderService(appUserJdbc());
            var byNumber = appUserTx().execute(st -> svc.list(com.traceability.inventory.FulfillSearch.parse("#3290")));
            assertThat(byNumber).as("same-tenant positive control")
                .extracting(com.traceability.inventory.PackedOrderService.PackedOrderRow::orderId).containsExactly(m.id());
            var byTheirWaybill = appUserTx().execute(st -> svc.list(com.traceability.inventory.FulfillSearch.parse("N-07-" + t.tracking())));
            assertThat(byTheirWaybill).as("another tenant's waybill finds nothing").isEmpty();
        } finally {
            TenantContext.clear();
        }
        assertThat(packedSearch(theirs, "N-07-" + m.tracking())).as("over HTTP too").isEmpty();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    List<Map<String, Object>> packedSearch(Shop s, String q) {
        return getList(s.workerToken, "/api/v1/fulfill/packed?q=" + java.net.URLEncoder.encode(q, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20"));
    }

    UUID batch(Shop s, int no, UUID orderId, String tn) {
        UUID batch = jdbc.queryForObject(
            "INSERT INTO pack_print_batches (tenant_id, batch_no, printed_by, paper, sort, scope, waybill_count, order_guaranteed) " +
            "VALUES (?, ?, ?, 'A6', 'oldest', 'new', 1, true) RETURNING id", UUID.class, s.f.tenant, no, s.worker);
        jdbc.update("INSERT INTO pack_print_batch_items (batch_id, tenant_id, order_id, shipment_id, tracking_number, position) " +
                    "SELECT ?, tenant_id, order_id, id, tracking_number, 1 FROM shipments WHERE tracking_number = ?", batch, tn);
        return batch;
    }

    @SuppressWarnings("unchecked")
    Map<String, Map<String, Object>> alerts(Shop s, String type) {
        Map<String, Object> page = call(s.managerToken, HttpMethod.GET, "/api/v1/exceptions?type=" + type + "&size=50", null).getBody();
        Map<String, Map<String, Object>> byNumber = new java.util.HashMap<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) page.get("items")) {
            byNumber.put((String) item.get("order_number"), item);
        }
        return byNumber;
    }

    ResponseEntity<Map> unpack(String token, Order o) {
        return call(token, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/unpack-order", Map.of());
    }

    private org.springframework.jdbc.datasource.DriverManagerDataSource appUserRaw;
    private com.traceability.tenancy.TenantAwareDataSource appUserDs;

    /** The app's own connection shape on app_user (RLS on, no BYPASSRLS): TenantAwareDataSource sets the GUC per tx. */
    JdbcTemplate appUserJdbc() {
        if (appUserDs == null) {
            appUserRaw = new org.springframework.jdbc.datasource.DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw");
            appUserDs = new com.traceability.tenancy.TenantAwareDataSource(appUserRaw);
        }
        return new JdbcTemplate(appUserDs);
    }

    org.springframework.transaction.support.TransactionTemplate appUserTx() {
        appUserJdbc();
        return new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(appUserDs));
    }

    void deleteWaybill(Order o) {
        jdbc.update("UPDATE shipments SET provider_not_found_at = now() - interval '1 day', provider_deleted_at = now(), " +
                    "provider_deleted_reason = 'deleted_in_bosta' WHERE tracking_number = ?", o.tracking());
    }

    static Map<String, Object> row(List<Map<String, Object>> rows, String number) {
        return rows.stream().filter(r -> number.equals(r.get("orderNumber"))).findFirst()
            .orElseThrow(() -> new AssertionError(number + " not listed in " + rows));
    }

    static Object reason(List<Map<String, Object>> rows, String number) { return row(rows, number).get("reason"); }

    @SuppressWarnings("unchecked")
    UUID openPickup(Shop s) {
        Map<?, ?> r = call(s.workerToken, HttpMethod.POST, "/api/v1/pickup-sessions",
            Map.of("scheduledDate", java.time.LocalDate.now().toString(), "scheduledTimeSlot", "10-12")).getBody();
        return UUID.fromString((String) r.get("sessionId"));
    }

    Object pickupScan(Shop s, UUID pickup, String raw) {
        return call(s.workerToken, HttpMethod.POST, "/api/v1/pickup-sessions/" + pickup + "/scans",
            Map.of("trackingNumber", raw)).getBody().get("outcome");
    }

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
        // A URI, not a template string: the search value is already encoded ("%23" for '#').
        ResponseEntity<List> r = rest.exchange(java.net.URI.create("http://localhost:" + port + path), HttpMethod.GET,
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
