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
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * Kashier S7b — Main reconcile and plan holds (the harness of {@link MainReconcileTest}: the real service on an
 * app_user connection, fixtures as postgres, Shopify a mock answering the Main levels the test sets).
 *
 *   h1  a plan_held piece whose hold reached Shopify (its keep run's claim 'pushed' and listing the piece) leaves the
 *       target; a hold that never reached Shopify (claim skipped — the Shopify switch off) still counts at Main
 *   h2  an unsettled hold claim (queued / pending / failed_ambiguous / failed under the attempt cap) naming the variant
 *       → the variant is skipped plan_hold_sync_in_flight; an exhausted failed claim does not hold the reconcile
 *
 * Revert checks (docs/PROGRESS.md, S7b): heldStillCountedSql dropped from the custody count (a pushed hold still in
 * the target — "held piece still in the push") → h1 red; the plan_hold_sync_in_flight EXISTS removed → h2 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MainReconcilePlanHoldTest {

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

    @Autowired JdbcTemplate jdbc;               // postgres — fixtures only
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;

    JdbcTemplate appJdbc;
    DataSourceTransactionManager appTxm;
    MainReconcileService service;

    final Map<String, ShopifyGateway.MainLevel> shopifyMain = new HashMap<>();
    final AtomicInteger seq = new AtomicInteger();

    record T(UUID tenant, UUID store, UUID main, String mainGid, UUID user) {}
    record V(UUID id, long shopifyId, String item) {}

    @BeforeAll
    void appUser() {
        DataSource appDs = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        appJdbc = new JdbcTemplate(appDs);
        appTxm = new DataSourceTransactionManager(appDs);
        service = new MainReconcileService(appJdbc, appTxm, shopifyGateway, tokenProvider, new StoreRepository(appJdbc, appTxm));
        service.setReportOnly(true);
        service.setEnabled(true);
        service.setShops("");
        service.setConfirmAfterMinutes(10);
        service.setPart1WindowDays(30);
        service.setDebounceSeconds(0);
        service.setQueueBatch(500);
    }

    @BeforeEach
    void stubs() {
        Mockito.reset(shopifyGateway, tokenProvider);
        shopifyMain.clear();
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        when(shopifyGateway.resolveInventoryItemIds(any(), any(), anyList())).thenReturn(Map.of());
        when(shopifyGateway.fetchMainLevels(any(), any(), any(), anyList())).thenAnswer(inv -> {
            List<String> ids = inv.getArgument(3);
            List<ShopifyGateway.MainLevel> out = new ArrayList<>();
            for (String id : ids) {
                ShopifyGateway.MainLevel l = shopifyMain.get(id);
                if (l != null) out.add(l);
            }
            return out;
        });
        when(shopifyGateway.fetchMainLevelsPage(any(), any(), any(), any())).thenAnswer(inv ->
            new ShopifyGateway.MainLevelsPage(shopifyMain.values().stream().filter(ShopifyGateway.MainLevel::stocked).toList(), null));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void h1_pushedHoldLeavesTheTarget_unpushedHoldStillCounts() {
        T t = tenant("h1");
        V pushed = variant(t), skipped = variant(t);
        for (int i = 0; i < 2; i++) { piece(t, pushed, "available"); piece(t, skipped, "available"); }
        String heldPushed = piece(t, pushed, "plan_held");
        String heldSkipped = piece(t, skipped, "plan_held");
        UUID runA = keepRun(t), runB = keepRun(t);
        holdEvent(t, heldPushed, runA);
        holdEvent(t, heldSkipped, runB);
        holdClaim(t, runA, "pushed", Map.of(pushed.id(), -1), List.of(heldPushed), 0);
        jdbc.update("INSERT INTO plan_hold_shopify_syncs (tenant_id, keep_run_id, location_id, status, reason, piece_ids) "
            + "VALUES (?, ?, ?, 'skipped', 'shopify_hold_off', '[]'::jsonb)", t.tenant(), runB, t.main());

        // Shopify: the pushed hold took one unit out (2); the skipped one never did (3). Both in sync.
        level(pushed, 2, 2);
        level(skipped, 3, 3);
        UUID run = run(t, pushed, skipped);
        assertThat(diffs(t, run)).as("both variants in sync").isEmpty();

        // The same Shopify counts the other way round: each is one off — proves which held piece each target counts.
        level(pushed, 3, 3);
        level(skipped, 2, 2);
        UUID run2 = run(t, pushed, skipped);
        Map<UUID, Integer> deltas = diffs(t, run2).stream()
            .collect(Collectors.toMap(d -> (UUID) d.get("variant_id"), d -> ((Number) d.get("delta")).intValue()));
        assertThat(deltas).containsEntry(pushed.id(), -1).containsEntry(skipped.id(), 1);
    }

    @Test
    void h2_unsettledHoldClaim_skipsTheVariant_exhaustedFailureDoesNot() {
        T t = tenant("h2");
        Map<String, V> by = new LinkedHashMap<>();
        for (String s : List.of("queued", "pending", "failed_ambiguous", "failed", "exhausted", "control")) {
            V v = variant(t);
            by.put(s, v);
            piece(t, v, "available");
            level(v, 1, 1);
        }
        holdClaim(t, keepRun(t), "queued", Map.of(by.get("queued").id(), -1), List.of(), 0);
        holdClaim(t, keepRun(t), "pending", Map.of(by.get("pending").id(), -1), List.of(), 1);
        holdClaim(t, keepRun(t), "failed_ambiguous", Map.of(by.get("failed_ambiguous").id(), -1), List.of(), 1);
        holdClaim(t, keepRun(t), "failed", Map.of(by.get("failed").id(), -1), List.of(), 2);
        holdClaim(t, keepRun(t), "failed", Map.of(by.get("exhausted").id(), -1), List.of(), PlanHoldShopifySync.MAX_ATTEMPTS);

        UUID run = run(t, by.values().toArray(V[]::new));
        Map<UUID, String> reasons = diffs(t, run).stream().filter(d -> "skipped".equals(d.get("status")))
            .collect(Collectors.toMap(d -> (UUID) d.get("variant_id"), d -> (String) d.get("skip_reason")));
        assertThat(reasons)
            .containsEntry(by.get("queued").id(), MainReconcileRules.PLAN_HOLD_SYNC_IN_FLIGHT)
            .containsEntry(by.get("pending").id(), MainReconcileRules.PLAN_HOLD_SYNC_IN_FLIGHT)
            .containsEntry(by.get("failed_ambiguous").id(), MainReconcileRules.PLAN_HOLD_SYNC_IN_FLIGHT)
            .containsEntry(by.get("failed").id(), MainReconcileRules.PLAN_HOLD_SYNC_IN_FLIGHT)
            .doesNotContainKey(by.get("exhausted").id())
            .doesNotContainKey(by.get("control").id())
            .hasSize(4);
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    private UUID run(T t, V... vs) {
        List<UUID> ids = Arrays.stream(vs).map(V::id).toList();
        UUID id = TenantContext.runAs(t.tenant(), () -> service.runVariants(t.tenant(), ids));
        assertThat(id).isNotNull();
        return id;
    }

    private List<Map<String, Object>> diffs(T t, UUID run) {
        return jdbc.queryForList("SELECT * FROM main_reconcile_diffs WHERE run_id = ? AND tenant_id = ?", run, t.tenant());
    }

    private void level(V v, int onHand, int available) {
        shopifyMain.put(v.item(), new ShopifyGateway.MainLevel(v.item(), true, onHand, available, 0, 0));
    }

    private T tenant(String name) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), location = UUID.randomUUID(), user = UUID.randomUUID();
        long mainNum = 81_000_000L + seq.incrementAndGet();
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
        return new T(tenant, store, location, mainGid, user);
    }

    private V variant(T t) {
        long sid = 7_200_000_000L + seq.incrementAndGet();
        String item = "gid://shopify/InventoryItem/" + (9_200_000_000L + sid);
        UUID id = UUID.randomUUID();
        UUID product = jdbc.queryForObject("SELECT id FROM products WHERE tenant_id = ? LIMIT 1", UUID.class, t.tenant());
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) " +
            "VALUES (?, ?, ?, ?, 'V', ?, ?)", id, t.tenant(), product, "gid://shopify/ProductVariant/" + sid, "SKU-" + sid, item);
        return new V(id, sid, item);
    }

    private String piece(T t, V v, String status) {
        int k = seq.incrementAndGet();
        String id = String.format("01PLANHOLDRC%014d", k);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, created_at) " +
            "VALUES (?, ?, ?, ?::piece_status, ?, ?, ?, now() - interval '1 day')",
            id, t.tenant(), v.id(), status, "PH-" + k, String.format("H%07d", k), t.main());
        return id;
    }

    private UUID keepRun(T t) {
        return jdbc.queryForObject("""
            INSERT INTO billing_keep_runs (tenant_id, trigger, boundary_key, due_at, plan_code, plan_interval, plan_version,
                                           status, applied_at)
            VALUES (?, 'cancel', ?, now(), 'free', 'month', 1, 'applied', now()) RETURNING id
            """, UUID.class, t.tenant(), "cancel:" + seq.incrementAndGet());
    }

    private void holdEvent(T t, String piece, UUID keepRun) {
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, location_id, metadata) " +
            "VALUES (?, ?, 'plan_hold', 'available', 'plan_held', ?, ?::jsonb)", t.tenant(), piece, t.main(),
            "{\"keep_run_id\":\"" + keepRun + "\",\"reason\":\"plan\"}");
    }

    private void holdClaim(T t, UUID keepRun, String status, Map<UUID, Integer> deltas, List<String> pieces, int attempts) {
        String d = deltas.entrySet().stream().map(e -> "\"" + e.getKey() + "\": " + e.getValue())
            .collect(Collectors.joining(", ", "{", "}"));
        String p = pieces.stream().map(x -> "\"" + x + "\"").collect(Collectors.joining(", ", "[", "]"));
        jdbc.update("INSERT INTO plan_hold_shopify_syncs (tenant_id, keep_run_id, location_id, status, deltas, piece_ids, "
            + "attempt_count, send_started_at, pushed_at) VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, "
            + "CASE WHEN ? IN ('pending', 'pushed', 'failed_ambiguous') THEN now() END, "
            + "CASE WHEN ? = 'pushed' THEN now() END)",
            t.tenant(), keepRun, t.main(), status, d, p, attempts, status, status);
    }
}
