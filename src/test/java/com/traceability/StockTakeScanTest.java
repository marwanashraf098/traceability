package com.traceability;

import com.traceability.inventory.*;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

/**
 * FR-21 Step 3: blind, idempotent stock-take scan.
 *
 * ss1 — in snapshot, condition agrees -> match
 * ss2 — in snapshot, condition disagrees -> condition_mismatch
 * ss3 — idempotent: same piece scanned x3 -> exactly 1 stock_take_scans row
 * ss4 — unknown barcode -> logged with raw_barcode/piece_id NULL, classification=unknown,
 *       NOT an error
 * ss5 — cross-tenant barcode -> resolves to nothing under RLS, behaves identically to an
 *       unknown barcode (never leaks that the piece exists under another tenant)
 * ss6 — not in snapshot, live status=lost -> unexpected_resurfaced
 * ss7 — not in snapshot, live status not lost -> out_of_scope
 * ss8 — scan against a non-open session -> 409
 * ss9 — invalid condition value -> 400
 *
 * 123ru7v3w65 — why an out_of_scope piece isn't in the count (reason + context; classification values unchanged).
 * Each runs on its own tenant (real TransferService flows, printed codes like P002243):
 * ss14 ON_TRANSFER_INBOUND (bring-back still preparing) · ss15 ON_TRANSFER_OUTBOUND (send-out still preparing) ·
 * ss16 LEFT_CUSTODY (sold / delivered) · ss17 WRITTEN_OFF (destroyed) · ss18 MOVED_AWAY (one-way move) ·
 * ss19 OTHER_LOCATION · ss20 OTHER_VARIANT · ss21 precedence (other variant AND other location → OTHER_LOCATION;
 * on a transfer AND other variant → ON_TRANSFER) · ss22 classification values unchanged (match / resurfaced / unknown
 * carry no reason; out_of_scope stays out_of_scope) · ss23 open-time warning (preview + open response), never blocks
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StockTakeScanTest {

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

    @Autowired StockTakeService   stockTake;
    @Autowired TransferService    transfers;
    @Autowired InventoryLedger    ledger;
    @Autowired JdbcTemplate       jdbc;
    @MockBean  JobScheduler       jobScheduler;

    UUID tenantId, actorId, storeId, productId, variantA;
    UUID fulfillmentLocationId, otherLocationId;
    UUID tenantB, actorB, storeB, productB, variantB, locationB;

    @BeforeAll
    void setupFixture() {
        tenantId   = UUID.randomUUID();
        actorId    = UUID.randomUUID();
        storeId    = UUID.randomUUID();
        productId  = UUID.randomUUID();
        variantA   = UUID.randomUUID();
        fulfillmentLocationId = UUID.randomUUID();
        otherLocationId       = UUID.randomUUID();

        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'StockTakeScanTenant')", tenantId);
        jdbc.update(
            "INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
            "VALUES (?, ?, 'Actor', 'sts@test.com', 'x', 'owner'::user_role)",
            actorId, tenantId);
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main WH', true)",
            fulfillmentLocationId, tenantId);
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Other WH', false)",
            otherLocationId, tenantId);
        jdbc.update(
            "INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, " +
            "    access_token_encrypted, access_token_expires_at) " +
            "VALUES (?, ?, 'shopify', 'sts.myshopify.com', 'connected', 'completed', 'enc', " +
            "    now() + interval '876000 hours')",
            storeId, tenantId);
        jdbc.update(
            "INSERT INTO products (id, tenant_id, store_id, external_id, title) " +
            "VALUES (?, ?, ?, 'gid://shopify/Product/STS', 'Sts Product')",
            productId, tenantId, storeId);
        jdbc.update(
            "INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
            "VALUES (?, ?, ?, 'gid://shopify/Variant/STSA', 'Variant A', 'STS-A')",
            variantA, tenantId, productId);

        // Second tenant, for the cross-tenant no-leak test.
        tenantB   = UUID.randomUUID();
        actorB    = UUID.randomUUID();
        storeB    = UUID.randomUUID();
        productB  = UUID.randomUUID();
        variantB  = UUID.randomUUID();
        locationB = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'StockTakeScanTenantB')", tenantB);
        jdbc.update(
            "INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
            "VALUES (?, ?, 'ActorB', 'stsb@test.com', 'x', 'owner'::user_role)",
            actorB, tenantB);
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'B WH', true)",
            locationB, tenantB);
        jdbc.update(
            "INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, " +
            "    access_token_encrypted, access_token_expires_at) " +
            "VALUES (?, ?, 'shopify', 'stsb.myshopify.com', 'connected', 'completed', 'enc', " +
            "    now() + interval '876000 hours')",
            storeB, tenantB);
        jdbc.update(
            "INSERT INTO products (id, tenant_id, store_id, external_id, title) " +
            "VALUES (?, ?, ?, 'gid://shopify/Product/STSB', 'Sts Product B')",
            productB, tenantB, storeB);
        jdbc.update(
            "INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
            "VALUES (?, ?, ?, 'gid://shopify/Variant/STSB', 'Variant B', 'STS-B')",
            variantB, tenantB, productB);
    }

    @AfterEach
    void cleanPieces() {
        jdbc.update("DELETE FROM stock_take_scans WHERE tenant_id IN (?, ?)",           tenantId, tenantB);
        jdbc.update("DELETE FROM stock_take_expected WHERE tenant_id IN (?, ?)",        tenantId, tenantB);
        jdbc.update("DELETE FROM stock_take_scope_variants WHERE tenant_id IN (?, ?)",  tenantId, tenantB);
        jdbc.update("DELETE FROM stock_take_sessions WHERE tenant_id IN (?, ?)",        tenantId, tenantB);
        jdbc.update("DELETE FROM piece_events WHERE tenant_id IN (?, ?)",               tenantId, tenantB);
        jdbc.update("DELETE FROM pieces WHERE tenant_id IN (?, ?)",                     tenantId, tenantB);
    }

    // ss1: in snapshot, condition agrees -> match
    @Test
    void ss1_inSnapshot_conditionAgrees_match() {
        String piece = seedPiece("SS1", variantA, fulfillmentLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        Map<String, Object> result;
        TenantContext.set(tenantId);
        try {
            result = stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
        } finally {
            TenantContext.clear();
        }

        assertThat(result.get("classification")).isEqualTo("match");
        assertThat(result.get("pieceId")).isEqualTo(piece);
    }

    // ss2: in snapshot, condition disagrees -> condition_mismatch
    @Test
    void ss2_inSnapshot_conditionDisagrees_mismatch() {
        String piece = seedPiece("SS2", variantA, fulfillmentLocationId, tenantId, "damaged");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        Map<String, Object> result;
        TenantContext.set(tenantId);
        try {
            // status_at_open='damaged' -> expected condition 'damaged'; scanned 'good' -> mismatch.
            result = stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
        } finally {
            TenantContext.clear();
        }

        assertThat(result.get("classification")).isEqualTo("condition_mismatch");
    }

    // ss3: idempotent — same piece scanned x3 -> exactly 1 row
    @Test
    void ss3_idempotent_samePieceScannedThrice_oneRow() {
        String piece = seedPiece("SS3", variantA, fulfillmentLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        TenantContext.set(tenantId);
        try {
            stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
            stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
            Map<String, Object> third = stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
            assertThat(third.get("alreadyScanned")).isEqualTo(true);
        } finally {
            TenantContext.clear();
        }

        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM stock_take_scans WHERE session_id = ? AND piece_id = ?",
            Integer.class, sessionId, piece);
        assertThat(count).isEqualTo(1);
    }

    // ss4: unknown barcode -> logged, not errored
    @Test
    void ss4_unknownBarcode_loggedNotErrored() {
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        Map<String, Object> result;
        TenantContext.set(tenantId);
        try {
            result = stockTake.scan(sessionId, "GARBAGE-BARCODE-NEVER-ISSUED", "good", actorId);
        } finally {
            TenantContext.clear();
        }

        assertThat(result.get("classification")).isEqualTo("unknown");
        assertThat(result.get("pieceId")).isNull();

        Map<String, Object> row = jdbc.queryForMap(
            "SELECT piece_id, raw_barcode FROM stock_take_scans WHERE session_id = ? AND raw_barcode = ?",
            sessionId, "GARBAGE-BARCODE-NEVER-ISSUED");
        assertThat(row.get("piece_id")).isNull();
        assertThat(row.get("raw_barcode")).isEqualTo("GARBAGE-BARCODE-NEVER-ISSUED");
    }

    // ss5: cross-tenant barcode -> resolves to nothing, never leaks existence
    @Test
    void ss5_crossTenantBarcode_neverLeaksExistence() {
        String crossPiece = seedPiece("SS5CROSS", variantB, locationB, tenantB, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        Map<String, Object> result;
        TenantContext.set(tenantId);
        try {
            result = stockTake.scan(sessionId, "PC-" + crossPiece, "good", actorId);
        } finally {
            TenantContext.clear();
        }

        // Identical shape to a genuinely unknown barcode — no error, no leaked pieceId.
        assertThat(result.get("classification")).isEqualTo("unknown");
        assertThat(result.get("pieceId")).isNull();

        Integer tenantARows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM stock_take_scans WHERE session_id = ? AND raw_barcode = ?",
            Integer.class, sessionId, "PC-" + crossPiece);
        assertThat(tenantARows).as("logged under tenant A's own scan, not resolved to tenant B's piece").isEqualTo(1);

        Integer resolvedAsRealPiece = jdbc.queryForObject(
            "SELECT COUNT(*) FROM stock_take_scans WHERE session_id = ? AND piece_id = ?",
            Integer.class, sessionId, crossPiece);
        assertThat(resolvedAsRealPiece).as("tenant B's piece_id must never appear").isEqualTo(0);
    }

    // ss6: not in snapshot, live status=lost -> unexpected_resurfaced
    @Test
    void ss6_notInSnapshot_liveStatusLost_unexpectedResurfaced() {
        // Never at the fulfillment location — excluded from the snapshot regardless of scope.
        String piece = seedPiece("SS6", variantA, otherLocationId, tenantId, "available");
        TenantContext.set(tenantId);
        try {
            ledger.transition(piece, PieceStatus.AVAILABLE, PieceStatus.LOST,
                "adjusted", actorId, TransitionContext.empty());
        } finally {
            TenantContext.clear();
        }

        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        Map<String, Object> result;
        TenantContext.set(tenantId);
        try {
            result = stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
        } finally {
            TenantContext.clear();
        }

        assertThat(result.get("classification")).isEqualTo("unexpected_resurfaced");
        assertThat(result.get("pieceId")).isEqualTo(piece);
    }

    // ss7: not in snapshot, live status not lost -> out_of_scope
    @Test
    void ss7_notInSnapshot_notLost_outOfScope() {
        String piece = seedPiece("SS7", variantA, otherLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        Map<String, Object> result;
        TenantContext.set(tenantId);
        try {
            result = stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
        } finally {
            TenantContext.clear();
        }

        assertThat(result.get("classification")).isEqualTo("out_of_scope");
    }

    // ss8: scan against a non-open session -> 409
    @Test
    void ss8_nonOpenSession_returns409() {
        String piece = seedPiece("SS8", variantA, fulfillmentLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);
        jdbc.update("UPDATE stock_take_sessions SET status = 'cancelled' WHERE id = ?", sessionId);

        TenantContext.set(tenantId);
        try {
            assertThatThrownBy(() -> stockTake.scan(sessionId, "PC-" + piece, "good", actorId))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT));
        } finally {
            TenantContext.clear();
        }
    }

    // ss9: invalid condition value -> 400
    @Test
    void ss9_invalidCondition_returns400() {
        String piece = seedPiece("SS9", variantA, fulfillmentLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        TenantContext.set(tenantId);
        try {
            assertThatThrownBy(() -> stockTake.scan(sessionId, "PC-" + piece, "bogus", actorId))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST));
        } finally {
            TenantContext.clear();
        }
    }

    // ss10: unscan clears the block — piece reverts to uncounted, re-scan succeeds
    @Test
    void ss10_unscan_revertsToUncountedAndReScanSucceeds() {
        String piece = seedPiece("SS10", variantA, fulfillmentLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        TenantContext.set(tenantId);
        try {
            stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
            Integer countAfterScan = jdbc.queryForObject(
                "SELECT COUNT(*) FROM stock_take_scans WHERE session_id = ? AND piece_id = ?",
                Integer.class, sessionId, piece);
            assertThat(countAfterScan).isEqualTo(1);

            stockTake.unscan(sessionId, piece);
            Integer countAfterUnscan = jdbc.queryForObject(
                "SELECT COUNT(*) FROM stock_take_scans WHERE session_id = ? AND piece_id = ?",
                Integer.class, sessionId, piece);
            assertThat(countAfterUnscan).as("unscan deletes the row — piece reverts to uncounted")
                .isEqualTo(0);

            // Re-scan must succeed (not silently swallowed by the now-cleared idempotent
            // insert block) and record a fresh row.
            Map<String, Object> rescan = stockTake.scan(sessionId, "PC-" + piece, "damaged", actorId);
            assertThat(rescan.get("alreadyScanned")).isEqualTo(false);
            Integer countAfterRescan = jdbc.queryForObject(
                "SELECT COUNT(*) FROM stock_take_scans WHERE session_id = ? AND piece_id = ?",
                Integer.class, sessionId, piece);
            assertThat(countAfterRescan).isEqualTo(1);
            String recordedCondition = jdbc.queryForObject(
                "SELECT scanned_condition FROM stock_take_scans WHERE session_id = ? AND piece_id = ?",
                String.class, sessionId, piece);
            assertThat(recordedCondition).as("re-scan recorded the NEW condition, not a stale one")
                .isEqualTo("damaged");
        } finally {
            TenantContext.clear();
        }
    }

    // ss11: unscan of a never-scanned piece -> 204 no-op, not an error
    @Test
    void ss11_unscanNeverScannedPiece_noOpNotError() {
        String piece = seedPiece("SS11", variantA, fulfillmentLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        TenantContext.set(tenantId);
        try {
            assertThatCode(() -> stockTake.unscan(sessionId, piece)).doesNotThrowAnyException();
        } finally {
            TenantContext.clear();
        }
    }

    // ss12: unscan on a non-open (finalized/cancelled) session -> 409, same guard as scan()
    @Test
    void ss12_unscanOnNonOpenSession_returns409() {
        String piece = seedPiece("SS12", variantA, fulfillmentLocationId, tenantId, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        TenantContext.set(tenantId);
        try {
            stockTake.scan(sessionId, "PC-" + piece, "good", actorId);
        } finally {
            TenantContext.clear();
        }
        jdbc.update("UPDATE stock_take_sessions SET status = 'cancelled' WHERE id = ?", sessionId);

        TenantContext.set(tenantId);
        try {
            assertThatThrownBy(() -> stockTake.unscan(sessionId, piece))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT));
        } finally {
            TenantContext.clear();
        }
    }

    // ss13: unscan of a cross-tenant piece -> NOT_FOUND, same non-leak posture as scan()
    @Test
    void ss13_unscanCrossTenantPiece_returnsNotFound() {
        String crossPiece = seedPiece("SS13CROSS", variantB, locationB, tenantB, "available");
        UUID sessionId = openAllScope(tenantId, fulfillmentLocationId, actorId);

        TenantContext.set(tenantId);
        try {
            assertThatThrownBy(() -> stockTake.unscan(sessionId, crossPiece))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND));
        } finally {
            TenantContext.clear();
        }
    }

    // ── 123ru7v3w65: out-of-scope reasons ────────────────────────────────────

    /** A tenant of its own: main warehouse + Lokaminia + Showroom, one product with two variants. */
    record Shop(UUID tenant, UUID actor, UUID main, UUID lokaminia, UUID showroom, UUID jacketM, UUID jacketL) {}

    private Shop shop(String tag) {
        UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID(), main = UUID.randomUUID();
        UUID lok = UUID.randomUUID(), show = UUID.randomUUID(), store = UUID.randomUUID(), product = UUID.randomUUID();
        UUID m = UUID.randomUUID(), l = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Reasons " + tag);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'x', 'owner'::user_role)",
            actor, tenant, tag + "-" + actor + "@test.local");
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main Warehouse', true)", main, tenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_fulfillment) VALUES (?, ?, 'Lokaminia', 'showroom', false)", lok, tenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_fulfillment) VALUES (?, ?, 'Showroom', 'showroom', false)", show, tenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, access_token_expires_at) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', now() + interval '876000 hours')", store, tenant, tag + "-" + store + ".myshopify.com");
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Detroit Worker Jacket')",
            product, tenant, store, "gid://shopify/Product/" + product);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'M / Pastel Ivory', ?)",
            m, tenant, product, "gid://shopify/ProductVariant/" + m, "DWJ-M-" + tag);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'L / Pastel Ivory', ?)",
            l, tenant, product, "gid://shopify/ProductVariant/" + l, "DWJ-L-" + tag);
        return new Shop(tenant, actor, main, lok, show, m, l);
    }

    private String tagged(Shop s, String code, UUID variant, UUID location, String status) {
        String id = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
            "VALUES (?, ?, ?, ?, ?, ?::piece_status, ?)", id, s.tenant(), variant, "PC-" + id, code, status, location);
        return id;
    }

    private <T> T as(Shop s, java.util.function.Supplier<T> body) {
        TenantContext.set(s.tenant());
        try { return body.get(); } finally { TenantContext.clear(); }
    }

    private UUID openScoped(Shop s, UUID... variants) {
        return as(s, () -> (UUID) stockTake.openSession("variant_subset", java.util.List.of(variants), s.main(), null, s.actor())
            .get("sessionId"));
    }

    private Map<String, Object> scanCode(Shop s, UUID session, String code) {
        return as(s, () -> stockTake.scan(session, code, "good", s.actor()));
    }

    private void scannedOut(TransferService.ScanOutResult r) {
        assertThat(r.success()).as("scan-out: " + r).isTrue();
    }

    /** One-way move of the piece to Lokaminia (closed: transferred_out there). */
    private void movedToLokaminia(Shop s, String code) {
        as(s, () -> {
            UUID out = transfers.createTransfer("other", s.lokaminia(), null, null, s.actor(), "relocate_out");
            scannedOut(transfers.scanOut(out, code, s.actor()));
            transfers.closeOneWay(out, s.actor());
            return null;
        });
    }

    /** Moved to Lokaminia, then put on a bring-back to the main warehouse that is still preparing. */
    private UUID onBringBack(Shop s, String code) {
        movedToLokaminia(s, code);
        return as(s, () -> {
            UUID ret = transfers.createTransfer("other", s.main(), null, null, s.actor(), "relocate_return", s.lokaminia());
            scannedOut(transfers.returnScanOut(ret, code, s.actor()));
            return ret;
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> transferOf(Map<String, Object> r) { return (Map<String, Object>) r.get("transfer"); }

    @Test
    void ss14_bringBackStillPreparing_onTransferInbound_namesTheTransfer() {
        Shop s = shop("ss14");
        tagged(s, "P002243", s.jacketM(), s.main(), "available");
        UUID ret = onBringBack(s, "P002243");
        UUID session = openScoped(s, s.jacketM());

        Map<String, Object> r = scanCode(s, session, "P002243");
        assertThat(r).containsEntry("classification", "out_of_scope").containsEntry("reason", "ON_TRANSFER_INBOUND")
            .doesNotContainKeys("pieceStatus", "locationName");
        assertThat(transferOf(r)).containsEntry("id", ret).containsEntry("mode", "relocate_return")
            .containsEntry("status", "preparing").containsEntry("from", "Lokaminia").containsEntry("to", "Main Warehouse")
            .containsEntry("canReceivePiece", false);
    }

    @Test
    void ss15_sendOutStillPreparing_onTransferOutbound() {
        Shop s = shop("ss15");
        tagged(s, "P002238", s.jacketM(), s.main(), "available");
        UUID rt = as(s, () -> {
            UUID id = transfers.createTransfer("showroom", s.showroom(), null, null, s.actor());
            scannedOut(transfers.scanOut(id, "P002238", s.actor()));
            return id;
        });
        UUID session = openScoped(s, s.jacketM());

        Map<String, Object> r = scanCode(s, session, "P002238");
        assertThat(r).containsEntry("classification", "out_of_scope").containsEntry("reason", "ON_TRANSFER_OUTBOUND");
        assertThat(transferOf(r)).containsEntry("id", rt).containsEntry("mode", "round_trip").containsEntry("status", "preparing")
            .containsEntry("from", "Main Warehouse").containsEntry("to", "Showroom").containsEntry("canReceivePiece", false);
    }

    @Test
    void ss16_soldOrDelivered_leftCustody_withTheRawStatus() {
        Shop s = shop("ss16");
        tagged(s, "P004001", s.jacketM(), s.main(), "sold");
        tagged(s, "P004002", s.jacketM(), s.main(), "delivered");
        UUID session = openScoped(s, s.jacketM());

        assertThat(scanCode(s, session, "P004001")).containsEntry("classification", "out_of_scope")
            .containsEntry("reason", "LEFT_CUSTODY").containsEntry("pieceStatus", "sold").doesNotContainKey("transfer");
        assertThat(scanCode(s, session, "P004002")).containsEntry("reason", "LEFT_CUSTODY").containsEntry("pieceStatus", "delivered");
    }

    @Test
    void ss17_destroyed_writtenOff() {
        Shop s = shop("ss17");
        tagged(s, "P004101", s.jacketM(), s.main(), "destroyed");
        UUID session = openScoped(s, s.jacketM());

        assertThat(scanCode(s, session, "P004101")).containsEntry("classification", "out_of_scope")
            .containsEntry("reason", "WRITTEN_OFF").containsEntry("pieceStatus", "destroyed");
    }

    @Test
    void ss18_movedOneWay_movedAway_namesWhere() {
        Shop s = shop("ss18");
        tagged(s, "P004201", s.jacketM(), s.main(), "available");
        movedToLokaminia(s, "P004201");
        UUID session = openScoped(s, s.jacketM());

        assertThat(scanCode(s, session, "P004201")).containsEntry("classification", "out_of_scope")
            .containsEntry("reason", "MOVED_AWAY").containsEntry("locationName", "Lokaminia").doesNotContainKey("transfer");
    }

    @Test
    void ss19_availableElsewhere_otherLocation() {
        Shop s = shop("ss19");
        tagged(s, "P004301", s.jacketM(), s.showroom(), "available");
        UUID session = openScoped(s, s.jacketM());

        assertThat(scanCode(s, session, "P004301")).containsEntry("classification", "out_of_scope")
            .containsEntry("reason", "OTHER_LOCATION").containsEntry("locationName", "Showroom");
    }

    @Test
    void ss20_variantOutsideTheScope_otherVariant() {
        Shop s = shop("ss20");
        tagged(s, "P004401", s.jacketL(), s.main(), "available");
        UUID session = openScoped(s, s.jacketM());

        Map<String, Object> r = scanCode(s, session, "P004401");
        assertThat(r).containsEntry("classification", "out_of_scope").containsEntry("reason", "OTHER_VARIANT")
            .doesNotContainKeys("transfer", "pieceStatus", "locationName");
    }

    @Test
    void ss21_precedence_location_beatsVariant_transfer_beatsVariant() {
        Shop s = shop("ss21");
        tagged(s, "P004501", s.jacketL(), s.showroom(), "available");     // other variant AND other location
        tagged(s, "P004502", s.jacketL(), s.main(), "available");
        onBringBack(s, "P004502");                                         // other variant AND on a bring-back
        UUID session = openScoped(s, s.jacketM());

        assertThat(scanCode(s, session, "P004501")).containsEntry("reason", "OTHER_LOCATION");
        assertThat(scanCode(s, session, "P004502")).containsEntry("reason", "ON_TRANSFER_INBOUND");
    }

    @Test
    void ss22_classificationValuesUnchanged_reasonOnlyOnOutOfScope() {
        Shop s = shop("ss22");
        tagged(s, "P004601", s.jacketM(), s.main(), "available");          // in the count
        tagged(s, "P004602", s.jacketM(), s.main(), "lost");
        tagged(s, "P004603", s.jacketM(), s.showroom(), "available");
        UUID session = openScoped(s, s.jacketM());

        assertThat(scanCode(s, session, "P004601")).containsEntry("classification", "match")
            .doesNotContainKeys("reason", "transfer", "pieceStatus", "locationName");
        assertThat(scanCode(s, session, "P004602")).containsEntry("classification", "unexpected_resurfaced")
            .doesNotContainKeys("reason", "transfer", "pieceStatus", "locationName");
        assertThat(scanCode(s, session, "P999999")).containsEntry("classification", "unknown").doesNotContainKey("reason");
        Map<String, Object> out = scanCode(s, session, "P004603");
        assertThat(out.get("classification")).isEqualTo("out_of_scope");
        assertThat(out).as("same keys as before, plus the reason + its context only").containsKeys("reason", "locationName")
            .containsOnlyKeys("sessionId", "barcode", "scanDevice", "pieceId", "alreadyScanned", "classification",
                "reason", "locationName");
    }

    @Test
    @SuppressWarnings("unchecked")
    void ss23_openTimeWarning_inboundAndOutbound_inScopeOnly_neverBlocks() {
        Shop s = shop("ss23");
        tagged(s, "P004701", s.jacketM(), s.main(), "available");
        tagged(s, "P004702", s.jacketM(), s.main(), "available");
        tagged(s, "P004703", s.jacketM(), s.main(), "available");
        tagged(s, "P004704", s.jacketL(), s.main(), "available");
        movedToLokaminia(s, "P004702");
        UUID ret = onBringBack(s, "P004701");
        as(s, () -> { scannedOut(transfers.returnScanOut(ret, "P004702", s.actor())); return null; });
        UUID rt = as(s, () -> {
            UUID id = transfers.createTransfer("showroom", s.showroom(), null, null, s.actor());
            scannedOut(transfers.scanOut(id, "P004703", s.actor()));
            scannedOut(transfers.scanOut(id, "P004704", s.actor()));
            return id;
        });

        Map<String, Object> preview = as(s, () -> stockTake.previewOpenTransfers(java.util.List.of(s.jacketM()), null));
        java.util.List<Map<String, Object>> rows = (java.util.List<Map<String, Object>>) preview.get("openTransfers");
        assertThat(rows).extracting(w -> w.get("id")).as("newest first").containsExactly(rt, ret);
        assertThat(rows.get(0)).containsEntry("direction", "outbound").containsEntry("pieceCount", 1)
            .containsEntry("from", "Main Warehouse").containsEntry("to", "Showroom");
        assertThat(rows.get(1)).containsEntry("direction", "inbound").containsEntry("pieceCount", 2)
            .containsEntry("from", "Lokaminia").containsEntry("to", "Main Warehouse").containsEntry("mode", "relocate_return");
        java.util.List<Map<String, Object>> all = (java.util.List<Map<String, Object>>)
            as(s, () -> stockTake.previewOpenTransfers(null, null)).get("openTransfers");
        assertThat(all).filteredOn(w -> rt.equals(w.get("id"))).singleElement()
            .satisfies(w -> assertThat(w).containsEntry("pieceCount", 2));

        Map<String, Object> opened = as(s, () -> stockTake.openSession("variant_subset", java.util.List.of(s.jacketM()),
            s.main(), null, s.actor()));
        assertThat(opened).as("opening is never blocked").containsKey("sessionId");
        assertThat((java.util.List<Map<String, Object>>) opened.get("openTransfers")).extracting(w -> w.get("id"))
            .containsExactly(rt, ret);
        UUID session = (UUID) opened.get("sessionId");
        assertThat((java.util.List<Map<String, Object>>) as(s, () -> stockTake.getSessionDetail(session)).get("openTransfers"))
            .as("the scan screen's banner: the same list on the session detail").extracting(w -> w.get("id"))
            .containsExactly(rt, ret);
        Map<String, Object> other = as(s, () -> stockTake.previewOpenTransfers(java.util.List.of(UUID.randomUUID()), null));
        assertThat((java.util.List<?>) other.get("openTransfers")).as("nothing in scope on the way → empty").isEmpty();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private UUID openAllScope(UUID tenant, UUID locationId, UUID actor) {
        UUID sessionId;
        TenantContext.set(tenant);
        try {
            Map<String, Object> result = stockTake.openSession("all", null, locationId, null, actor);
            sessionId = (UUID) result.get("sessionId");
        } finally {
            TenantContext.clear();
        }
        return sessionId;
    }

    private String seedPiece(String label, UUID variantId, UUID locationId, UUID tenant, String status) {
        String id = UlidGenerator.generate();
        // Barcode format PC-<ulid> matches production (ReceivingService.batchReceive) so
        // scan() resolves it the same way real scans do; label kept only for test readability.
        jdbc.update(
            "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), ?::piece_status, ?)",
            id, tenant, variantId, "PC-" + id, label + id, status, locationId);
        return id;
    }
}
