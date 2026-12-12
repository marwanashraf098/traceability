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
import org.mockito.ArgumentCaptor;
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
 * Transfer departure catch-up (V296, approved by Marawan 2026-12-12, Allshades) — {@code POST /api/v1/ops/transfer-catch-up},
 * the WHOLE app on app_user (RLS on), real HTTP. Fixture: variant L whose receipt's +N APPLIED at Main (so Shopify counts
 * at Main), 1 piece available at Main, 2 pieces out on a send-and-back trip in 'remove' mode whose send claim was pushed
 * but left both out (arrival_not_counted at the time) — Shopify counts them at Main while they are away, and so does
 * Main reconcile's target (3).
 *
 *   c1 dry run — both eligible, −2 for L, nothing written, nothing sent
 *   c2 apply — ONE catch-up row (kind catch_up) pushed once through pushTransferOut (−2 for L at Main, its own key);
 *      Main reconcile's target drops to 1; the transfer_stock_not_removed alert clears; an audit row; a second run is
 *      refused (departure_already_removed) and sends nothing
 *   c3 all or nothing — a piece whose arrival never reached Shopify refuses the run; nothing claimed, nothing sent
 *   c4 after the catch-up, a piece coming back gets its +1 (its departure now reached Shopify)
 *   c5 the push gate — arrival still on its way → nothing sent, the row stays queued (no attempt spent); once it
 *      applies, the row is sent; a piece back before the send → taken out, the row skipped piece_returned
 *   c6 the remap (Part B) claims the away piece's catch-up in its transaction: +2 arrival, then −1 departure
 *   c7 X-Ops-Secret required
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TransferCatchUpHttpAppUserTest {

    static final String OPS = "ops-secret-catch-up-test";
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
    @Autowired TransferShopifySync transferSync;
    @Autowired MainReconcileService mainReconcile;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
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
             UUID variant, String item) {}

    record Fx(UUID receipt, String atMain, List<String> away, UUID transfer) {}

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
    void c0_theAppRunsAsAppUser() {
        assertThat(appJdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("app_user");
    }

    @Test
    void c1_dryRun_bothEligible_nothingWrittenOrSent() throws Exception {
        T t = tenant("c1");
        Fx f = awayShape(t);

        JsonNode res = post(t, f.away(), false);

        assertThat(res.get("mode").asText()).isEqualTo("dry_run");
        assertThat(res.get("refused").isNull()).as(res.toString()).isTrue();
        for (JsonNode p : res.get("pieces")) assertThat(p.get("eligible").asBoolean()).as(p.toString()).isTrue();
        assertThat(res.get("decrementByVariant").get(t.variant().toString()).asInt()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM transfer_shopify_syncs WHERE transfer_id = ? AND kind = 'catch_up'", f.transfer())).isZero();
        verify(shopifyGateway, never()).pushTransferOut(any(), any(), any(), any(), any(), any());
    }

    @Test
    void c2_apply_onePushOfMinusTwo_targetDrops_alertClears_rerunRefused() throws Exception {
        T t = tenant("c2");
        Fx f = awayShape(t);
        assertThat(target(t)).isEqualTo(3);
        assertThat(alertTypes(t)).contains("transfer_stock_not_removed");

        JsonNode res = post(t, f.away(), true);

        assertThat(res.get("refused").isNull()).as(res.toString()).isTrue();
        assertThat(res.get("syncs")).hasSize(1);
        assertThat(res.get("syncs").get(0).get("status").asText()).isEqualTo("pushed");
        Map<String, Object> row = owner.queryForMap(
            "SELECT kind, status, batch_id, attempt_count, deltas::text AS deltas, piece_ids::text AS piece_ids, " +
            "payload->'catch_up'->>'source' AS source FROM transfer_shopify_syncs WHERE transfer_id = ? AND kind = 'catch_up'",
            f.transfer());
        assertThat(row).containsEntry("status", "pushed").containsEntry("attempt_count", 1).containsEntry("source", "ops");
        assertThat(row.get("batch_id")).isNull();
        assertThat(mapper.readTree((String) row.get("deltas")).get(t.variant().toString()).asInt()).isEqualTo(2);
        for (String p : f.away()) assertThat((String) row.get("piece_ids")).contains(p);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ShopifyGateway.InventoryDelta>> deltas = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(shopifyGateway, times(1)).pushTransferOut(eq(t.shop()), eq("tok"), deltas.capture(), eq(t.traced()),
            eq("traced://transfer/" + f.transfer()), key.capture());
        assertThat(deltas.getValue()).containsExactly(new ShopifyGateway.InventoryDelta(t.item(), -2));
        assertThat(key.getValue()).isNotEqualTo(ShopifyGateway.idempotencyKey(t.tenant(), "transfer_out",
            f.transfer().toString(), null, t.traced()));

        // The send claim is untouched; Main reconcile now leaves the two away pieces out; the alert clears.
        assertThat(owner.queryForObject("SELECT status FROM transfer_shopify_syncs WHERE transfer_id = ? AND kind = 'send'",
            String.class, f.transfer())).isEqualTo("pushed");
        assertThat(target(t)).isEqualTo(1);
        assertThat(alertTypes(t)).doesNotContain("transfer_stock_not_removed", "void_hold_sync_failed");
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'transfer_departure_catch_up'",
            t.tenant())).isEqualTo(1);

        JsonNode again = post(t, f.away(), true);
        assertThat(again.get("refused").asText()).isEqualTo("pieces_not_eligible");
        assertThat(again.get("pieces").get(0).get("reason").asText()).isEqualTo("departure_already_removed");
        verify(shopifyGateway, times(1)).pushTransferOut(any(), any(), any(), any(), any(), any());
    }

    @Test
    void c3_allOrNothing_aPieceWhoseArrivalNeverCounted_refusesTheRun() throws Exception {
        T t = tenant("c3");
        Fx f = awayShape(t);
        // A second receipt whose +1 failed for good: its piece's arrival never reached Shopify.
        UUID receipt = UUID.randomUUID();
        owner.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.tenant(), t.user(), t.main());
        owner.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, status, attempt_count, failure_class, error) VALUES (?, ?, ?, ?, 1, " +
            "'receiving_session', ?, 'failed', 5, 'rejected', 'nope')",
            t.tenant(), UUID.randomUUID(), t.variant(), t.main(), receipt.toString());
        String never = piece(t, t.variant(), receipt, "out_on_transfer", t.showroom());
        addToTransfer(t, f.transfer(), never);

        List<String> both = new ArrayList<>(f.away());
        both.add(never);
        JsonNode res = post(t, both, true);

        assertThat(res.get("refused").asText()).isEqualTo("pieces_not_eligible");
        JsonNode bad = null;
        for (JsonNode p : res.get("pieces")) if (never.equals(p.get("pieceId").asText())) bad = p;
        assertThat(bad.get("eligible").asBoolean()).isFalse();
        assertThat(bad.get("reason").asText()).isEqualTo(PieceShopifyRules.ARRIVAL_NOT_COUNTED);
        assertThat(count("SELECT count(*) FROM transfer_shopify_syncs WHERE transfer_id = ? AND kind = 'catch_up'", f.transfer())).isZero();
        verify(shopifyGateway, never()).pushTransferOut(any(), any(), any(), any(), any(), any());
    }

    @Test
    void c4_afterTheCatchUp_aReturningPieceGetsItsPlusOne() throws Exception {
        T t = tenant("c4");
        Fx f = awayShape(t);
        assertThat(post(t, f.away(), true).get("syncs").get(0).get("status").asText()).isEqualTo("pushed");

        String piece = f.away().get(0);
        String barcode = owner.queryForObject("SELECT barcode FROM pieces WHERE id = ?", String.class, piece);
        TransferService.ScanBackResult back = TenantContext.runAs(t.tenant(), () -> {
            transfers.beginReconcile(f.transfer(), t.user());
            return transfers.reconcileScanBack(f.transfer(), barcode, "good", t.user());
        });
        assertThat(back.success()).as(String.valueOf(back)).isTrue();
        // The scan-back sends the +1 itself (async, after commit).
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() ->
            count("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
                "AND trigger_type = 'transfer_return' AND status = 'applied'", t.tenant()) == 1);
        // The one still away stays out of the target; the returned one is back in it: 1 + 1.
        assertThat(target(t)).isEqualTo(2);
    }

    @Test
    void c5_pushGate_waitsForTheArrival_thenSends_andSkipsAPieceThatCameBack() throws Exception {
        T t = tenant("c5");
        Fx f = awayShape(t);
        // Shopify counts at Main through another receipt's applied +1 (the store's setup) …
        owner.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, status, applied_at, created_at) VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, " +
            "'applied', now() - interval '2 days', now() - interval '2 days')",
            t.tenant(), UUID.randomUUID(), t.variant(), t.main(), UUID.randomUUID().toString());
        // … while this receipt's arrival is still on its way: its claim queued again (as the remap's new claim is).
        owner.update("UPDATE shopify_inventory_adjustments SET status = 'queued', applied_at = NULL " +
            "WHERE tenant_id = ? AND trigger_type = 'receiving_session' AND trigger_id = ?", t.tenant(), f.receipt().toString());

        UUID syncId = claim(t, List.of(f.away().get(0)));
        TenantContext.runAs(t.tenant(), () -> transferSync.pushNow(t.tenant(), syncId));
        assertThat(owner.queryForMap("SELECT status, attempt_count FROM transfer_shopify_syncs WHERE id = ?", syncId))
            .containsEntry("status", "queued").containsEntry("attempt_count", 0);
        verify(shopifyGateway, never()).pushTransferOut(any(), any(), any(), any(), any(), any());

        owner.update("UPDATE shopify_inventory_adjustments SET status = 'applied', applied_at = now() " +
            "WHERE tenant_id = ? AND trigger_type = 'receiving_session' AND trigger_id = ?", t.tenant(), f.receipt().toString());
        TenantContext.runAs(t.tenant(), () -> transferSync.pushNow(t.tenant(), syncId));
        assertThat(owner.queryForObject("SELECT status FROM transfer_shopify_syncs WHERE id = ?", String.class, syncId))
            .isEqualTo("pushed");
        verify(shopifyGateway, times(1)).pushTransferOut(any(), any(), any(), any(), any(), any());

        // A piece back before its catch-up is sent: taken out, nothing owed.
        UUID second = claim(t, List.of(f.away().get(1)));
        owner.update("UPDATE pieces SET status = 'available', current_location_id = ? WHERE id = ?", t.main(), f.away().get(1));
        owner.update("UPDATE transfer_pieces SET outcome = 'returned_good' WHERE piece_id = ?", f.away().get(1));
        TenantContext.runAs(t.tenant(), () -> transferSync.pushNow(t.tenant(), second));
        assertThat(owner.queryForMap("SELECT status, reason FROM transfer_shopify_syncs WHERE id = ?", second))
            .containsEntry("status", "skipped").containsEntry("reason", TransferShopifySync.PIECE_RETURNED);
        verify(shopifyGateway, times(1)).pushTransferOut(any(), any(), any(), any(), any(), any());
    }

    @Test
    void c6_remap_claimsTheAwayPiecesCatchUp_inItsTransaction() throws Exception {
        T t = tenant("c6");
        UUID dead = UUID.randomUUID();
        String deadItem = "gid://shopify/InventoryItem/dead-" + dead.toString().substring(0, 6);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) " +
            "SELECT ?, tenant_id, product_id, ?, title, sku, ? FROM variants WHERE id = ?",
            dead, "gid://shopify/ProductVariant/9" + seq.incrementAndGet(), deadItem, t.variant());
        UUID receipt = UUID.randomUUID();
        owner.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.tenant(), t.user(), t.main());
        owner.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, payload, status, attempt_count, failure_class, error) VALUES (?, ?, ?, ?, 2, " +
            "'receiving_session', ?, '{\"reason\":\"received\",\"delta\":2}'::jsonb, 'failed', 5, 'never_sent', ?)",
            t.tenant(), UUID.randomUUID(), dead, t.main(), receipt.toString(), DELETED);
        piece(t, dead, receipt, "available", t.main());
        String away = piece(t, dead, receipt, "out_on_transfer", t.showroom());
        UUID transfer = transfer(t, dead, List.of(away));
        // Shopify counts at Main through another variant's applied receiving (the store setup); L is empty at Main.
        UUID other = UUID.randomUUID();
        owner.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, status, applied_at) VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, 'applied', now())",
            t.tenant(), UUID.randomUUID(), t.variant(), t.main(), other.toString());
        when(shopifyGateway.fetchMainLevels(eq(t.shop()), any(), eq(t.traced()), eq(List.of(t.item()))))
            .thenReturn(List.of(new ShopifyGateway.MainLevel(t.item(), true, 0, 0, 0, 0)));

        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Ops-Secret", OPS);
        ResponseEntity<String> r = rest.exchange("/api/v1/ops/variant-remap", HttpMethod.POST, new HttpEntity<>(
            "{\"tenantId\":\"" + t.tenant() + "\",\"apply\":true,\"pairs\":[{\"deadVariantId\":\"" + dead +
                "\",\"liveVariantId\":\"" + t.variant() + "\"}]}", h), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        JsonNode p = mapper.readTree(r.getBody()).get("pairs").get(0);
        assertThat(p.get("status").asText()).as(p.toString()).isEqualTo("applied");
        assertThat(p.get("transferCatchUp").asInt()).isEqualTo(1);
        assertThat(p.get("expectedAfter").asInt()).isEqualTo(1);

        Map<String, Object> row = owner.queryForMap("SELECT status, payload->'catch_up'->>'source' AS source, " +
            "deltas::text AS deltas FROM transfer_shopify_syncs WHERE transfer_id = ? AND kind = 'catch_up'", transfer);
        assertThat(row).containsEntry("status", "pushed").containsEntry("source", VariantRemapService.CATCH_UP_SOURCE);
        assertThat(mapper.readTree((String) row.get("deltas")).get(t.variant().toString()).asInt()).isEqualTo(1);
        var order = inOrder(shopifyGateway);
        order.verify(shopifyGateway).adjustInventoryQuantities(eq(t.shop()), eq("tok"), eq(t.item()), eq(t.traced()),
            eq(2), anyString(), anyString());
        order.verify(shopifyGateway).pushTransferOut(eq(t.shop()), eq("tok"),
            eq(List.of(new ShopifyGateway.InventoryDelta(t.item(), -1))), eq(t.traced()), anyString(), anyString());
        // Shopify +2 −1 = 1 = Main reconcile's target (the away piece no longer counted at Main).
        assertThat(target(t)).isEqualTo(1);
    }

    @Test
    void c7_opsSecretRequired() {
        T t = tenant("c7");
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = rest.exchange("/api/v1/ops/transfer-catch-up", HttpMethod.POST,
            new HttpEntity<>("{\"tenantId\":\"" + t.tenant() + "\",\"pieces\":[\"x\"]}", h), String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(403);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────

    private UUID claim(T t, List<String> pieces) {
        return TenantContext.runAs(t.tenant(), () -> new org.springframework.transaction.support.TransactionTemplate(txm)
            .execute(s -> transferSync.claimCatchUp(t.tenant(), pieces, "test", true).get(0)));
    }

    private int target(T t) {
        return TenantContext.runAs(t.tenant(), () -> mainReconcile.targetsFor(t.tenant(), t.shop(), t.main(), t.traced(),
            List.of(t.variant()), Map.of(t.variant(), 0)).get(t.variant()).target());
    }

    private Set<String> alertTypes(T t) {
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> e : TenantContext.runAs(t.tenant(), () -> exceptions.detectAllOpen())) {
            out.add(String.valueOf(e.get("type")));
        }
        return out;
    }

    private JsonNode post(T t, List<String> pieces, boolean apply) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Ops-Secret", OPS);
        String body = "{\"tenantId\":\"" + t.tenant() + "\",\"apply\":" + apply + ",\"pieces\":" + mapper.writeValueAsString(pieces) + "}";
        ResponseEntity<String> r = rest.exchange("/api/v1/ops/transfer-catch-up", HttpMethod.POST,
            new HttpEntity<>(body, h), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return mapper.readTree(r.getBody());
    }

    private int count(String sql, Object... args) {
        Integer n = owner.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private T tenant(String name) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), main = UUID.randomUUID(), showroom = UUID.randomUUID();
        UUID user = UUID.randomUUID(), product = UUID.randomUUID(), variant = UUID.randomUUID();
        String shop = name + "-" + tenant.toString().substring(0, 6) + ".myshopify.com";
        String traced = "gid://shopify/Location/8127" + (1000 + seq.incrementAndGet());
        String item = "gid://shopify/InventoryItem/live-" + variant.toString().substring(0, 6);
        owner.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant " + name);
        owner.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            user, tenant, name + "-" + tenant.toString().substring(0, 6) + "@test.local");
        owner.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes, last_sync_at) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', ?, now())", store, tenant, shop, SCOPES);
        owner.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", main, tenant, traced);
        owner.update("INSERT INTO locations (id, tenant_id, name, type) VALUES (?, ?, 'Lokal', 'warehouse')", showroom, tenant);
        owner.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Sweatpants', 'active')",
            product, tenant, store, "gid://shopify/Product/" + shop);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) " +
            "VALUES (?, ?, ?, ?, 'S / Light Heather Gray', ?, ?)",
            variant, tenant, product, "gid://shopify/ProductVariant/3" + seq.incrementAndGet(), "SKU-" + name, item);
        return new T(tenant, store, shop, main, showroom, traced, user, variant, item);
    }

    /** L's receipt (+3 applied at Main), 1 piece available at Main, 2 out on a round trip whose pushed send left them out. */
    private Fx awayShape(T t) {
        UUID receipt = UUID.randomUUID();
        owner.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.tenant(), t.user(), t.main());
        owner.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, payload, status, applied_at) VALUES (?, ?, ?, ?, 3, 'receiving_session', ?, " +
            "'{\"reason\":\"received\",\"delta\":3}'::jsonb, 'applied', now() - interval '1 hour')",
            t.tenant(), UUID.randomUUID(), t.variant(), t.main(), receipt.toString());
        String atMain = piece(t, t.variant(), receipt, "available", t.main());
        List<String> away = List.of(piece(t, t.variant(), receipt, "out_on_transfer", t.showroom()),
                                    piece(t, t.variant(), receipt, "out_on_transfer", t.showroom()));
        UUID transfer = transfer(t, t.variant(), away);
        return new Fx(receipt, atMain, away, transfer);
    }

    private UUID transfer(T t, UUID variant, List<String> away) {
        UUID transfer = UUID.randomUUID(), line = UUID.randomUUID();
        owner.update("INSERT INTO transfers (id, tenant_id, transfer_type, transfer_mode, shopify_sync_mode, destination_location_id, " +
            "status, created_by, sent_at) VALUES (?, ?, 'showroom', 'round_trip', 'remove', ?, 'sent', ?, now() - interval '1 day')",
            transfer, t.tenant(), t.showroom(), t.user());
        owner.update("INSERT INTO transfer_lines (id, tenant_id, transfer_id, variant_id, qty_out) VALUES (?, ?, ?, ?, ?)",
            line, t.tenant(), transfer, variant, away.size());
        StringBuilder excluded = new StringBuilder();
        for (String p : away) {
            owner.update("INSERT INTO transfer_pieces (tenant_id, transfer_id, line_id, piece_id, from_location_id) VALUES (?, ?, ?, ?, ?)",
                t.tenant(), transfer, line, p, t.main());
            if (excluded.length() > 0) excluded.append(',');
            excluded.append("{\"piece_id\":\"").append(p).append("\",\"variant_id\":\"").append(variant)
                .append("\",\"reason\":\"arrival_not_counted\"}");
        }
        owner.update("INSERT INTO transfer_shopify_syncs (tenant_id, transfer_id, location_id, status, pushed_at, payload) " +
            "VALUES (?, ?, ?, 'pushed', now() - interval '1 day', ?::jsonb)", t.tenant(), transfer, t.main(),
            "{\"excluded\":[" + excluded + "]}");
        return transfer;
    }

    private void addToTransfer(T t, UUID transfer, String piece) {
        UUID line = owner.queryForObject("SELECT id FROM transfer_lines WHERE transfer_id = ? LIMIT 1", UUID.class, transfer);
        owner.update("UPDATE transfer_lines SET qty_out = qty_out + 1 WHERE id = ?", line);
        owner.update("INSERT INTO transfer_pieces (tenant_id, transfer_id, line_id, piece_id, from_location_id) VALUES (?, ?, ?, ?, ?)",
            t.tenant(), transfer, line, piece, t.main());
    }

    private String piece(T t, UUID variant, UUID receipt, String status, UUID location) {
        int k = seq.incrementAndGet();
        String id = "01CU" + UUID.randomUUID().toString().replace("-", "").substring(0, 22).toUpperCase();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, receipt_id) " +
            "VALUES (?, ?, ?, ?::piece_status, ?, ?, ?, ?)",
            id, t.tenant(), variant, status, "PS-" + id, String.format("C%07d", k), location, receipt);
        return id;
    }
}
