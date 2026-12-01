package com.traceability.inventory;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.junit.jupiter.api.*;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Main reconcile — Shopify's damaged bucket (2026-12-01). Traced's target never counts damaged pieces; Shopify's on_hand
 * does. The compared base is on_hand − damaged ({@link MainReconcileRules#comparedOnHand}) for the delta, the brake and
 * the writer's stale check. Prod storm-eg 2026-11-21: a Lookup damage move made the old on_hand comparison write −1 to
 * available, then +1 back after Back to good.
 *
 * The damage move and Back to good go through the real PieceAdjustService (their Shopify move is the mocked gateway,
 * which moves the mock's levels as Shopify would); every reconcile run is the real service on an app_user connection.
 *
 *   d1  storm-eg: damage move applied → reconcile writes nothing
 *   d2  a damaged unit + a genuine difference on the same variant → only the genuine difference is written; the brake
 *       weighs the same base
 *   d3  Back to good after the damage move → no +1 echo (and nothing written while it was damaged)
 *   d4  the writer's stale check: a steady damaged unit doesn't trip it (d2); a damage move between the confirmed
 *       read and the fresh read does (changed_before_write, nothing sent)
 *   d5  no damaged units: numbers identical to the on_hand comparison
 *   d6  an inspection-damaged piece (never in Shopify): unchanged — in sync, damaged_only, no write
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MainReconcileDamagedTest {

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

    static final String SCOPES = "read_orders,write_inventory,read_products,write_locations,read_locations";
    static final String CUTOFF = "2026-11-01T00:00:00Z";

    @Autowired JdbcTemplate jdbc;               // postgres — fixtures only
    @Autowired PieceAdjustService adjust;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;

    JdbcTemplate appJdbc;
    DataSourceTransactionManager appTxm;

    final Map<String, ShopifyGateway.MainLevel> shopifyMain = new HashMap<>();
    /** One-shot answer for a fresh read: served once the run's own read has happened. */
    final Deque<ShopifyGateway.MainLevel> nextRead = new ArrayDeque<>();
    final AtomicInteger readsBeforeOverride = new AtomicInteger();
    final AtomicInteger seq = new AtomicInteger();

    record T(UUID tenant, UUID store, UUID main, String mainGid, UUID user, String shop) {}
    record V(UUID id, String item) {}

    @BeforeAll
    void appUser() {
        DataSource appDs = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        appJdbc = new JdbcTemplate(appDs);
        appTxm = new DataSourceTransactionManager(appDs);
    }

    MainReconcileService service() {
        MainReconcileService s = new MainReconcileService(appJdbc, appTxm, shopifyGateway, tokenProvider,
            new StoreRepository(appJdbc, appTxm));
        s.setReportOnly(false);
        s.setWriteShops("all");
        s.setPart1Since(CUTOFF);
        s.setEnabled(true);
        s.setShops("");
        s.setConfirmAfterMinutes(0);
        s.setPart1WindowDays(30);
        s.setDebounceSeconds(0);
        s.setQueueBatch(500);
        s.setAmbiguousHoldMinutes(60);
        s.setPendingStaleMinutes(15);
        return s;
    }

    @BeforeEach
    void stubs() {
        Mockito.reset(shopifyGateway, tokenProvider);
        shopifyMain.clear();
        nextRead.clear();
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        when(shopifyGateway.resolveInventoryItemIds(any(), any(), anyList())).thenReturn(Map.of());
        when(shopifyGateway.fetchMainLevels(any(), any(), any(), anyList())).thenAnswer(inv -> {
            List<String> ids = inv.getArgument(3);
            List<ShopifyGateway.MainLevel> out = new ArrayList<>();
            if (!nextRead.isEmpty() && readsBeforeOverride.getAndDecrement() <= 0) { out.add(nextRead.poll()); return out; }
            for (String id : ids) {
                ShopifyGateway.MainLevel l = shopifyMain.get(id);
                if (l != null) out.add(l);
            }
            return out;
        });
        when(shopifyGateway.fetchAvailableQuantities(any(), any(), any(), anyList())).thenAnswer(inv -> {
            List<ShopifyGateway.InventoryLevel> out = new ArrayList<>();
            for (Object item : (List<?>) inv.getArgument(3)) {
                ShopifyGateway.MainLevel l = shopifyMain.get((String) item);
                out.add(new ShopifyGateway.InventoryLevel((String) item, l == null ? 0 : l.available()));
            }
            return out;
        });
        // Shopify as it behaves: the reconcile write adjusts available (and so on_hand); the damage move and its
        // reverse move one unit between available and damaged (on_hand unchanged).
        doAnswer(inv -> { shift(inv.getArgument(2), inv.getArgument(4), 0); return null; })
            .when(shopifyGateway).pushMainReconcile(any(), any(), any(), any(), anyInt(), any(), any(), any());
        doAnswer(inv -> { shift(inv.getArgument(2), 0, inv.getArgument(4)); return null; })
            .when(shopifyGateway).moveAvailableToDamaged(any(), any(), any(), any(), anyInt(), any(), any(), any());
        doAnswer(inv -> { shift(inv.getArgument(2), 0, -(int) inv.getArgument(4)); return null; })
            .when(shopifyGateway).moveDamagedToAvailable(any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    /** available += adjust (on_hand too); then {@code toDamaged} units move available → damaged (on_hand unchanged). */
    private void shift(String item, int adjust, int toDamaged) {
        ShopifyGateway.MainLevel l = shopifyMain.get(item);
        if (l == null) return;
        shopifyMain.put(item, new ShopifyGateway.MainLevel(item, true, l.onHand() + adjust,
            l.available() + adjust - toDamaged, l.committed(), l.damaged() + toDamaged));
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── d1: the storm-eg sequence ─────────────────────────────────────────────────────────────────────────────

    @Test
    void d1_damageMoveApplied_reconcileWritesNothing() throws Exception {
        T t = tenant("d1");
        V v = variant(t);
        String a = piece(t, v, "available"), b = piece(t, v, "available"), c = piece(t, v, "available");
        level(v, 3, 3, 0, 0);
        MainReconcileService s = service();
        assertThat(onlyDiffOrNull(t, run(s, t, v))).as("in sync before the damage").isNull();

        as(t, () -> adjust.adjustPiece(b, "damaged", "damaged_in_storage", null, t.user()));
        awaitClaim(t, "damage_move", b, "applied");
        assertThat(shopifyMain.get(v.item())).isEqualTo(new ShopifyGateway.MainLevel(v.item(), true, 3, 2, 0, 1));

        UUID r1 = run(s, t, v), r2 = run(s, t, v);   // two runs: a difference would be confirmed on the second
        for (UUID r : List.of(r1, r2)) {
            assertThat(runRow(t, r)).containsEntry("writes_attempted", 0).containsEntry("variants_in_sync", 1);
        }
        assertThat(writeCount(t)).isZero();
        verify(shopifyGateway, never()).pushMainReconcile(any(), any(), any(), any(), anyInt(), any(), any(), any());
        assertThat(shopifyMain.get(v.item()).available()).isEqualTo(2);
    }

    // ── d2: a damaged unit + a genuine difference ─────────────────────────────────────────────────────────────

    @Test
    void d2_damagedUnitPlusGenuineDifference_onlyTheGenuineDifferenceIsWritten() throws Exception {
        T t = tenant("d2");
        V v = variant(t);
        piece(t, v, "available");
        String d = piece(t, v, "available");
        level(v, 4, 4, 0, 0);   // Shopify 2 too high
        as(t, () -> adjust.adjustPiece(d, "damaged", "damaged_in_storage", null, t.user()));
        awaitClaim(t, "damage_move", d, "applied");
        assertThat(shopifyMain.get(v.item())).isEqualTo(new ShopifyGateway.MainLevel(v.item(), true, 4, 3, 0, 1));
        MainReconcileService s = service();

        UUID r1 = run(s, t, v);
        assertThat(onlyDiff(t, r1)).containsEntry("status", "unconfirmed").containsEntry("target", 1)
            .containsEntry("shopify_on_hand", 4).containsEntry("shopify_damaged", 1).containsEntry("traced_damaged", 1)
            .containsEntry("delta", -2);
        UUID r2 = run(s, t, v);
        assertThat(onlyDiff(t, r2)).containsEntry("status", "confirmed").containsEntry("delta", -2);
        // The brake weighs the same base: on_hand 4 − damaged 1 = 3.
        assertThat(runRow(t, r2)).containsEntry("writes_attempted", 1).containsEntry("writes_applied", 1)
            .containsEntry("brake_on_hand", 3);
        // d4 (steady): the damaged unit doesn't trip the stale check — the write went through.
        Map<String, Object> w = onlyWrite(t);
        assertThat(w).containsEntry("status", "applied").containsEntry("delta", -2).containsEntry("target", 1)
            .containsEntry("shopify_on_hand", 4).containsEntry("fresh_on_hand", 4).containsEntry("change_from_quantity", 3);
        verify(shopifyGateway, times(1)).pushMainReconcile(any(), any(), eq(v.item()), eq(t.mainGid()), eq(-2), eq(3),
            any(), any());
        assertThat(shopifyMain.get(v.item())).isEqualTo(new ShopifyGateway.MainLevel(v.item(), true, 2, 1, 0, 1));
        assertThat(runRow(t, run(s, t, v))).containsEntry("variants_in_sync", 1).containsEntry("writes_attempted", 0);
    }

    // ── d3: Back to good — no echo ────────────────────────────────────────────────────────────────────────────

    @Test
    void d3_backToGoodAfterTheDamageMove_noEcho() throws Exception {
        T t = tenant("d3");
        V v = variant(t);
        piece(t, v, "available");
        String d = piece(t, v, "available");
        level(v, 2, 2, 0, 0);
        MainReconcileService s = service();

        as(t, () -> adjust.adjustPiece(d, "damaged", "damaged_in_storage", null, t.user()));
        awaitClaim(t, "damage_move", d, "applied");
        run(s, t, v); run(s, t, v);

        as(t, () -> adjust.restore(d, "repaired", null, t.user()));
        awaitClaim(t, "damage_restore", d, "applied");
        assertThat(shopifyMain.get(v.item())).isEqualTo(new ShopifyGateway.MainLevel(v.item(), true, 2, 2, 0, 0));
        UUID r3 = run(s, t, v), r4 = run(s, t, v);
        for (UUID r : List.of(r3, r4)) assertThat(runRow(t, r)).containsEntry("variants_in_sync", 1);

        assertThat(writeCount(t)).isZero();
        verify(shopifyGateway, never()).pushMainReconcile(any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    // ── d4: the writer's stale check on the same base ─────────────────────────────────────────────────────────

    @Test
    void d4_damageMoveBetweenTheConfirmedReadAndTheFreshRead_changedBeforeWrite_nothingSent() {
        T t = tenant("d4");
        V v = variant(t);
        piece(t, v, "available");
        piece(t, v, "available");
        level(v, 3, 3, 0, 0);   // a genuine −1
        MainReconcileService s = service();

        run(s, t, v);
        // Between the confirming run's read and the writer's fresh read, Shopify moved a unit into damaged: on_hand
        // is unchanged (3) but the base fell 3 → 2 — the confirmed −1 is no longer the right write.
        nextRead.add(new ShopifyGateway.MainLevel(v.item(), true, 3, 2, 0, 1));
        readsBeforeOverride.set(1);
        run(s, t, v);

        assertThat(onlyWrite(t)).containsEntry("status", "changed_before_write").containsEntry("fresh_on_hand", 3);
        verify(shopifyGateway, never()).pushMainReconcile(any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    // ── d5: no damaged units — unchanged ──────────────────────────────────────────────────────────────────────

    @Test
    void d5_noDamagedUnits_sameNumbersAsTheOnHandComparison() {
        T t = tenant("d5");
        V v = variant(t);
        piece(t, v, "available");
        piece(t, v, "available");
        level(v, 5, 4, 1, 0);
        MainReconcileService s = service();

        run(s, t, v);
        UUID r2 = run(s, t, v);
        assertThat(onlyDiff(t, r2)).containsEntry("status", "confirmed").containsEntry("target", 2)
            .containsEntry("shopify_on_hand", 5).containsEntry("shopify_damaged", 0).containsEntry("delta", -3);
        assertThat(runRow(t, r2)).containsEntry("brake_on_hand", 5).containsEntry("writes_applied", 1);
        assertThat(onlyWrite(t)).containsEntry("status", "applied").containsEntry("delta", -3).containsEntry("target", 2)
            .containsEntry("shopify_on_hand", 5).containsEntry("fresh_on_hand", 5).containsEntry("change_from_quantity", 4);
    }

    // ── d6: inspection-damaged — unchanged ────────────────────────────────────────────────────────────────────

    @Test
    void d6_inspectionDamagedPiece_neverInShopify_unchanged() {
        T t = tenant("d6");
        V v = variant(t);
        piece(t, v, "available");
        piece(t, v, "available");
        String back = piece(t, v, "damaged");
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, actor_user_id) " +
            "VALUES (?, ?, 'damaged', 'return_pending_inspection', 'damaged', ?)", t.tenant(), back, t.user());
        level(v, 2, 2, 0, 0);   // Shopify never restocked the returned unit
        MainReconcileService s = service();

        run(s, t, v);
        UUID r2 = run(s, t, v);
        assertThat(onlyDiff(t, r2)).containsEntry("status", "damaged_only").containsEntry("delta", 0)
            .containsEntry("shopify_damaged", 0).containsEntry("traced_damaged", 1);
        assertThat(writeCount(t)).isZero();
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────

    private UUID run(MainReconcileService s, T t, V... vs) {
        List<UUID> ids = Arrays.stream(vs).map(V::id).toList();
        UUID id = TenantContext.runAs(t.tenant(), () -> s.runVariants(t.tenant(), ids));
        assertThat(id).isNotNull();
        assertThat(runRow(t, id)).containsEntry("status", "completed");
        return id;
    }

    private void as(T t, Runnable r) {
        TenantContext.runAs(t.tenant(), () -> { r.run(); return null; });
    }

    private void awaitClaim(T t, String triggerType, String piece, String status) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (jdbc.queryForObject("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
                "AND trigger_type = ? AND split_part(trigger_id, ':', 1) = ? AND status = ?",
                Integer.class, t.tenant(), triggerType, piece, status) == 0) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError(triggerType + " for " + piece + " never reached " + status + ": "
                    + jdbc.queryForList("SELECT trigger_type, status, skip_reason, error FROM shopify_inventory_adjustments " +
                        "WHERE tenant_id = ?", t.tenant()));
            }
            Thread.sleep(25);
        }
    }

    private Map<String, Object> runRow(T t, UUID run) {
        return jdbc.queryForMap("SELECT * FROM main_reconcile_runs WHERE id = ? AND tenant_id = ?", run, t.tenant());
    }

    private Map<String, Object> onlyDiffOrNull(T t, UUID run) {
        List<Map<String, Object>> d = jdbc.queryForList(
            "SELECT * FROM main_reconcile_diffs WHERE run_id = ? AND tenant_id = ?", run, t.tenant());
        assertThat(d.size()).isLessThanOrEqualTo(1);
        return d.isEmpty() ? null : d.get(0);
    }

    private Map<String, Object> onlyDiff(T t, UUID run) {
        Map<String, Object> d = onlyDiffOrNull(t, run);
        assertThat(d).isNotNull();
        return d;
    }

    private Map<String, Object> onlyWrite(T t) {
        List<Map<String, Object>> w = jdbc.queryForList("SELECT * FROM main_reconcile_writes WHERE tenant_id = ?", t.tenant());
        assertThat(w).hasSize(1);
        return w.get(0);
    }

    private int writeCount(T t) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM main_reconcile_writes WHERE tenant_id = ?", Integer.class, t.tenant());
    }

    private void level(V v, int onHand, int available, int committed, int damaged) {
        shopifyMain.put(v.item(), new ShopifyGateway.MainLevel(v.item(), true, onHand, available, committed, damaged));
    }

    /** A write-enabled tenant whose Main warehouse is linked and seeded an hour ago (Shopify counts there). */
    private T tenant(String name) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), location = UUID.randomUUID(), user = UUID.randomUUID();
        long mainNum = 83_000_000L + seq.incrementAndGet();
        String shop = name + "-" + tenant.toString().substring(0, 6) + ".myshopify.com";
        String mainGid = "gid://shopify/Location/" + mainNum;
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant " + name);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            user, tenant, name + "-" + tenant.toString().substring(0, 6) + "@test.local");
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes, last_sync_at) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', ?, now())", store, tenant, shop, SCOPES);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", location, tenant, mainGid);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'P', 'active')",
            UUID.randomUUID(), tenant, store, "gid://shopify/Product/" + shop);
        return new T(tenant, store, location, mainGid, user, shop);
    }

    private V variant(T t) {
        long sid = 7_300_000_000L + seq.incrementAndGet();
        String item = "gid://shopify/InventoryItem/" + (9_300_000_000L + sid);
        UUID id = UUID.randomUUID();
        UUID product = jdbc.queryForObject("SELECT id FROM products WHERE tenant_id = ? LIMIT 1", UUID.class, t.tenant());
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) " +
            "VALUES (?, ?, ?, ?, 'V', ?, ?)", id, t.tenant(), product, "gid://shopify/ProductVariant/" + sid, "SKU-" + sid, item);
        // An applied seed an hour ago: Shopify counts at Main (the Lookup damage move then reaches it).
        jdbc.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, status, created_at) VALUES (?, ?, ?, ?, 1, 'initial_seed', ?, 'applied', now() - interval '1 hour')",
            t.tenant(), UUID.randomUUID(), id, t.main(), "fixture-seed:" + UUID.randomUUID());
        return new V(id, item);
    }

    /** Received a month ago (before the seed — Shopify counts it). */
    private String piece(T t, V v, String status) {
        int k = seq.incrementAndGet();
        String id = String.format("01MAINDMG%017d", k);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, created_at) " +
            "VALUES (?, ?, ?, ?::piece_status, ?, ?, ?, now() - interval '30 days')",
            id, t.tenant(), v.id(), status, "MD-" + k, String.format("D%07d", k), t.main());
        return id;
    }
}
