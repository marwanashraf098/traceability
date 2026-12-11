package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.courier.GenericShipments;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifySyncService;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.MainReconcileRules;
import com.traceability.inventory.ShopifyInventoryService;
import com.traceability.inventory.UlidGenerator;
import com.traceability.portal.ShopifyExchangeHoldRules;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Returns → Shopify R4a — the safety rules a Traced exchange line needs before any R4 write exists (V291). Every rule
 * keys off {@code shopify_exchange_holds} / a Traced-created mirrored return; without them each case is today's
 * behaviour (the controls).
 * <ul>
 *   <li>t1/t2 — {@code tracedExchangeLineSql}: a hold row's order line; a mirrored return Traced created (line note
 *       marker) carrying the exchange line; control: a Shopify-native return's exchange line.</li>
 *   <li>d1–d4 — Step 5a: a replacement of a request with a live hold is skipped {@code shopify_exchange_line} (live path,
 *       re-push, before-send backstop), never sent; an UNDONE hold decrements once as today.</li>
 *   <li>b1 — ShopifyNativeExchange rule (b) ignores a Traced exchange line.</li>
 *   <li>i1/i2 — ingest stores a Traced exchange line at quantity 0 (webhook); a reopen keeps it 0.</li>
 *   <li>g1/g2 — onFulfillments drops a fulfillment of Traced exchange lines only; the generic_multiple_parcels
 *       fragment recognises it; control: an ordinary line's fulfillment still makes the leg.</li>
 *   <li>m1/m2 — Main reconcile: a replacement that left custody while its hold is open is added back; fulfilled → not;
 *       unfulfilledUnitsSql ignores a Traced exchange line's fulfillment.</li>
 *   <li>e1 — end blocker exchange_fo_open.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyExchangeHoldSafetyRulesTest {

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

    static final String SHOP_DOMAIN = "exchange-hold.myshopify.com";
    static final String TRACED_GID  = "gid://shopify/Location/877";
    static final String ITEM_GID    = "gid://shopify/InventoryItem/8601";

    @MockBean JobScheduler         jobScheduler;
    @MockBean ShopifyGateway       shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean BostaGateway         bostaGateway;

    @Autowired JdbcTemplate            jdbc;
    @Autowired ObjectMapper            mapper;
    @Autowired ShopifyInventoryService shopifyInventory;
    @Autowired ShopifySyncService      sync;

    UUID tenantId, storeId, variantId, otherVariantId, mainLoc;

    @BeforeAll
    void setup() {
        tenantId = UUID.randomUUID(); storeId = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Exchange Hold Tenant')", tenantId);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, access_token_scopes) " +
            "VALUES (?, ?, ?, 'connected', 'idle', 'read_orders,write_inventory,read_products,write_locations,read_locations')",
            storeId, tenantId, SHOP_DOMAIN);
        UUID productId = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, 'gid://shopify/Product/85', 'Dress', 'active')",
            productId, tenantId, storeId);
        variantId = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, 'gid://shopify/ProductVariant/8501', 'Red / L', 'DR-R-L')",
            variantId, tenantId, productId);
        otherVariantId = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, 'gid://shopify/ProductVariant/8502', 'Red / M', 'DR-R-M')",
            otherVariantId, tenantId, productId);
        mainLoc = UUID.randomUUID();
        jdbc.update("INSERT INTO locations (id, tenant_id, name, shopify_location_id, shopify_sync_status, is_fulfillment) " +
            "VALUES (?, ?, 'Main Warehouse', ?, 'linked', true)", mainLoc, tenantId, TRACED_GID);
    }

    @BeforeEach
    void stubs() {
        reset(shopifyGateway, tokenProvider);
        when(tokenProvider.getValidToken(any())).thenReturn("shpat-test");
        when(shopifyGateway.resolveInventoryItemId(anyString(), anyString(), anyString())).thenReturn(ITEM_GID);
    }

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        UUID t = tenantId;
        jdbc.update("DELETE FROM shopify_exchange_holds WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shopify_exchange_lines WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shopify_return_lines WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shopify_returns WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM order_fulfillment_tracking WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shopify_inventory_adjustments WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM piece_events WHERE tenant_id = ?", t);
        jdbc.update("UPDATE exchanges SET outbound_order_id = NULL, matched_order_id = NULL, return_request_id = NULL WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM exchanges WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM return_request_items WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM return_requests WHERE tenant_id = ?", t);
        jdbc.update("UPDATE pieces SET current_order_id = NULL WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM allocations WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM pieces WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shipment_status_history WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM shipments WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM order_items WHERE tenant_id = ?", t);
        jdbc.update("DELETE FROM orders WHERE tenant_id = ?", t);
    }

    // ── t: the Traced exchange line ──────────────────────────────────────────────

    @Test
    void t1_holdRowsOrderLine_isATracedExchangeLine_otherLinesAreNot() {
        Fx f = fixture("approved", "held", true);
        jdbc.update("UPDATE shopify_exchange_holds SET order_line_gid = 'gid://shopify/LineItem/700' WHERE request_id = ?", f.request);
        assertThat(ShopifyExchangeHoldRules.isTracedExchangeLine(jdbc, tenantId, "gid://shopify/LineItem/700")).isTrue();
        assertThat(ShopifyExchangeHoldRules.isTracedExchangeLine(jdbc, tenantId, "gid://shopify/LineItem/701")).isFalse();
    }

    @Test
    void t2_mirroredReturnTracedCreated_carriesTheLine_nativeReturnDoesNot() {
        UUID original = originalOrder();
        UUID traced = mirroredReturn(original, "gid://shopify/Return/1", "Traced RR-ABCDEF · exchanged for Red / L",
            "gid://shopify/LineItem/800");
        UUID nativ = mirroredReturn(original, "gid://shopify/Return/2", "too big", "gid://shopify/LineItem/801");
        assertThat(traced).isNotNull();
        assertThat(nativ).isNotNull();
        assertThat(ShopifyExchangeHoldRules.isTracedExchangeLine(jdbc, tenantId, "gid://shopify/LineItem/800")).isTrue();
        assertThat(ShopifyExchangeHoldRules.isTracedExchangeLine(jdbc, tenantId, "gid://shopify/LineItem/801")).isFalse();
    }

    // ── d: Step 5a ────────────────────────────────────────────────────────────

    @Test
    void d1_liveHold_replacementLeaves_skippedExchangeLine_noCall() throws Exception {
        Fx f = fixture("approved", "held", true);
        jdbc.update("UPDATE pieces SET status = 'with_courier' WHERE id = ?", f.piece);
        shopifyInventory.onExchangeReplacementDispatched(tenantId, f.piece).get(5, TimeUnit.SECONDS);
        assertSkipped(f.piece);
    }

    @Test
    void d2_undoneHold_decrementsOnceAsToday() throws Exception {
        Fx f = fixture("approved", "undone", true);
        jdbc.update("UPDATE pieces SET status = 'with_courier' WHERE id = ?", f.piece);
        shopifyInventory.onExchangeReplacementDispatched(tenantId, f.piece).get(5, TimeUnit.SECONDS);
        assertThat(jdbc.queryForMap("SELECT status, skip_reason FROM shopify_inventory_adjustments " +
            "WHERE trigger_type = 'exchange_dispatch' AND trigger_id = ?", f.piece))
            .containsEntry("status", "applied").containsEntry("skip_reason", null);
        verify(shopifyGateway, times(1)).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), eq(-1), anyString(), anyString());
    }

    @Test
    void d3_failedClaim_repush_withLiveHold_skipped_noCall() {
        Fx f = fixture("approved", "held", true);
        jdbc.update("UPDATE pieces SET status = 'with_courier' WHERE id = ?", f.piece);
        insertClaim(f.piece, "failed");
        TenantContext.runAs(tenantId, () -> shopifyInventory.repushFailedVoidOrHold("exchange_dispatch", f.piece));
        assertSkipped(f.piece);
    }

    @Test
    void d4_queuedClaim_resume_withLiveHold_skippedBeforeSend_noCall() {
        Fx f = fixture("approved", "fulfil_failed", true);
        jdbc.update("UPDATE pieces SET status = 'with_courier' WHERE id = ?", f.piece);
        insertClaim(f.piece, "queued");
        TenantContext.runAs(tenantId, () -> shopifyInventory.resumeHeldExchangeDispatches(tenantId));
        assertSkipped(f.piece);
    }

    // ── b: ShopifyNativeExchange rule (b) ─────────────────────────────────────────

    @Test
    void b1_dashboardExchange_uncountedLineIsATracedExchangeLine_notNative_decrementsOnce() throws Exception {
        // A dashboard Bosta exchange (no request) whose original carries an uncounted same-variant line — native by
        // rule (b), unless that line is a Traced exchange line.
        UUID original = originalOrder();
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id, raw) " +
            "VALUES (?, ?, ?, 0, 'gid://shopify/LineItem/900', '{\"quantity\": 1, \"current_quantity\": 1}'::jsonb)",
            tenantId, original, variantId);
        mirroredReturn(original, "gid://shopify/Return/9", "Traced RR-QWERTY · exchanged", "gid://shopify/LineItem/900");
        String piece = dashboardReplacement(original);
        shopifyInventory.onExchangeReplacementDispatched(tenantId, piece).get(5, TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("SELECT status FROM shopify_inventory_adjustments " +
            "WHERE trigger_type = 'exchange_dispatch' AND trigger_id = ?", String.class, piece)).isEqualTo("applied");

        // control: the same shape with a NATIVE return's line stays skipped as native
        UUID original2 = originalOrder();
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id, raw) " +
            "VALUES (?, ?, ?, 0, 'gid://shopify/LineItem/901', '{\"quantity\": 1, \"current_quantity\": 1}'::jsonb)",
            tenantId, original2, variantId);
        String piece2 = dashboardReplacement(original2);
        shopifyInventory.onExchangeReplacementDispatched(tenantId, piece2).get(5, TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("SELECT skip_reason FROM shopify_inventory_adjustments " +
            "WHERE trigger_type = 'exchange_dispatch' AND trigger_id = ?", String.class, piece2)).isEqualTo("shopify_native_exchange");
    }

    // ── i: ingest ───────────────────────────────────────────────────────────────

    @Test
    void i1_webhookIngest_tracedExchangeLineStoredAtZero_ordinaryLineCounted() {
        long n = ThreadLocalRandom.current().nextLong(1_000_000, 9_999_999);
        Fx f = fixture("approved", "held", true);
        jdbc.update("UPDATE shopify_exchange_holds SET order_line_gid = ? WHERE request_id = ?",
            "gid://shopify/LineItem/" + n + "2", f.request);
        JsonNode payload = mapper.createObjectNode()
            .put("admin_graphql_api_id", "gid://shopify/Order/" + n).put("name", "#" + n)
            .put("created_at", "2026-12-01T10:00:00Z").put("financial_status", "paid").put("current_total_price", "100.00")
            .set("line_items", mapper.createArrayNode()
                .add(line(n + "1", 8502, 1))
                .add(line(n + "2", 8501, 1)));
        assertThat(sync.ingestOrderWebhook(storeId, tenantId, payload)).isEqualTo(ShopifySyncService.OrderIngest.APPLIED);
        Map<String, Integer> q = new HashMap<>();
        jdbc.query("SELECT external_id, quantity FROM order_items WHERE tenant_id = ? AND external_id LIKE ?",
            rs -> { q.put(rs.getString(1), rs.getInt(2)); }, tenantId, "gid://shopify/LineItem/" + n + "%");
        assertThat(q).containsEntry("gid://shopify/LineItem/" + n + "1", 1).containsEntry("gid://shopify/LineItem/" + n + "2", 0);
    }

    @Test
    void i2_reopen_keepsTracedExchangeLineAtZero_restoresOthers() {
        UUID original = originalOrder();
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id, raw) " +
            "VALUES (?, ?, ?, 0, 'gid://shopify/LineItem/950', '{\"quantity\": 1, \"current_quantity\": 1}'::jsonb), " +
            "       (?, ?, ?, 0, 'gid://shopify/LineItem/951', '{\"quantity\": 1, \"current_quantity\": 1}'::jsonb)",
            tenantId, original, variantId, tenantId, original, otherVariantId);
        mirroredReturn(original, "gid://shopify/Return/95", "Traced RR-ZXCVBN · exchanged", "gid://shopify/LineItem/950");
        assertThat(ShopifySyncService.restoreAddedLineQuantities(jdbc, tenantId, original)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT quantity FROM order_items WHERE external_id = 'gid://shopify/LineItem/950'",
            Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT quantity FROM order_items WHERE external_id = 'gid://shopify/LineItem/951'",
            Integer.class)).isEqualTo(1);
    }

    // ── g: generic fulfillments ────────────────────────────────────────────────

    @Test
    void g1_fulfillmentOfTracedExchangeLinesOnly_dropped_ordinaryLineMakesTheLeg() {
        UUID original = shopifyOrderWithoutLeg();
        mirroredReturn(original, "gid://shopify/Return/31", "Traced RR-ASDFGH · exchanged", "gid://shopify/LineItem/31");
        JsonNode exchangeOnly = mapper.createObjectNode().set("fulfillments", mapper.createArrayNode()
            .add(fulfillment("5001", "ARX-1", "31")));
        UUID none = GenericShipments.onFulfillments(jdbc, tenantId, original, exchangeOnly, (c, u) -> "other_known",
            f -> List.of(f.path("tracking_number").asText()));
        assertThat(none).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shipments WHERE order_id = ?", Integer.class, original)).isZero();

        JsonNode ordinary = mapper.createObjectNode().set("fulfillments", mapper.createArrayNode()
            .add(fulfillment("5002", "ARX-2", "32")));
        assertThat(GenericShipments.onFulfillments(jdbc, tenantId, original, ordinary, (c, u) -> "other_known",
            f -> List.of(f.path("tracking_number").asText()))).isNotNull();
    }

    @Test
    void g2_trackingRowOfATracedFulfillment_recognisedForGenericMultipleParcels() {
        UUID original = originalOrder();
        Fx f = fixture("approved", "fulfilled", true);
        jdbc.update("UPDATE shopify_exchange_holds SET fulfillment_gid = 'gid://shopify/Fulfillment/7001' WHERE request_id = ?", f.request);
        jdbc.update("INSERT INTO order_fulfillment_tracking (tenant_id, order_id, tracking_number, carrier_class, shopify_fulfillment_id) " +
            "VALUES (?, ?, 'ARX-7', 'other_known', '7001'), (?, ?, 'ARX-8', 'other_known', '7002')",
            tenantId, original, tenantId, original);
        Map<String, Boolean> r = new HashMap<>();
        jdbc.query("SELECT ft.tracking_number, " + ShopifyExchangeHoldRules.tracedExchangeFulfillmentSql("ft") +
            " FROM order_fulfillment_tracking ft WHERE ft.tenant_id = ?", rs -> { r.put(rs.getString(1), rs.getBoolean(2)); }, tenantId);
        assertThat(r).containsEntry("ARX-7", true).containsEntry("ARX-8", false);
    }

    // ── m: Main reconcile ──────────────────────────────────────────────────────

    @Test
    void m1_replacementLeftCustody_openHoldAddedBack_fulfilledNot() {
        Fx f = fixture("approved", "held", true);
        jdbc.update("UPDATE pieces SET status = 'with_courier' WHERE id = ?", f.piece);
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, order_id) " +
            "VALUES (?, ?, 'handed_to_courier', 'packed', 'with_courier', ?)", tenantId, f.piece, f.replacementOrder);
        assertThat(unfulfilledShippedRaw()).isEqualTo(1);
        jdbc.update("UPDATE shopify_exchange_holds SET state = 'fulfilled' WHERE request_id = ?", f.request);
        assertThat(unfulfilledShippedRaw()).isZero();
        jdbc.update("UPDATE shopify_exchange_holds SET state = 'fulfil_failed' WHERE request_id = ?", f.request);
        assertThat(unfulfilledShippedRaw()).isEqualTo(1);
    }

    @Test
    void m2_unfulfilledUnits_ignoresATracedExchangeLinesFulfillment() {
        UUID original = originalOrder();   // one counted line of otherVariant
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id, raw) " +
            "VALUES (?, ?, ?, 1, 'gid://shopify/LineItem/61', '{}'::jsonb)", tenantId, original, variantId);
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id, raw) " +
            "VALUES (?, ?, ?, 0, 'gid://shopify/LineItem/62', '{}'::jsonb)", tenantId, original, variantId);
        mirroredReturn(original, "gid://shopify/Return/62", "Traced RR-POIUYT · exchanged", "gid://shopify/LineItem/62");
        jdbc.update("UPDATE orders SET raw = ?::jsonb WHERE id = ?", mapper.createObjectNode().set("fulfillments",
            mapper.createArrayNode().add(mapper.createObjectNode().put("id", 1).put("status", "success")
                .put("location_id", 877).set("line_items", mapper.createArrayNode().add(mapper.createObjectNode()
                    .put("id", 62).put("variant_id", 8501).put("quantity", 1))))).toString(), original);
        Integer units = jdbc.queryForObject("SELECT " + MainReconcileRules.unfulfilledUnitsSql("o", "vv") +
            " FROM merchant_orders o, variants vv WHERE o.id = ? AND vv.id = ?", Integer.class, original, variantId);
        assertThat(units).as("the ordinary line is still unfulfilled").isEqualTo(1);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    record Fx(UUID request, UUID replacementOrder, String piece) {}

    /**
     * A Lookup-style exchange request (replacement_order_id) on a delivered Shopify original, its replacement order
     * with one packed piece of {@code variantId} at Main, and ONE hold row in {@code holdState}.
     */
    private Fx fixture(String requestStatus, String holdState, boolean flag) {
        UUID original = originalOrder();
        String tn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
        UUID repl = jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'awaiting_pickup'::order_status, now()) RETURNING id",
            UUID.class, tenantId, storeId, "internal:exchange:rr:" + tn, "EXC-" + tn);
        UUID item = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
            item, tenantId, repl, variantId);
        String piece = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, current_order_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'packed'::piece_status, ?, ?)",
            piece, tenantId, variantId, "PC-" + piece, piece, mainLoc, repl);
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')",
            tenantId, item, piece);
        UUID request = jdbc.queryForObject(
            "INSERT INTO return_requests (tenant_id, order_id, type, status, reference, origin, replacement_order_id, " +
            "  shopify_exchange_hold) VALUES (?, ?, 'exchange', ?::return_request_status, ?, 'lookup', ?, ?) RETURNING id",
            UUID.class, tenantId, original, requestStatus, reference(), repl, flag);
        UUID origLine = jdbc.queryForObject("SELECT id FROM order_items WHERE order_id = ? LIMIT 1", UUID.class, original);
        UUID rItem = jdbc.queryForObject("INSERT INTO return_request_items (tenant_id, request_id, order_item_id, unit_no, " +
            "variant_id, reason_code, replacement_variant_id) VALUES (?, ?, ?, 1, ?, 'wrong_size', ?) RETURNING id",
            UUID.class, tenantId, request, origLine, otherVariantId, variantId);
        jdbc.update("INSERT INTO shopify_exchange_holds (tenant_id, request_id, item_id, cycle, variant_id, return_gid, state) " +
            "VALUES (?, ?, ?, 1, ?, 'gid://shopify/Return/77', ?)", tenantId, request, rItem, variantId, holdState);
        return new Fx(request, repl, piece);
    }

    /** A delivered Shopify order with one counted line of otherVariant. */
    private UUID originalOrder() {
        long n = ThreadLocalRandom.current().nextLong(1_000_000, 9_999_999);
        UUID id = jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, now()) RETURNING id",
            UUID.class, tenantId, storeId, "gid://shopify/Order/" + n, "#" + n);
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id, raw) " +
            "VALUES (?, ?, ?, 1, ?, '{\"quantity\": 1, \"current_quantity\": 1}'::jsonb)",
            tenantId, id, otherVariantId, "gid://shopify/LineItem/" + n + "0");
        return id;
    }

    private UUID shopifyOrderWithoutLeg() {
        long n = ThreadLocalRandom.current().nextLong(1_000_000, 9_999_999);
        return jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'new'::order_status, now()) RETURNING id",
            UUID.class, tenantId, storeId, "gid://shopify/Order/" + n, "#" + n);
    }

    /** A mirrored Shopify return on {@code order} with one return line (note) and one exchange line → lineGid. */
    private UUID mirroredReturn(UUID order, String returnGid, String note, String exchangeOrderLineGid) {
        String orderGid = jdbc.queryForObject("SELECT external_id FROM orders WHERE id = ?", String.class, order);
        UUID ret = jdbc.queryForObject("INSERT INTO shopify_returns (tenant_id, store_id, return_gid, order_id, order_gid, status, raw) " +
            "VALUES (?, ?, ?, ?, ?, 'OPEN', '{}'::jsonb) RETURNING id", UUID.class, tenantId, storeId, returnGid, order, orderGid);
        jdbc.update("INSERT INTO shopify_return_lines (tenant_id, return_id, line_gid, quantity, reason_note, raw) " +
            "VALUES (?, ?, ?, 1, ?, '{}'::jsonb)", tenantId, ret, returnGid + "/rl", note);
        jdbc.update("INSERT INTO shopify_exchange_lines (tenant_id, return_id, line_gid, variant_id, quantity, order_line_gids, raw) " +
            "VALUES (?, ?, ?, ?, 1, ARRAY[?], '{}'::jsonb)", tenantId, ret, returnGid + "/xl", variantId, exchangeOrderLineGid);
        return ret;
    }

    /** A dashboard Bosta exchange (no request) matched to {@code original}; its replacement piece already left. */
    private String dashboardReplacement(UUID original) {
        String tn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
        UUID repl = jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'awaiting_pickup'::order_status, now()) RETURNING id",
            UUID.class, tenantId, storeId, "internal:exchange:" + tn, "EXC-" + tn);
        UUID item = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
            item, tenantId, repl, variantId);
        String piece = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, current_order_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'with_courier'::piece_status, ?, ?)",
            piece, tenantId, variantId, "PC-" + piece, piece, mainLoc, repl);
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')",
            tenantId, item, piece);
        jdbc.update("INSERT INTO exchanges (tenant_id, tracking_number, status, outbound_order_id, outbound_variant_id, " +
            "matched_order_id, match_method, raw) VALUES (?, ?, 'matched', ?, ?, ?, 'reference', '{}'::jsonb)",
            tenantId, tn, repl, variantId, original);
        return piece;
    }

    private JsonNode line(String id, long variant, int qty) {
        return mapper.createObjectNode().put("id", Long.parseLong(id)).put("admin_graphql_api_id", "gid://shopify/LineItem/" + id)
            .put("variant_id", variant).put("quantity", qty).put("current_quantity", qty);
    }

    private JsonNode fulfillment(String id, String tracking, String lineId) {
        com.fasterxml.jackson.databind.node.ObjectNode f = mapper.createObjectNode().put("id", id).put("status", "success")
            .put("tracking_company", "Aramex").put("tracking_number", tracking).put("created_at", "2026-12-01T10:00:00Z");
        f.set("tracking_numbers", mapper.createArrayNode().add(tracking));
        f.set("line_items", mapper.createArrayNode().add(mapper.createObjectNode().put("id", Long.parseLong(lineId))
            .put("admin_graphql_api_id", "gid://shopify/LineItem/" + lineId).put("quantity", 1)));
        return f;
    }

    private int unfulfilledShippedRaw() {
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId).addValue("main", mainLoc)
            .addValue("mainGid", TRACED_GID).addValue("mainNum", "877").addValue("ids", "{" + variantId + "}")
            .addValue("cancelWindowMinutes", 60).addValue("settle", false).addValue("holdMinutes", 30);
        List<Map<String, Object>> rows = named.queryForList(MainReconcileRules.EVALUATE_SQL, p);
        return ((Number) rows.get(0).get("unfulfilled_shipped_raw")).intValue();
    }

    private void insertClaim(String piece, String status) {
        jdbc.update("INSERT INTO shopify_inventory_adjustments " +
            "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, payload, status, error) " +
            "VALUES (?, gen_random_uuid(), ?, ?, -1, 'exchange_dispatch', ?, '{\"reason\":\"exchange_dispatch\",\"delta\":-1}'::jsonb, ?, ?)",
            tenantId, variantId, mainLoc, piece, status, "failed".equals(status) ? "Shopify said no" : null);
    }

    private void assertSkipped(String piece) {
        assertThat(jdbc.queryForMap("SELECT status, skip_reason FROM shopify_inventory_adjustments " +
            "WHERE trigger_type = 'exchange_dispatch' AND trigger_id = ?", piece))
            .containsEntry("status", "skipped").containsEntry("skip_reason", ShopifyExchangeHoldRules.SKIP_REASON);
        verify(shopifyGateway, never()).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), anyInt(), anyString(), anyString());
    }

    private String reference() {
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        StringBuilder sb = new StringBuilder("RR-");
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(ThreadLocalRandom.current().nextInt(alphabet.length())));
        return sb.toString();
    }
}
