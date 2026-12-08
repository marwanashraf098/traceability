package com.traceability.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Variant remap (Part A, approved 2026-12-08) — {@code POST /api/v1/ops/variant-remap}, the WHOLE app on app_user (RLS
 * on), real HTTP. Fixtures (written as postgres) mirror Allshades: a deleted variant D whose receipt's +N failed
 * "…because the product was deleted", pieces on D (available at Main, one out on a showroom transfer whose push left it
 * out, one sold with its −1 skipped arrival_not_counted), and D's live twin L (same product, title, options).
 *
 *   m1 dry run — the plan + a fresh Shopify read of L, nothing written, nothing sent
 *   m2 apply — in-custody pieces move to L (one variant_remapped event each, status / labels unchanged), the dead claim
 *      superseded_by_repair, ONE new receiving claim on (receipt, L, Main) sent once (+N, activate first), the away
 *      piece's transfer line moved to L, the sold piece stays on D and its skipped −1 is never re-queued; a re-run
 *      sends nothing
 *   m6 after the remap, the away piece comes back from its transfer: it lands on L's transfer line, no Shopify +1
 *      (its departure never left Shopify's count — the transfer push left it out), and no alert but the expected
 *      transfer_stock_not_removed
 *   m3 twin guard — Shopify's L at Main ≠ Traced's target → refused, nothing written or sent
 *   m4 a piece in custody that can't move (reserved) → refused
 *   m5 X-Ops-Secret required
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VariantRemapHttpAppUserTest {

    static final String OPS = "ops-secret-remap-test";
    static final String SCOPES = "read_orders,write_inventory,read_products,write_locations,read_locations";
    static final String DELETED = "Activation at the Traced location failed (adjust not sent): inventoryActivate failed: " +
        "The product couldn't be stocked at Traced Main Warehouse because the product was deleted.";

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
        r.add("traced.ops-secret", () -> OPS);
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate appJdbc;
    @Autowired ShopifyInventoryService inventory;
    @Autowired ExceptionService exceptions;
    @Autowired TransferService transfers;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    final ObjectMapper mapper = new ObjectMapper();
    final AtomicInteger seq = new AtomicInteger();
    JdbcTemplate owner;

    record T(UUID tenant, UUID store, String shop, UUID main, UUID showroom, String traced, UUID user,
             UUID dead, String deadItem, UUID live, String liveItem) {}

    @BeforeAll
    void ownerJdbc() {
        owner = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void stubs() {
        Mockito.reset(shopifyGateway, tokenProvider);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    @Test
    void m0_theAppRunsAsAppUser() {
        assertThat(appJdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("app_user");
    }

    // ── m1 ────────────────────────────────────────────────────────────────────────

    @Test
    void m1_dryRun_freshTwinRead_nothingWrittenOrSent() throws Exception {
        T t = tenant("m1");
        Fx f = allshadesShape(t);
        twinAtMain(t, 0, 0);

        JsonNode res = post(t, false);

        assertThat(res.get("mode").asText()).isEqualTo("dry_run");
        JsonNode p = res.get("pairs").get(0);
        assertThat(p.get("status").asText()).as(p.toString()).isEqualTo("would_apply");
        assertThat(p.get("moving").get("available").asInt()).isEqualTo(3);
        assertThat(p.get("moving").get("out_on_transfer").asInt()).isEqualTo(1);
        assertThat(p.get("staying").get("sold").asInt()).isEqualTo(1);
        assertThat(p.get("receipts").get(0).get("receiptId").asText()).isEqualTo(f.receipt().toString());
        assertThat(p.get("receipts").get(0).get("delta").asInt()).isEqualTo(4);
        assertThat(p.get("twin").get("onHand").asInt()).isZero();
        assertThat(p.get("twin").get("active").asBoolean()).isTrue();
        assertThat(p.get("twinTarget").asInt()).isZero();
        assertThat(p.get("expectedAfter").asInt()).isEqualTo(4);
        verify(shopifyGateway, times(1)).fetchMainLevels(eq(t.shop()), eq("tok"), eq(t.traced()), eq(List.of(t.liveItem())));

        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ?", t.dead())).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM piece_events WHERE tenant_id = ? AND event_type = 'variant_remapped'", t.tenant())).isZero();
        assertThat(owner.queryForObject("SELECT status FROM shopify_inventory_adjustments WHERE id = ?", String.class, f.deadClaim()))
            .isEqualTo("failed");
        assertThat(count("SELECT count(*) FROM shopify_inventory_adjustments WHERE variant_id = ?", t.live())).isZero();
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
        verify(shopifyGateway, never()).activateInventoryItem(any(), any(), any(), any(), any());
    }

    // ── m2 ────────────────────────────────────────────────────────────────────────

    @Test
    void m2_apply_movesCustodyPieces_sendsOnePlusN_soldSkipStays_rerunSendsNothing() throws Exception {
        T t = tenant("m2");
        Fx f = allshadesShape(t);
        twinAtMain(t, 0, 0);
        Map<String, Map<String, Object>> labelsBefore = labels(t);

        JsonNode res = post(t, true);

        JsonNode p = res.get("pairs").get(0);
        assertThat(p.get("status").asText()).as(p.toString()).isEqualTo("applied");
        assertThat(p.get("sends").get(f.receipt().toString()).asText()).isEqualTo("applied");

        // Pieces: the 4 in custody moved, status unchanged; the sold one stays on D.
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ? AND status = 'available'", t.live())).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ? AND status = 'out_on_transfer'", t.live())).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT variant_id FROM pieces WHERE id = ?", UUID.class, f.sold())).isEqualTo(t.dead());
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ?", t.dead())).isEqualTo(1);
        List<Map<String, Object>> events = owner.queryForList(
            "SELECT piece_id, from_status::text AS f, to_status::text AS t, metadata FROM piece_events " +
            "WHERE tenant_id = ? AND event_type = 'variant_remapped'", t.tenant());
        assertThat(events).hasSize(4);
        for (Map<String, Object> e : events) {
            assertThat(e.get("f")).isEqualTo(e.get("t"));
            JsonNode meta = mapper.readTree(e.get("metadata").toString());
            assertThat(meta.get("from_variant").asText()).isEqualTo(t.dead().toString());
            assertThat(meta.get("to_variant").asText()).isEqualTo(t.live().toString());
            assertThat(meta.get("reason").asText()).isEqualTo(VariantRemapService.REASON);
        }
        // Labels keep working: barcode and short code unchanged.
        assertThat(labels(t)).isEqualTo(labelsBefore);

        // Claims: the dead one superseded (kept), ONE new claim on (receipt, L, Main), applied, sent once.
        Map<String, Object> dead = owner.queryForMap("SELECT status, superseded_at, next_attempt_at FROM shopify_inventory_adjustments WHERE id = ?", f.deadClaim());
        assertThat(dead.get("status")).isEqualTo("superseded_by_repair");
        assertThat(dead.get("superseded_at")).isNotNull();
        assertThat(dead.get("next_attempt_at")).isNull();
        Map<String, Object> live = owner.queryForMap("SELECT status, delta, trigger_type, trigger_id, location_id FROM shopify_inventory_adjustments WHERE variant_id = ?", t.live());
        assertThat(live).containsEntry("status", "applied").containsEntry("delta", 4)
            .containsEntry("trigger_type", "receiving_session").containsEntry("trigger_id", f.receipt().toString())
            .containsEntry("location_id", t.main());
        verify(shopifyGateway, times(1)).activateInventoryItem(eq(t.shop()), eq("tok"), eq(t.liveItem()), eq(t.traced()), anyString());
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(eq(t.shop()), eq("tok"), eq(t.liveItem()), eq(t.traced()),
            eq(4), anyString(), anyString());
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), eq(t.deadItem()), any(), anyInt(), any(), any());

        // The away piece's transfer row now points at L's line; D's empty line is gone.
        assertThat(owner.queryForObject("SELECT tl.variant_id FROM transfer_pieces tp JOIN transfer_lines tl ON tl.id = tp.line_id " +
            "WHERE tp.piece_id = ?", UUID.class, f.away())).isEqualTo(t.live());
        assertThat(owner.queryForObject("SELECT qty_out FROM transfer_lines WHERE transfer_id = ? AND variant_id = ?",
            Integer.class, f.transfer(), t.live())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM transfer_lines WHERE transfer_id = ? AND variant_id = ?", f.transfer(), t.dead())).isZero();

        // The sold piece's skipped −1 is never re-queued — not by the arrival, not by the sweep or the retry pass.
        TenantContext.runAs(t.tenant(), () -> inventory.sweepPieceClaims(t.tenant()));
        TenantContext.runAs(t.tenant(), inventory::retryDueIncrements);
        assertThat(owner.queryForMap("SELECT status, skip_reason FROM shopify_inventory_adjustments WHERE id = ?", f.soldClaim()))
            .containsEntry("status", "skipped").containsEntry("skip_reason", PieceShopifyRules.ARRIVAL_NOT_COUNTED);
        verify(shopifyGateway, never()).pushPieceSold(any(), any(), any(), any(), anyInt(), any(), any());

        // An audit row, no actor (ops).
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'variant_remap'", t.tenant())).isEqualTo(1);

        // Re-run: nothing left to move, nothing sent again.
        JsonNode again = post(t, true).get("pairs").get(0);
        assertThat(again.get("status").asText()).isEqualTo("refused");
        assertThat(again.get("reason").asText()).isEqualTo("no_pieces_to_move");
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
    }

    // ── m3 ────────────────────────────────────────────────────────────────────────

    @Test
    void m3_twinGuardMismatch_refused_nothingWrittenOrSent() throws Exception {
        T t = tenant("m3");
        Fx f = allshadesShape(t);
        twinAtMain(t, 2, 0);   // Shopify shows 2 at Main for L; Traced's target for L is 0

        for (boolean apply : new boolean[] { false, true }) {
            JsonNode p = post(t, apply).get("pairs").get(0);
            assertThat(p.get("status").asText()).isEqualTo("refused");
            assertThat(p.get("reason").asText()).isEqualTo("twin_mismatch");
            assertThat(p.get("twinTarget").asInt()).isZero();
            assertThat(p.get("twinCompared").asInt()).isEqualTo(2);
        }
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ?", t.dead())).isEqualTo(5);
        assertThat(owner.queryForObject("SELECT status FROM shopify_inventory_adjustments WHERE id = ?", String.class, f.deadClaim()))
            .isEqualTo("failed");
        assertThat(count("SELECT count(*) FROM shopify_inventory_adjustments WHERE variant_id = ?", t.live())).isZero();
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
        verify(shopifyGateway, never()).activateInventoryItem(any(), any(), any(), any(), any());

        // Damaged at Main is left out of the comparison (on_hand − damaged): 2 on hand, 2 damaged → matches.
        twinAtMain(t, 2, 2);
        assertThat(post(t, false).get("pairs").get(0).get("status").asText()).isEqualTo("would_apply");
    }

    // ── m4 ────────────────────────────────────────────────────────────────────────

    @Test
    void m4_aPieceInCustodyThatCantMove_refused() throws Exception {
        T t = tenant("m4");
        Fx f = allshadesShape(t);
        owner.update("UPDATE pieces SET status = 'reserved' WHERE id = ?", f.available().get(0));
        twinAtMain(t, 0, 0);

        JsonNode p = post(t, true).get("pairs").get(0);
        assertThat(p.get("status").asText()).isEqualTo("refused");
        assertThat(p.get("reason").asText()).isEqualTo("pieces_in_reserved");
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ?", t.dead())).isEqualTo(5);
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
    }

    // ── m5 ────────────────────────────────────────────────────────────────────────

    @Test
    void m5_opsSecretRequired() {
        T t = tenant("m5");
        allshadesShape(t);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = rest.exchange("/api/v1/ops/variant-remap", HttpMethod.POST,
            new HttpEntity<>(body(t, true), h), String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(403);
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ?", t.dead())).isEqualTo(5);
    }

    // ── m6 ────────────────────────────────────────────────────────────────────────

    @Test
    void m6_awayPieceReturnsAfterRemap_landsOnLiveLine_noPlusOne_onlyTheExpectedAlert() throws Exception {
        T t = tenant("m6");
        Fx f = allshadesShape(t);
        twinAtMain(t, 0, 0);
        Set<String> alertsBefore = alertTypes(t);

        assertThat(post(t, true).get("pairs").get(0).get("status").asText()).isEqualTo("applied");
        Set<String> afterApply = alertTypes(t);
        afterApply.removeAll(alertsBefore);
        assertThat(afterApply).as("new alerts after the remap").containsExactly("transfer_stock_not_removed");

        String barcode = owner.queryForObject("SELECT barcode FROM pieces WHERE id = ?", String.class, f.away());
        TransferService.ScanBackResult back = TenantContext.runAs(t.tenant(), () -> {
            transfers.beginReconcile(f.transfer(), t.user());
            return transfers.reconcileScanBack(f.transfer(), barcode, "good", t.user());
        });
        assertThat(back.success()).as(String.valueOf(back)).isTrue();
        // The return's Shopify decision is @Async: run it once more and wait, so "no +1" is decided, not raced.
        inventory.onTransferReturn(t.tenant(), f.away(), f.transfer(), t.main()).get();

        // On the live variant's line; the dead variant has no line on this transfer.
        assertThat(owner.queryForMap("SELECT qty_out, qty_returned_good FROM transfer_lines WHERE transfer_id = ? AND variant_id = ?",
            f.transfer(), t.live())).containsEntry("qty_out", 1).containsEntry("qty_returned_good", 1);
        assertThat(count("SELECT count(*) FROM transfer_lines WHERE transfer_id = ? AND variant_id = ?", f.transfer(), t.dead())).isZero();
        assertThat(owner.queryForMap("SELECT status::text AS s, variant_id, current_location_id FROM pieces WHERE id = ?", f.away()))
            .containsEntry("s", "available").containsEntry("variant_id", t.live()).containsEntry("current_location_id", t.main());

        // No Shopify +1: only the remap's own +4 ever went out.
        assertThat(count("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = 'transfer_return'",
            t.tenant())).isZero();
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
        verify(shopifyGateway, never()).pushPieceIncrement(any(), any(), any(), any(), anyInt(), any(), any(), any());

        // No error, no alert beyond the expected one.
        Set<String> afterReturn = alertTypes(t);
        afterReturn.removeAll(alertsBefore);
        assertThat(afterReturn).as("new alerts after the return").isSubsetOf(Set.of("transfer_stock_not_removed"));
    }

    private Set<String> alertTypes(T t) {
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> e : TenantContext.runAs(t.tenant(), () -> exceptions.detectAllOpen())) {
            out.add(String.valueOf(e.get("type")));
        }
        return out;
    }

    // ── helpers ───────────────────────────────────────────────────────────────────

    private JsonNode post(T t, boolean apply) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Ops-Secret", OPS);
        ResponseEntity<String> r = rest.exchange("/api/v1/ops/variant-remap", HttpMethod.POST,
            new HttpEntity<>(body(t, apply), h), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return mapper.readTree(r.getBody());
    }

    private static String body(T t, boolean apply) {
        return "{\"tenantId\":\"" + t.tenant() + "\",\"apply\":" + apply + ",\"pairs\":[{\"deadVariantId\":\"" + t.dead() +
            "\",\"liveVariantId\":\"" + t.live() + "\"}]}";
    }

    private void twinAtMain(T t, int onHand, int damaged) {
        when(shopifyGateway.fetchMainLevels(eq(t.shop()), any(), eq(t.traced()), eq(List.of(t.liveItem()))))
            .thenReturn(List.of(new ShopifyGateway.MainLevel(t.liveItem(), true, onHand, onHand - damaged, 0, damaged)));
    }

    private int count(String sql, Object... args) {
        Integer n = owner.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private Map<String, Map<String, Object>> labels(T t) {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        for (Map<String, Object> r : owner.queryForList("SELECT id, barcode, short_code FROM pieces WHERE tenant_id = ?", t.tenant())) {
            out.put((String) r.get("id"), Map.of("barcode", r.get("barcode"), "short_code", r.get("short_code")));
        }
        return out;
    }

    private T tenant(String name) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), main = UUID.randomUUID(), showroom = UUID.randomUUID();
        UUID user = UUID.randomUUID(), product = UUID.randomUUID(), dead = UUID.randomUUID(), live = UUID.randomUUID();
        String shop = name + "-" + tenant.toString().substring(0, 6) + ".myshopify.com";
        String traced = "gid://shopify/Location/9127" + (1000 + seq.incrementAndGet());
        String deadItem = "gid://shopify/InventoryItem/dead-" + dead.toString().substring(0, 6);
        String liveItem = "gid://shopify/InventoryItem/live-" + live.toString().substring(0, 6);
        owner.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant " + name);
        owner.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            user, tenant, name + "-" + tenant.toString().substring(0, 6) + "@test.local");
        owner.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes, last_sync_at) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', ?, now())", store, tenant, shop, SCOPES);
        owner.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", main, tenant, traced);
        owner.update("INSERT INTO locations (id, tenant_id, name, type) VALUES (?, ?, 'Showroom', 'warehouse')", showroom, tenant);
        owner.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Jacket', 'active')",
            product, tenant, store, "gid://shopify/Product/" + shop);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, raw, shopify_inventory_item_id) " +
            "VALUES (?, ?, ?, ?, 'S/M / Crimson', ?, '{\"option1\":\"S/M\",\"option2\":\"Crimson\"}'::jsonb, ?)",
            dead, tenant, product, "gid://shopify/ProductVariant/1" + seq.incrementAndGet(), "SKU-" + name, deadItem);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, raw, shopify_inventory_item_id) " +
            "VALUES (?, ?, ?, ?, 'S/M / Crimson', ?, '{\"option1\":\"S/M\",\"option2\":\"Crimson\"}'::jsonb, ?)",
            live, tenant, product, "gid://shopify/ProductVariant/2" + seq.incrementAndGet(), "SKU-" + name, liveItem);
        return new T(tenant, store, shop, main, showroom, traced, user, dead, deadItem, live, liveItem);
    }

    record Fx(UUID receipt, long deadClaim, List<String> available, String away, String sold, long soldClaim, UUID transfer) {}

    /** D's receipt (+5 failed: the product was deleted), 3 available at Main, 1 out on a showroom transfer whose push
     *  left it out (arrival_not_counted), 1 sold (its −1 skipped arrival_not_counted). */
    private Fx allshadesShape(T t) {
        UUID receipt = UUID.randomUUID();
        owner.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.tenant(), t.user(), t.main());
        Long deadClaim = owner.queryForObject("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, " +
            "delta, trigger_type, trigger_id, payload, status, attempt_count, failure_class, error, first_attempt_at, next_attempt_at, " +
            "created_at) VALUES (?, ?, ?, ?, 5, 'receiving_session', ?, '{\"reason\":\"received\",\"delta\":5}'::jsonb, 'failed', 5, " +
            "'never_sent', ?, now() - interval '3 days', NULL, now() - interval '3 days') RETURNING id",
            Long.class, t.tenant(), UUID.randomUUID(), t.dead(), t.main(), receipt.toString(), DELETED);
        List<String> available = new ArrayList<>();
        for (int i = 0; i < 3; i++) available.add(piece(t, receipt, "available", t.main()));
        String away = piece(t, receipt, "out_on_transfer", t.showroom());
        String sold = piece(t, receipt, "sold", t.main());
        Long soldClaim = owner.queryForObject("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, " +
            "delta, trigger_type, trigger_id, status, skip_reason) VALUES (?, ?, ?, ?, -1, 'piece_sold', ?, 'skipped', ?) RETURNING id",
            Long.class, t.tenant(), UUID.randomUUID(), t.dead(), t.main(), sold + ":" + UUID.randomUUID(),
            PieceShopifyRules.ARRIVAL_NOT_COUNTED);

        UUID transfer = UUID.randomUUID(), line = UUID.randomUUID();
        owner.update("INSERT INTO transfers (id, tenant_id, transfer_type, transfer_mode, shopify_sync_mode, destination_location_id, " +
            "status, created_by, sent_at) VALUES (?, ?, 'showroom', 'round_trip', 'remove', ?, 'sent', ?, now() - interval '1 day')", transfer, t.tenant(), t.showroom(), t.user());
        owner.update("INSERT INTO transfer_lines (id, tenant_id, transfer_id, variant_id, qty_out) VALUES (?, ?, ?, ?, 1)",
            line, t.tenant(), transfer, t.dead());
        owner.update("INSERT INTO transfer_pieces (tenant_id, transfer_id, line_id, piece_id, from_location_id) VALUES (?, ?, ?, ?, ?)",
            t.tenant(), transfer, line, away, t.main());
        owner.update("INSERT INTO transfer_shopify_syncs (tenant_id, transfer_id, location_id, status, pushed_at, payload) " +
            "VALUES (?, ?, ?, 'pushed', now() - interval '1 day', ?::jsonb)", t.tenant(), transfer, t.main(),
            "{\"excluded\":[{\"piece_id\":\"" + away + "\",\"variant_id\":\"" + t.dead() + "\",\"reason\":\"arrival_not_counted\"}]}");
        return new Fx(receipt, deadClaim, available, away, sold, soldClaim, transfer);
    }

    private String piece(T t, UUID receipt, String status, UUID location) {
        int k = seq.incrementAndGet();
        String id = "01VR" + UUID.randomUUID().toString().replace("-", "").substring(0, 22).toUpperCase();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, receipt_id) " +
            "VALUES (?, ?, ?, ?::piece_status, ?, ?, ?, ?)",
            id, t.tenant(), t.dead(), status, "PS-" + id, String.format("V%07d", k), location, receipt);
        return id;
    }
}
