package com.traceability.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.account.AuditService;
import com.traceability.integrations.shopify.ShopifyAmbiguousException;
import com.traceability.integrations.shopify.ShopifyException;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.review.OpsSecretGuard;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The one-off Mystery kit void (MysteryKitVoidRunner, approved 2026-12-10): dry run writes nothing; other tenant /
 * other product / other receipt never touched; a piece that stopped being available is skipped; a re-run after a
 * partial Phase 1 voids only the rest; claim + transition share one transaction; Phase 1 sends nothing; Phase 2
 * backs off on THROTTLED and stops on an ambiguous answer. Runs on the hard-coded Soccer Corner ids (own database).
 * Ordered: each test continues from the state the previous one left.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MysteryKitVoidRunnerTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
        .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static { POSTGRES.start(); }

    static final String OPS_SECRET = "mystery-kit-void-test-secret-0123456789";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("shopify.api-version",        () -> "2024-10");
        r.add("shopify.client-id",          () -> "test-client-id");
        r.add("shopify.client-secret",      () -> "test-client-secret");
        r.add("shopify.scopes",             () -> "read_products");
        r.add("shopify.webhook-base-url",   () -> "https://test.example.com");
        r.add("bosta.api-base-url",         () -> "https://app.bosta.co");
        r.add("traced.ops-secret",          () -> OPS_SECRET);
        r.add("traced.ops.mystery-kit-void.enabled", () -> "true");
    }

    @MockBean JobScheduler         jobScheduler;
    @MockBean ShopifyGateway       shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;

    @Autowired JdbcTemplate jdbc;
    @Autowired MysteryKitVoidRunner runner;
    @Autowired OpsMysteryKitVoidController controller;
    @Autowired OpsSecretGuard guard;
    @Autowired InventoryLedger ledger;
    @Autowired ShopifyInventoryService shopifyInventory;
    @Autowired AuditService audit;
    @Autowired PlatformTransactionManager txm;
    @Autowired ObjectMapper mapper;

    static final UUID T = MysteryKitVoidRunner.TENANT_ID;
    static final UUID RECEIPT = MysteryKitVoidRunner.RECEIPT_ID;
    UUID storeId, mainId, variantA, variantB, otherVariant, otherReceipt;
    String otherReceiptPiece, otherProductPiece;
    final List<Long> sleeps = new ArrayList<>();

    @BeforeAll
    void seed() {
        storeId = UUID.randomUUID();
        mainId = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'soccer corner (test)')", T);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, access_token_scopes) " +
            "VALUES (?, ?, 'mk-test.myshopify.com', 'connected', 'idle', 'read_products,write_inventory')", storeId, T);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, shopify_location_id, shopify_sync_status, is_fulfillment) " +
            "VALUES (?, ?, 'Main Warehouse', 'gid://shopify/Location/999', 'linked', true)", mainId, T);
        UUID p1 = MysteryKitVoidRunner.PRODUCT_IDS.get(0);
        UUID p2 = MysteryKitVoidRunner.PRODUCT_IDS.get(1);
        product(p1, "Mystery kit ( 1 Pieces )");
        product(p2, "Mystery kit ( 2 Pieces )");
        UUID other = UUID.randomUUID();
        product(other, "Real jersey");
        variantA = variant(p1, "M");
        variantB = variant(p2, "L");
        otherVariant = variant(other, "M");
        jdbc.update("INSERT INTO receipts (id, tenant_id, location_id, status, kind, finalized_at) " +
            "VALUES (?, ?, ?, 'finalized', 'inbound', now())", RECEIPT, T, mainId);
        otherReceipt = UUID.randomUUID();
        jdbc.update("INSERT INTO receipts (id, tenant_id, location_id, status, kind, finalized_at) " +
            "VALUES (?, ?, ?, 'finalized', 'inbound', now())", otherReceipt, T, mainId);
        // The receipt's +N reached Shopify at Main (prod: applied d=1000) — countedAtMain says send.
        for (UUID v : List.of(variantA, variantB, otherVariant)) {
            jdbc.update("INSERT INTO shopify_inventory_adjustments " +
                "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, status) " +
                "VALUES (?, ?, ?, ?, 10, 'receiving_session', ?, 'applied')",
                T, UUID.randomUUID(), v, mainId, RECEIPT.toString());
        }
        otherReceiptPiece = piece(variantA, otherReceipt, false);
        otherProductPiece = piece(otherVariant, RECEIPT, false);
    }

    @BeforeEach
    void stubs() {
        reset(shopifyGateway);
        when(tokenProvider.getValidToken(storeId)).thenReturn("mk-token");
        when(shopifyGateway.resolveInventoryItemId(anyString(), anyString(), anyString()))
            .thenReturn("gid://shopify/InventoryItem/MK1");
        runner.setAfterPieceVoided(id -> {});
        runner.setBatchSize(MysteryKitVoidRunner.BATCH);
        sleeps.clear();
        runner.setSleeper(sleeps::add);
    }

    // ── m1: dry run writes nothing ─────────────────────────────────────────────────────────────────────────────

    @Test @Order(1)
    @SuppressWarnings("unchecked")
    void m1_dryRun_writesNothing_andReportsVerdicts() {
        piece(variantA, RECEIPT, true);    // unlabelled (count-only)
        piece(variantA, RECEIPT, false);   // labelled
        piece(variantB, RECEIPT, true);
        piece(variantB, RECEIPT, true);
        long events = count("piece_events"), claims = count("shopify_inventory_adjustments"), audits = count("audit_log");
        long available = availableCount();

        Map<String, Object> r = runner.dryRun();

        assertThat(count("piece_events")).isEqualTo(events);
        assertThat(count("shopify_inventory_adjustments")).isEqualTo(claims);
        assertThat(count("audit_log")).isEqualTo(audits);
        assertThat(availableCount()).isEqualTo(available);
        assertThat(r.get("totalInScope")).isEqualTo(4);
        assertThat(r.get("totalShopifyDelta")).isEqualTo(-4);
        List<Map<String, Object>> vs = (List<Map<String, Object>>) r.get("variants");
        Map<String, Object> a = vs.stream().filter(v -> v.get("variantId").equals(variantA.toString())).findFirst().orElseThrow();
        assertThat(a.get("inScope")).isEqualTo(2);
        assertThat(a.get("unlabelled")).isEqualTo(1);
        assertThat((Map<String, Integer>) a.get("verdicts")).containsExactlyEntriesOf(Map.of("send", 2));
        assertThat((Map<String, Object>) r.get("outOfScope")).containsEntry("other_receipt", 1L);
        assertThat(((Number) r.get("billingCountAfter")).longValue())
            .isEqualTo(((Number) r.get("billingCountNow")).longValue() - 4);
    }

    // ── m2: guards; other product / receipt untouched; Phase 1 queues and sends nothing ─────────────────────────

    @Test @Order(2)
    void m2_guards_andVoid_touchesOnlyScope_sendsNothing() {
        assertThatThrownBy(() -> controller.start(OPS_SECRET,
                new OpsMysteryKitVoidController.Request(UUID.randomUUID(), "void")))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> controller.start("wrong", new OpsMysteryKitVoidController.Request(T, "void")))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        MysteryKitVoidRunner off = new MysteryKitVoidRunner(jdbc, ledger, shopifyInventory, audit, txm, mapper,
            false, 500, 2000, 60000, 10, 60000);
        assertThatThrownBy(() -> new OpsMysteryKitVoidController(guard, off)
                .start(OPS_SECRET, new OpsMysteryKitVoidController.Request(T, "void")))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));

        Map<String, Object> r = runner.voidPieces();

        assertThat(r.get("voidedThisRun")).isEqualTo(4);
        assertThat(status(otherReceiptPiece)).isEqualTo("available");
        assertThat(status(otherProductPiece)).isEqualTo("available");
        assertThat(claimCount(otherReceiptPiece) + claimCount(otherProductPiece)).isZero();
        // Every voided piece: one queued claim, one ops event (no user), one audit row; nothing sent.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
            "AND trigger_type = 'void_correction' AND status = 'queued'", Long.class, T)).isEqualTo(4L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM piece_events WHERE tenant_id = ? AND event_type = 'voided' " +
            "AND actor_user_id IS NULL AND metadata->>'actor' = 'ops' AND metadata->>'reason' = 'other' " +
            "AND metadata->>'note' = ?", Long.class, T, MysteryKitVoidRunner.NOTE)).isEqualTo(4L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'piece_void' " +
            "AND actor_user_id IS NULL AND metadata->>'requested_by' = 'owner'", Long.class, T)).isEqualTo(4L);
        verify(shopifyGateway, never()).pushVoidCorrection(any(), any(), any(), any(), anyInt(), any(), any());
    }

    // ── m3: a piece that stopped being available between the scope read and its lock is skipped ─────────────────

    @Test @Order(3)
    void m3_pieceNoLongerAvailable_isSkipped() {
        List<String> ps = List.of(piece(variantA, RECEIPT, true), piece(variantA, RECEIPT, true),
            piece(variantB, RECEIPT, true));
        // Inside the batch transaction, right after the FIRST void: one of the two pieces not reached yet is damaged
        // (as if someone changed it after the scope was read).
        String[] damaged = new String[1];
        runner.setAfterPieceVoided(id -> {
            if (damaged[0] != null) return;
            damaged[0] = ps.stream().filter(p -> !p.equals(id)).filter(p -> "available".equals(status(p)))
                .findFirst().orElseThrow();
            jdbc.update("UPDATE pieces SET status = 'damaged'::piece_status WHERE id = ?", damaged[0]);
        });

        Map<String, Object> r = runner.voidPieces();

        assertThat(r.get("voidedThisRun")).isEqualTo(2);
        assertThat(r.get("skippedNoLongerAvailable")).isEqualTo(1);
        for (String p : ps) {
            if (p.equals(damaged[0])) {
                assertThat(status(p)).isEqualTo("damaged");
                assertThat(claimCount(p)).isZero();
            } else {
                assertThat(status(p)).isEqualTo("voided");
                assertThat(claimCount(p)).isEqualTo(1);
            }
        }
    }

    // ── m4: claim + transition in ONE transaction; a re-run after a partial Phase 1 voids only the rest ─────────

    @Test @Order(4)
    void m4_partialRun_rollsBackClaimWithTransition_andRerunVoidsOnlyTheRest() {
        List<String> ps = new ArrayList<>();
        for (int i = 0; i < 5; i++) ps.add(piece(i < 3 ? variantA : variantB, RECEIPT, true));
        runner.setBatchSize(2);
        AtomicInteger n = new AtomicInteger();
        String[] failedOn = new String[1];
        runner.setAfterPieceVoided(id -> {
            if (n.incrementAndGet() == 3) { failedOn[0] = id; throw new IllegalStateException("boom"); }
        });

        assertThatThrownBy(() -> runner.voidPieces()).hasMessageContaining("boom");

        // Batch 1 committed (2 pieces); batch 2 rolled back — the piece voided right before the failure has neither
        // its voided status nor its claim (they were written in the same transaction).
        assertThat(ps.stream().filter(p -> "voided".equals(status(p))).count()).isEqualTo(2);
        assertThat(status(failedOn[0])).isEqualTo("available");
        assertThat(claimCount(failedOn[0])).isZero();
        for (String p : ps) assertThat(claimCount(p)).isEqualTo("voided".equals(status(p)) ? 1 : 0);

        runner.setAfterPieceVoided(id -> {});
        Map<String, Object> r = runner.voidPieces();

        assertThat(r.get("voidedThisRun")).isEqualTo(3);
        for (String p : ps) {
            assertThat(status(p)).isEqualTo("voided");
            assertThat(claimCount(p)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM piece_events WHERE piece_id = ? AND event_type = 'voided'",
                Long.class, p)).isEqualTo(1L);
        }
    }

    // ── m5: Phase 2 — THROTTLED backs off and re-sends the same claim; everything applies, paced ───────────────

    @Test @Order(5)
    void m5_push_backsOffOnThrottle_thenAppliesAll() {
        doThrow(new ShopifyException("Void correction GraphQL error (THROTTLED): not executed by Shopify"))
            .doNothing()
            .when(shopifyGateway).pushVoidCorrection(any(), any(), any(), any(), anyInt(), any(), any());
        long queued = queuedClaims();
        assertThat(queued).isEqualTo(11);   // 4 (m2) + 2 (m3) + 5 (m4)

        Map<String, Object> r = runner.push();

        assertThat(r.get("state")).isEqualTo("done");
        assertThat(r.get("appliedThisRun")).isEqualTo(11);
        assertThat(queuedClaims()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
            "AND trigger_type = 'void_correction' AND status = 'applied'", Long.class, T)).isEqualTo(11L);
        verify(shopifyGateway, times(12)).pushVoidCorrection(any(), any(), any(), any(), eq(-1), any(), any());
        assertThat(sleeps).contains(2000L);   // the back-off
    }

    // ── m6: Phase 2 stops on an ambiguous answer; a re-run continues, the ambiguous claim is never re-sent ───────

    @Test @Order(6)
    void m6_push_stopsOnAmbiguous_rerunContinues() {
        for (int i = 0; i < 3; i++) piece(variantB, RECEIPT, true);
        runner.voidPieces();
        doNothing()
            .doThrow(new ShopifyAmbiguousException("Void correction: no confirmed response"))
            .doNothing()
            .when(shopifyGateway).pushVoidCorrection(any(), any(), any(), any(), anyInt(), any(), any());

        Map<String, Object> r = runner.push();

        assertThat(r.get("state")).isEqualTo("stopped");
        assertThat(r.get("appliedThisRun")).isEqualTo(1);
        @SuppressWarnings("unchecked") Map<String, Object> stop = (Map<String, Object>) r.get("stoppedAt");
        assertThat(stop.get("reason")).isEqualTo("failed_ambiguous");
        assertThat(queuedClaims()).isEqualTo(1);

        Map<String, Object> r2 = runner.push();

        assertThat(r2.get("state")).isEqualTo("done");
        assertThat(r2.get("appliedThisRun")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
            "AND trigger_type = 'void_correction' AND status = 'failed_ambiguous'", Long.class, T)).isEqualTo(1L);
        verify(shopifyGateway, times(3)).pushVoidCorrection(any(), any(), any(), any(), anyInt(), any(), any());
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────────────────────

    private void product(UUID id, String title) {
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
            "VALUES (?, ?, ?, ?, ?, 'active')", id, T, storeId, "gid://shopify/Product/" + id, title);
    }

    private UUID variant(UUID productId, String title) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, ?, ?)",
            id, T, productId, "gid://shopify/ProductVariant/" + id, title, "MK-" + id.toString().substring(0, 8));
        return id;
    }

    /** An available piece at Main from {@code receipt}; unlabelled = count-only (no short code). */
    private String piece(UUID variantId, UUID receipt, boolean unlabelled) {
        String id = "01HMK" + UUID.randomUUID().toString().replace("-", "").substring(0, 21).toUpperCase();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, receipt_id, status, barcode, short_code, current_location_id) " +
            "VALUES (?, ?, ?, ?, 'available'::piece_status, ?, " +
            "    CASE WHEN ? THEN NULL ELSE 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0') END, ?)",
            id, T, variantId, receipt, "PC-" + id, unlabelled, id, mainId);
        return id;
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Long.class, T);
    }

    private long availableCount() {
        return jdbc.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'available'", Long.class, T);
    }

    private String status(String pieceId) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, pieceId);
    }

    private long claimCount(String pieceId) {
        return jdbc.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
            "AND trigger_type = 'void_correction' AND trigger_id = ?", Long.class, T, pieceId);
    }

    private long queuedClaims() {
        return jdbc.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
            "AND trigger_type = 'void_correction' AND status = 'queued'", Long.class, T);
    }
}
