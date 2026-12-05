package com.traceability.inventory;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyAmbiguousException;
import com.traceability.integrations.shopify.ShopifyException;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.tenancy.TenantContext;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Kashier S7b (Q11) — the plan-hold claim and its ONE Shopify attempt (pushPlanHold, the tenth named decrement),
 * through the real PlanHoldShopifySync, Shopify gateway mocked. Same rules as the transfer-out push:
 *   p1  claim → ONE call, −N per variant, Traced Main location, reference traced://plan-hold/{run} → 'pushed'
 *   p2  push / sweep / a second claim for the same run → no second call
 *   p3  ambiguous → failed_ambiguous, never re-sent by the sweep, CRITICAL void_hold_sync_failed (plan_hold)
 *   p4  definite rejection → 'failed', re-sent by the sweep up to MAX_ATTEMPTS, then the alert
 *   p5  'pending' for 15 min → failed_ambiguous, never re-sent
 *   p6  switch off → a 'skipped' shopify_hold_off claim, no call
 *   p7  a piece whose arrival never reached Shopify is left out of the −N (payload.excluded); none counted → skipped
 *   p8  an unexpected error after the call started → failed_ambiguous
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlanHoldShopifySyncTest {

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

    @Autowired JdbcTemplate jdbc;
    @Autowired PlanHoldShopifySync sync;
    @Autowired ExceptionService exceptions;
    @Autowired PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopify;
    @MockBean ShopifyTokenProvider tokenProvider;

    record T(UUID id, UUID owner, UUID main, UUID shirt, UUID scarf, String traced) {}

    final AtomicInteger seq = new AtomicInteger();

    @BeforeEach
    void reset() {
        Mockito.reset(shopify, tokenProvider);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        sync.setEnabled(true);
    }

    @AfterEach
    void clear() {
        sync.setEnabled(false);
        TenantContext.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void p1_claim_oneCall_minusNPerVariant_mainLocation_pushed() throws Exception {
        T t = tenant("p1");
        UUID run = run(t);
        claim(t, run, piece(t, t.shirt()), piece(t, t.shirt()), piece(t, t.scarf()));

        awaitStatus(run, "pushed");
        ArgumentCaptor<List<ShopifyGateway.InventoryDelta>> deltas = ArgumentCaptor.forClass(List.class);
        verify(shopify, times(1)).pushPlanHold(any(), any(), deltas.capture(), eq(t.traced()),
            eq("traced://plan-hold/" + run), anyString());
        assertThat(deltas.getValue()).extracting(ShopifyGateway.InventoryDelta::negativeDelta)
            .containsExactlyInAnyOrder(-2, -1);
        assertThat(jdbc.queryForObject("SELECT jsonb_array_length(piece_ids) FROM plan_hold_shopify_syncs WHERE keep_run_id = ?",
            Integer.class, run)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT pushed_at IS NOT NULL FROM plan_hold_shopify_syncs WHERE keep_run_id = ?",
            Boolean.class, run)).isTrue();
    }

    @Test
    void p2_retrying_neverCallsTwice() throws Exception {
        T t = tenant("p2");
        UUID run = run(t);
        String p = piece(t, t.shirt());
        claim(t, run, p);
        awaitStatus(run, "pushed");
        UUID syncId = syncId(run);

        TenantContext.runAs(t.id(), () -> sync.pushNow(t.id(), syncId));
        jdbc.update("UPDATE plan_hold_shopify_syncs SET created_at = now() - interval '1 hour' WHERE id = ?", syncId);
        TenantContext.runAs(t.id(), () -> sync.sweep(t.id()));
        claim(t, run, p);   // ON CONFLICT (keep_run_id) DO NOTHING
        assertThat(count("SELECT COUNT(*) FROM plan_hold_shopify_syncs WHERE keep_run_id = ?", run)).isEqualTo(1);
        verify(shopify, times(1)).pushPlanHold(any(), any(), anyList(), any(), any(), any());
    }

    @Test
    void p3_ambiguous_neverResent_criticalAlert() throws Exception {
        T t = tenant("p3");
        doThrow(new ShopifyAmbiguousException("read timeout")).when(shopify)
            .pushPlanHold(any(), any(), anyList(), any(), any(), any());
        UUID run = run(t);
        claim(t, run, piece(t, t.shirt()));

        awaitStatus(run, "failed_ambiguous");
        jdbc.update("UPDATE plan_hold_shopify_syncs SET created_at = now() - interval '1 hour' WHERE keep_run_id = ?", run);
        TenantContext.runAs(t.id(), () -> sync.sweep(t.id()));
        TenantContext.runAs(t.id(), () -> sync.pushNow(t.id(), syncId(run)));
        verify(shopify, times(1)).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        assertThat(status(run)).isEqualTo("failed_ambiguous");
        assertCriticalAlert(t, run);
    }

    @Test
    void p4_definite_resentBySweepUpToMax_thenAlert() throws Exception {
        T t = tenant("p4");
        doThrow(new ShopifyException("422 Item not stocked")).when(shopify)
            .pushPlanHold(any(), any(), anyList(), any(), any(), any());
        UUID run = run(t);
        claim(t, run, piece(t, t.shirt()));
        awaitStatus(run, "failed");
        assertThat(alerts(t)).isEmpty();

        for (int i = 0; i < PlanHoldShopifySync.MAX_ATTEMPTS + 2; i++) {
            TenantContext.runAs(t.id(), () -> sync.sweep(t.id()));
        }
        verify(shopify, times(PlanHoldShopifySync.MAX_ATTEMPTS)).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        assertThat(count("SELECT attempt_count FROM plan_hold_shopify_syncs WHERE keep_run_id = ?", run))
            .isEqualTo(PlanHoldShopifySync.MAX_ATTEMPTS);
        assertCriticalAlert(t, run);

        // A definite failure that later succeeds stops being re-sent.
        T t2 = tenant("p4b");
        doThrow(new ShopifyException("422")).doNothing().when(shopify)
            .pushPlanHold(eq(shop(t2)), any(), anyList(), any(), any(), any());
        UUID run2 = run(t2);
        claim(t2, run2, piece(t2, t2.shirt()));
        awaitStatus(run2, "failed");
        TenantContext.runAs(t2.id(), () -> sync.sweep(t2.id()));
        TenantContext.runAs(t2.id(), () -> sync.sweep(t2.id()));
        assertThat(status(run2)).isEqualTo("pushed");
        verify(shopify, times(2)).pushPlanHold(eq(shop(t2)), any(), anyList(), any(), any(), any());
    }

    @Test
    void p5_pendingFifteenMinutes_becomesAmbiguous_neverResent() throws Exception {
        T t = tenant("p5");
        UUID run = run(t);
        String p = piece(t, t.shirt());
        sync.setEnabled(true);
        // A claim whose send started and never came back (the JVM died mid-call).
        jdbc.update("INSERT INTO plan_hold_shopify_syncs (tenant_id, keep_run_id, location_id, status, deltas, piece_ids, " +
            "attempt_count, send_started_at, created_at) VALUES (?, ?, ?, 'pending', ?::jsonb, ?::jsonb, 1, " +
            "now() - interval '16 minutes', now() - interval '20 minutes')",
            t.id(), run, t.main(), "{\"" + t.shirt() + "\":1}", "[\"" + p + "\"]");
        TenantContext.runAs(t.id(), () -> sync.sweep(t.id()));
        assertThat(status(run)).isEqualTo("failed_ambiguous");
        TenantContext.runAs(t.id(), () -> sync.sweep(t.id()));
        verify(shopify, never()).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        assertCriticalAlert(t, run);
    }

    @Test
    void p6_switchOff_skipped_noCall() throws Exception {
        T t = tenant("p6");
        sync.setEnabled(false);
        UUID run = run(t);
        claim(t, run, piece(t, t.shirt()));
        assertThat(status(run)).isEqualTo("skipped");
        assertThat(jdbc.queryForObject("SELECT reason FROM plan_hold_shopify_syncs WHERE keep_run_id = ?", String.class, run))
            .isEqualTo(PlanHoldShopifySync.SHOPIFY_HOLD_OFF);
        jdbc.update("UPDATE plan_hold_shopify_syncs SET created_at = now() - interval '1 hour' WHERE keep_run_id = ?", run);
        TenantContext.runAs(t.id(), () -> sync.sweep(t.id()));
        Thread.sleep(200);
        verify(shopify, never()).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        assertThat(alerts(t)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void p7_arrivalNeverCounted_leftOut_noneCounted_skipped() throws Exception {
        T t = tenant("p7");
        UUID run = run(t);
        String counted = piece(t, t.shirt());
        String uncounted = piece(t, t.shirt());
        jdbc.update("UPDATE shopify_inventory_adjustments SET status = 'failed' WHERE trigger_id = " +
            "(SELECT receipt_id::text FROM pieces WHERE id = ?)", uncounted);
        claim(t, run, counted, uncounted);
        awaitStatus(run, "pushed");
        ArgumentCaptor<List<ShopifyGateway.InventoryDelta>> deltas = ArgumentCaptor.forClass(List.class);
        verify(shopify, times(1)).pushPlanHold(any(), any(), deltas.capture(), any(), any(), any());
        assertThat(deltas.getValue()).extracting(ShopifyGateway.InventoryDelta::negativeDelta).containsExactly(-1);
        assertThat(jdbc.queryForObject("SELECT piece_ids::text FROM plan_hold_shopify_syncs WHERE keep_run_id = ?",
            String.class, run)).contains(counted).doesNotContain(uncounted);
        assertThat(jdbc.queryForObject("SELECT payload->'excluded'->0->>'piece_id' FROM plan_hold_shopify_syncs WHERE keep_run_id = ?",
            String.class, run)).isEqualTo(uncounted);

        UUID run2 = run(t);
        claim(t, run2, uncounted);
        assertThat(status(run2)).isEqualTo("skipped");
        assertThat(jdbc.queryForObject("SELECT reason FROM plan_hold_shopify_syncs WHERE keep_run_id = ?", String.class, run2))
            .isEqualTo(PlanHoldShopifySync.NOTHING_COUNTED);
        verify(shopify, times(1)).pushPlanHold(any(), any(), anyList(), any(), any(), any());
    }

    @Test
    void p8_unexpectedErrorAfterCallStarted_ambiguous() throws Exception {
        T t = tenant("p8");
        doThrow(new IllegalStateException("boom")).when(shopify).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        UUID run = run(t);
        claim(t, run, piece(t, t.shirt()));
        awaitStatus(run, "failed_ambiguous");
        jdbc.update("UPDATE plan_hold_shopify_syncs SET created_at = now() - interval '1 hour' WHERE keep_run_id = ?", run);
        TenantContext.runAs(t.id(), () -> sync.sweep(t.id()));
        verify(shopify, times(1)).pushPlanHold(any(), any(), anyList(), any(), any(), any());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void claim(T t, UUID run, String... pieces) {
        TenantContext.runAs(t.id(), () -> {
            new TransactionTemplate(txm).executeWithoutResult(s -> {
                for (String p : pieces) {
                    jdbc.update("UPDATE pieces SET status = 'plan_held'::piece_status WHERE id = ? AND status = 'available'", p);
                }
                sync.claim(jdbc, t.id(), run, List.of(pieces));
            });
        });
    }

    private void assertCriticalAlert(T t, UUID run) {
        List<Map<String, Object>> a = alerts(t);
        assertThat(a).hasSize(1);
        assertThat(a.get(0).get("severity")).isEqualTo("CRITICAL");
        assertThat(String.valueOf(a.get(0).get("subject_key"))).isEqualTo("void_hold_sync_failed:plan_hold:" + run);
    }

    private List<Map<String, Object>> alerts(T t) {
        return TenantContext.runAs(t.id(), () -> exceptions.detectAllOpen()).stream()
            .filter(e -> "void_hold_sync_failed".equals(e.get("type")) && "plan_hold".equals(e.get("trigger_type"))).toList();
    }

    private UUID run(T t) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO billing_keep_runs (id, tenant_id, trigger, boundary_key, due_at, plan_code, plan_interval, " +
            "plan_version, status, applied_at) VALUES (?, ?, 'cancel', ?, now(), 'free', 'month', 1, 'applied', now())",
            id, t.id(), "test:" + id);
        return id;
    }

    private UUID syncId(UUID run) {
        return jdbc.queryForObject("SELECT id FROM plan_hold_shopify_syncs WHERE keep_run_id = ?", UUID.class, run);
    }

    private String status(UUID run) {
        return jdbc.queryForObject("SELECT status FROM plan_hold_shopify_syncs WHERE keep_run_id = ?", String.class, run);
    }

    private void awaitStatus(UUID run, String want) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            List<String> s = jdbc.queryForList("SELECT status FROM plan_hold_shopify_syncs WHERE keep_run_id = ?", String.class, run);
            if (!s.isEmpty() && want.equals(s.get(0))) break;
            if (System.currentTimeMillis() > deadline) throw new AssertionError("never reached " + want + ", was " + s);
            Thread.sleep(25);
        }
    }

    private int count(String sql, Object... args) { return jdbc.queryForObject(sql, Integer.class, args); }

    private static String shop(T t) { return t.traced().substring("gid://shopify/Location/".length()); }

    /** A piece received at the main warehouse whose receiving claim applied (its arrival reached Shopify). */
    private String piece(T t, UUID variant) {
        String id = String.format("01PLANHOLDSYNC%012d", seq.incrementAndGet());
        UUID receipt = UUID.randomUUID();
        jdbc.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.id(), t.owner(), t.main());
        jdbc.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, payload, status) VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, '{}'::jsonb, 'applied')",
            t.id(), UUID.randomUUID(), variant, t.main(), receipt.toString());
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, receipt_id) " +
            "VALUES (?, ?, ?, ?, ?, 'available'::piece_status, ?, ?)", id, t.id(), variant, "PH-" + id, "H" + (1000000 + seq.get()),
            t.main(), receipt);
        return id;
    }

    /** A linked, seeded tenant (Shopify counting at the main warehouse). */
    private T tenant(String name) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), owner = UUID.randomUUID();
        UUID main = UUID.randomUUID(), product = UUID.randomUUID();
        String shop = name + "-" + tenant.toString().substring(0, 6) + ".myshopify.com";
        String traced = "gid://shopify/Location/" + shop;
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "PlanHold " + name);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            owner, tenant, name + "-" + tenant.toString().substring(0, 6) + "@test.local");
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', ?)", store, tenant, shop, SCOPES);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", main, tenant, traced);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'P', 'active')",
            product, tenant, store, "gid://shopify/Product/" + shop);
        UUID shirt = UUID.randomUUID(), scarf = UUID.randomUUID();
        for (UUID v : List.of(shirt, scarf)) {
            jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) " +
                "VALUES (?, ?, ?, ?, 'V', ?, ?)", v, tenant, product, "gid://shopify/ProductVariant/" + v, "SKU-" + v.toString().substring(0, 6),
                "gid://shopify/InventoryItem/" + v);
        }
        jdbc.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, payload, status, created_at) VALUES (?, ?, ?, ?, 4, 'initial_seed', 'seed', '{}'::jsonb, " +
            "'applied', now() - interval '1 hour')", tenant, UUID.randomUUID(), shirt, main);
        return new T(tenant, owner, main, shirt, scarf, traced);
    }
}
