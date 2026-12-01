package com.traceability.inventory;

import com.traceability.TestPostgres;
import com.traceability.analytics.AnalyticsPeriod;
import com.traceability.analytics.StockAnalyticsService;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Damaged pieces on transfers (B1 + B2, approved by Marawan 2026-12-01; V252 transfer_pieces.status_at_send). Every
 * path is the real one: TransferService (scan-out, reconcile, shortfall, bazar scan / batch), the real Lookup damage
 * move and Back to good (PieceAdjustService), the transfer's Shopify send claim (TransferShopifySync), the restore
 * decision (ShopifyInventoryService.claimPieceRestore + PieceShopifyRules), Main reconcile as app_user, Lookup and
 * Analytics. Shopify is a mock.
 *
 *   s1  send out and back takes a damaged piece: damaged → out_on_transfer, status_at_send 'damaged', sentDamaged in
 *       the answer, the send event marked sent_damaged; a good piece is 'available'
 *   s2  a bazar refuses a damaged piece (scan, top-up list, top-up send of a piece damaged after listing)
 *   s3  a one-way move refuses a damaged piece
 *   s4  remove mode: a damage-move piece and an inspection-damaged piece are NOT in the −N (payload.excluded
 *       sent_damaged); only the good piece is decremented. All damaged → skipped 'sent_damaged', no call. Leave mode
 *       → nothing.
 *   s5  back good: a damage-move piece → damage_restore move (key piece:transfer), an inspection piece → +1
 *       damaged_restore_increment — never also onTransferReturn's +1
 *   s6  back still damaged, then Lookup Back to good → the damage_restore move (the departure rule sees through the
 *       damaged trip)
 *   s7  back still damaged: outcome returned_damaged, event transfer_returned_damaged, no attributed_to (never a
 *       vendor loss), condition damaged, qty_condemned +1, no Shopify call. A normal condemned piece now sets
 *       condition damaged (decision 7) and keeps its vendor attribution.
 *   s8  shortfall: Sold (and Condemned) refused for pieces sent damaged; Lost takes the damaged piece first, no
 *       Shopify write; the same counts on a line with no damaged piece resolve exactly as before
 *   s9  Main reconcile away_counted leaves out a piece out on a transfer it left damaged
 *   s10 Analytics stock health: a piece out on a transfer it left damaged stays on the damaged-at-cost line
 *   s11 Lookup: sentDamaged (only then), phrase transfer_returned_damaged; detail lines carry the counts
 *   s12 app_user: the column is read under RLS for the tenant only
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TransferDamagedTest {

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
    @Autowired TransferService transfers;
    @Autowired PieceAdjustService adjust;
    @Autowired LookupService lookup;
    @Autowired StockAnalyticsService analytics;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopify;
    @MockBean ShopifyTokenProvider tokenProvider;

    JdbcTemplate appJdbc;
    DataSourceTransactionManager appTxm;

    record T(UUID id, UUID owner, UUID main, UUID away, UUID shirt, UUID scarf, String traced, String shop) {}

    final AtomicInteger seq = new AtomicInteger();

    @BeforeAll
    void appUser() {
        DataSource appDs = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        appJdbc = new JdbcTemplate(appDs);
        appTxm = new DataSourceTransactionManager(appDs);
    }

    @BeforeEach
    void reset() {
        Mockito.reset(shopify, tokenProvider);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        when(shopify.fetchAvailableQuantities(any(), any(), any(), anyList())).thenAnswer(inv -> {
            List<ShopifyGateway.InventoryLevel> out = new ArrayList<>();
            for (Object item : (List<?>) inv.getArgument(3)) out.add(new ShopifyGateway.InventoryLevel((String) item, 5));
            return out;
        });
        when(shopify.resolveInventoryItemIds(any(), any(), anyList())).thenReturn(Map.of());
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── s1 ────────────────────────────────────────────────────────────────────

    @Test
    void s1_sendOutAndBack_takesADamagedPiece() throws Exception {
        T t = tenant("s1");
        String d = damagedByLookup(t, t.shirt());
        String g = piece(t, t.shirt());
        UUID tr = create(t, "round_trip");

        TransferService.ScanOutResult rd = scanOut(t, tr, d);
        TransferService.ScanOutResult rg = scanOut(t, tr, g);
        assertThat(rd.success()).isTrue();
        assertThat(rd.sentDamaged()).isTrue();
        assertThat(rg.success()).isTrue();
        assertThat(rg.sentDamaged()).isFalse();
        assertThat(pieceStatus(d)).isEqualTo("out_on_transfer");
        assertThat(statusAtSend(tr, d)).isEqualTo("damaged");
        assertThat(statusAtSend(tr, g)).isEqualTo("available");
        Map<String, Object> ev = jdbc.queryForMap("SELECT from_status::text AS f, event_type, metadata->>'sent_damaged' AS sd " +
            "FROM piece_events WHERE piece_id = ? AND to_status = 'out_on_transfer'", d);
        assertThat(ev).containsEntry("f", "damaged").containsEntry("event_type", "transferred_out").containsEntry("sd", "true");
        // The JSON answer carries sentDamaged only when true.
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(om.writeValueAsString(rd)).contains("\"sentDamaged\":true");
        assertThat(om.writeValueAsString(rg)).doesNotContain("sentDamaged");
    }

    // ── s2 ────────────────────────────────────────────────────────────────────

    @Test
    void s2_bazarRefusesDamaged_scan_topUpList_topUpSend() throws Exception {
        T t = tenant("s2");
        String d = damagedByLookup(t, t.shirt());
        UUID bz = bazarTransfer(t);

        TransferService.ScanOutResult scan = TenantContext.runAs(t.id(), () -> transfers.scanOutForBazar(bz, barcode(d), t.owner(), false));
        assertThat(scan.success()).isFalse();
        assertThat(scan.code()).isEqualTo("PIECE_DAMAGED");
        assertThat(scan.messageEn()).contains("can't go to a bazar");
        assertThat(scan.messageAr()).isNotBlank();
        assertThat(pieceStatus(d)).isEqualTo("damaged");

        jdbc.update("UPDATE transfers SET status = 'sent', sent_at = now(), shopify_sync_mode = 'leave' WHERE id = ?", bz);
        UUID batch = TenantContext.runAs(t.id(), () -> transfers.openSendBatchForBazar(bz, t.owner()));
        TransferService.ScanOutResult listed = TenantContext.runAs(t.id(),
            () -> transfers.addScannedToBatchForBazar(bz, batch, barcode(d), t.owner()));
        assertThat(listed.code()).isEqualTo("PIECE_DAMAGED");

        // Listed while good, damaged since → the send refuses it by name.
        String later = piece(t, t.scarf());
        assertThat(TenantContext.runAs(t.id(), () -> transfers.addScannedToBatchForBazar(bz, batch, barcode(later), t.owner()))
            .success()).isTrue();
        TenantContext.runAs(t.id(), () -> { adjust.adjustPiece(later, "damaged", "damaged_in_storage", null, t.owner()); return null; });
        TransferService.BatchSendResult sent = TenantContext.runAs(t.id(),
            () -> transfers.sendBatchForBazar(bz, batch, t.owner(), "req-" + seq.incrementAndGet()));
        assertThat(sent.success()).isFalse();
        assertThat(sent.code()).isEqualTo("PIECE_DAMAGED");
        assertThat(sent.messageEn()).contains(shortCode(later));
        assertThat(pieceStatus(later)).isEqualTo("damaged");
    }

    // ── s3 ────────────────────────────────────────────────────────────────────

    @Test
    void s3_oneWayMoveRefusesDamaged() throws Exception {
        T t = tenant("s3");
        String d = damagedByLookup(t, t.shirt());
        UUID tr = create(t, "relocate_out");
        TransferService.ScanOutResult r = scanOut(t, tr, d);
        assertThat(r.success()).isFalse();
        assertThat(r.code()).isEqualTo("PIECE_DAMAGED");
        assertThat(r.messageEn()).isEqualTo("Damaged pieces can't be moved one-way yet — use Send out and back.");
        assertThat(r.messageAr()).contains("إرسال واسترجاع");
        assertThat(pieceStatus(d)).isEqualTo("damaged");
        assertThat(count("SELECT COUNT(*) FROM transfer_pieces WHERE transfer_id = ?", tr)).isZero();
    }

    // ── s4 ────────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void s4_removeMode_damagedPiecesNotInTheMinusN() throws Exception {
        T t = tenant("s4");
        String moved = damagedByLookup(t, t.shirt());
        String inspected = inspectionDamaged(t, t.shirt());
        String good = piece(t, t.scarf());
        UUID tr = roundTrip(t, moved, inspected, good);

        awaitSync(tr, "pushed");
        ArgumentCaptor<List<ShopifyGateway.InventoryDelta>> deltas = ArgumentCaptor.forClass(List.class);
        verify(shopify, times(1)).pushTransferOut(any(), any(), deltas.capture(), eq(t.traced()), any(), any());
        assertThat(deltas.getValue()).singleElement().satisfies(dl -> assertThat(dl.negativeDelta()).isEqualTo(-1));
        Map<String, Object> claim = jdbc.queryForMap("SELECT piece_ids::text AS ids, payload::text AS payload " +
            "FROM transfer_shopify_syncs WHERE transfer_id = ?", tr);
        assertThat((String) claim.get("ids")).contains(good).doesNotContain(moved).doesNotContain(inspected);
        assertThat((String) claim.get("payload")).contains(moved).contains(inspected).contains("sent_damaged");

        // Every piece damaged → a skipped claim, no call.
        UUID tr2 = roundTrip(t, damagedByLookup(t, t.scarf()));
        assertThat(jdbc.queryForMap("SELECT status, reason FROM transfer_shopify_syncs WHERE transfer_id = ?", tr2))
            .containsEntry("status", "skipped").containsEntry("reason", "sent_damaged");

        // Leave mode: nothing at all.
        jdbc.update("UPDATE locations SET shopify_sync_mode = 'leave' WHERE id = ?", t.away());
        UUID tr3 = roundTrip(t, damagedByLookup(t, t.shirt()));
        assertThat(count("SELECT COUNT(*) FROM transfer_shopify_syncs WHERE transfer_id = ?", tr3)).isZero();
        Thread.sleep(200);
        verify(shopify, times(1)).pushTransferOut(any(), any(), anyList(), any(), any(), any());
    }

    // ── s5 ────────────────────────────────────────────────────────────────────

    @Test
    void s5_backGood_restoreDecision_neverAlsoTheTransferReturnPlusOne() throws Exception {
        T t = tenant("s5");
        String moved = damagedByLookup(t, t.shirt());
        String inspected = inspectionDamaged(t, t.scarf());
        UUID tr = roundTrip(t, moved, inspected);

        run(t, () -> transfers.beginReconcile(tr, t.owner()));
        TransferService.ScanBackResult a = TenantContext.runAs(t.id(), () -> transfers.reconcileScanBack(tr, barcode(moved), "good", t.owner()));
        TransferService.ScanBackResult b = TenantContext.runAs(t.id(), () -> transfers.reconcileScanBack(tr, barcode(inspected), "good", t.owner()));
        assertThat(a.success()).isTrue();
        assertThat(a.sentDamaged()).isTrue();
        assertThat(a.outcome()).isEqualTo("returned_good");
        assertThat(b.sentDamaged()).isTrue();

        awaitClaim(t, "damage_restore", moved + ":" + tr, "applied");
        awaitClaim(t, "damaged_restore_increment", inspected + ":" + tr, "applied");
        verify(shopify, times(1)).moveDamagedToAvailable(any(), any(), eq("gid://shopify/InventoryItem/" + t.shirt()),
            eq(t.traced()), eq(1), any(), any(), any());
        verify(shopify, times(1)).pushPieceIncrement(any(), any(), eq("gid://shopify/InventoryItem/" + t.scarf()),
            eq(t.traced()), eq(1), any(), any(), any());
        Thread.sleep(300);
        assertThat(count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = 'transfer_return'",
            t.id())).as("never also onTransferReturn's +1").isZero();
        verify(shopify, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), eq("movement_received"), any());

        for (String p : List.of(moved, inspected)) {
            assertThat(pieceStatus(p)).isEqualTo("available");
            assertThat(jdbc.queryForObject("SELECT condition FROM pieces WHERE id = ?", String.class, p)).isEqualTo("good");
            assertThat(jdbc.queryForObject("SELECT current_location_id FROM pieces WHERE id = ?", UUID.class, p)).isEqualTo(t.main());
        }
        assertThat(jdbc.queryForObject("SELECT metadata->>'reason' FROM piece_events WHERE piece_id = ? " +
            "AND event_type = 'returned_from_transfer'", String.class, moved)).startsWith("Returned good from transfer to Showroom (");
    }

    // ── s6 ────────────────────────────────────────────────────────────────────

    @Test
    void s6_stillDamaged_thenBackToGood_sendsTheDamageRestoreMove() throws Exception {
        T t = tenant("s6");
        String moved = damagedByLookup(t, t.shirt());
        UUID tr = roundTrip(t, moved);
        run(t, () -> transfers.beginReconcile(tr, t.owner()));
        run(t, () -> transfers.reconcileScanBack(tr, barcode(moved), "condemned", t.owner()));
        assertThat(pieceStatus(moved)).isEqualTo("damaged");

        run(t, () -> adjust.restore(moved, "repaired", null, t.owner()));
        awaitClaim(t, "damage_restore", null, "applied");
        verify(shopify, times(1)).moveDamagedToAvailable(any(), any(), any(), eq(t.traced()), eq(1), any(), any(), any());
        verify(shopify, never()).pushPieceIncrement(any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    // ── s7 ────────────────────────────────────────────────────────────────────

    @Test
    void s7_backStillDamaged_noVendorAttribution_noShopify_conditionDamaged() throws Exception {
        T t = tenant("s7");
        String moved = damagedByLookup(t, t.shirt());
        String normal = piece(t, t.scarf());
        UUID tr = roundTrip(t, moved, normal);
        awaitSync(tr, "pushed");
        Mockito.clearInvocations(shopify);
        run(t, () -> transfers.beginReconcile(tr, t.owner()));

        TransferService.ScanBackResult r = TenantContext.runAs(t.id(),
            () -> transfers.reconcileScanBack(tr, barcode(moved), "condemned", t.owner()));
        assertThat(r.outcome()).isEqualTo("returned_damaged");
        assertThat(r.sentDamaged()).isTrue();
        assertThat(jdbc.queryForObject("SELECT outcome FROM transfer_pieces WHERE transfer_id = ? AND piece_id = ?",
            String.class, tr, moved)).isEqualTo("returned_damaged");
        Map<String, Object> ev = jdbc.queryForMap("SELECT event_type, metadata::text AS meta FROM piece_events " +
            "WHERE piece_id = ? AND from_status = 'out_on_transfer'", moved);
        assertThat(ev.get("event_type")).isEqualTo("transfer_returned_damaged");
        assertThat((String) ev.get("meta")).doesNotContain("attributed_to").doesNotContain("vendor");
        assertThat(count("SELECT COUNT(*) FROM piece_events WHERE tenant_id = ? AND (event_type = 'condemned_at_vendor' " +
            "OR metadata->>'attributed_to' = 'vendor') AND piece_id = ?", t.id(), moved)).as("not a vendor loss").isZero();
        assertThat(jdbc.queryForObject("SELECT condition FROM pieces WHERE id = ?", String.class, moved)).isEqualTo("damaged");
        assertThat(jdbc.queryForObject("SELECT current_location_id FROM pieces WHERE id = ?", UUID.class, moved)).isEqualTo(t.main());
        assertThat(jdbc.queryForObject("SELECT qty_condemned FROM transfer_lines WHERE transfer_id = ? AND variant_id = ?",
            Integer.class, tr, t.shirt())).isEqualTo(1);

        // A normal condemned piece: vendor-attributed as before, and now its condition follows (decision 7).
        run(t, () -> transfers.reconcileScanBack(tr, barcode(normal), "condemned", t.owner()));
        Map<String, Object> nev = jdbc.queryForMap("SELECT event_type, metadata->>'attributed_to' AS att FROM piece_events " +
            "WHERE piece_id = ? AND from_status = 'out_on_transfer'", normal);
        assertThat(nev).containsEntry("event_type", "condemned_at_vendor").containsEntry("att", "vendor");
        assertThat(jdbc.queryForObject("SELECT condition FROM pieces WHERE id = ?", String.class, normal)).isEqualTo("damaged");

        Thread.sleep(300);
        verifyNoInteractionsWithWrites();
    }

    // ── s8 ────────────────────────────────────────────────────────────────────

    @Test
    void s8_shortfall_soldRefusedForSentDamaged_lostTakesTheDamagedPiece() throws Exception {
        T t = tenant("s8");
        String moved = damagedByLookup(t, t.shirt());
        String good = piece(t, t.shirt());
        UUID tr = roundTrip(t, moved, good);
        awaitSync(tr, "pushed");
        Mockito.clearInvocations(shopify);
        run(t, () -> transfers.beginReconcile(tr, t.owner()));
        UUID line = jdbc.queryForObject("SELECT id FROM transfer_lines WHERE transfer_id = ? AND variant_id = ?", UUID.class, tr, t.shirt());

        TransferException sold = catchThrowableOfType(() -> run(t, () ->
            transfers.classifyShortfall(tr, line, new TransferService.ShortfallCounts(2, 0, 0), t.owner())), TransferException.class);
        assertThat(sold.code()).isEqualTo(TransferException.Code.SHORTFALL_SENT_DAMAGED);
        TransferException condemned = catchThrowableOfType(() -> run(t, () ->
            transfers.classifyShortfall(tr, line, new TransferService.ShortfallCounts(0, 0, 2), t.owner())), TransferException.class);
        assertThat(condemned.code()).isEqualTo(TransferException.Code.SHORTFALL_SENT_DAMAGED);
        assertThat(count("SELECT COUNT(*) FROM transfer_pieces WHERE transfer_id = ? AND outcome IS NOT NULL", tr)).isZero();

        // Lost 1 takes the piece that left damaged; Sold 1 then takes the good one.
        run(t, () -> transfers.classifyShortfall(tr, line, new TransferService.ShortfallCounts(0, 1, 0), t.owner()));
        assertThat(pieceStatus(moved)).isEqualTo("lost");
        assertThat(pieceStatus(good)).isEqualTo("out_on_transfer");
        assertThat(jdbc.queryForObject("SELECT metadata->>'sent_damaged' FROM piece_events WHERE piece_id = ? AND to_status = 'lost'",
            String.class, moved)).isEqualTo("true");
        run(t, () -> transfers.classifyShortfall(tr, line, new TransferService.ShortfallCounts(1, 0, 0), t.owner()));
        assertThat(pieceStatus(good)).isEqualTo("sold");
        Thread.sleep(300);
        verifyNoInteractionsWithWrites();

        // A line with no damaged piece: the same counts resolve the same pieces as before (oldest first: sold, lost,
        // condemned).
        String p1 = piece(t, t.scarf()), p2 = piece(t, t.scarf()), p3 = piece(t, t.scarf());
        UUID tr2 = roundTrip(t, p1, p2, p3);
        awaitSync(tr2, "pushed");
        run(t, () -> transfers.beginReconcile(tr2, t.owner()));
        UUID line2 = jdbc.queryForObject("SELECT id FROM transfer_lines WHERE transfer_id = ?", UUID.class, tr2);
        run(t, () -> transfers.classifyShortfall(tr2, line2, new TransferService.ShortfallCounts(1, 1, 1), t.owner()));
        assertThat(List.of(pieceStatus(p1), pieceStatus(p2), pieceStatus(p3))).containsExactly("sold", "lost", "damaged");
    }

    // ── s9 ────────────────────────────────────────────────────────────────────

    @Test
    void s9_mainReconcile_awayCountedLeavesOutPiecesSentDamaged() throws Exception {
        T t = tenant("s9");
        jdbc.update("UPDATE locations SET shopify_sync_mode = 'leave' WHERE id = ?", t.away());
        String moved = damagedByLookup(t, t.shirt());
        String good = piece(t, t.shirt());
        roundTrip(t, moved, good);   // leave mode: neither departure left Shopify's count
        String item = "gid://shopify/InventoryItem/" + t.shirt();
        when(shopify.fetchMainLevels(any(), any(), any(), anyList())).thenReturn(
            List.of(new ShopifyGateway.MainLevel(item, true, 9, 9, 0, 0)));   // a difference: a diff row is written

        MainReconcileService s = new MainReconcileService(appJdbc, appTxm, shopify, tokenProvider, new StoreRepository(appJdbc, appTxm));
        s.setReportOnly(true); s.setWriteShops(""); s.setPart1Since("2026-11-01T00:00:00Z"); s.setEnabled(true); s.setShops("");
        s.setConfirmAfterMinutes(0); s.setPart1WindowDays(30); s.setDebounceSeconds(0); s.setQueueBatch(500);
        s.setAmbiguousHoldMinutes(60); s.setPendingStaleMinutes(15);
        UUID run = TenantContext.runAs(t.id(), () -> s.runVariants(t.id(), List.of(t.shirt())));
        Map<String, Object> diff = jdbc.queryForMap("SELECT away_counted, custody_at_main FROM main_reconcile_diffs " +
            "WHERE run_id = ? AND variant_id = ?", run, t.shirt());
        assertThat(diff).containsEntry("away_counted", 1).containsEntry("custody_at_main", 0);   // the good piece only
    }

    // ── s10 ───────────────────────────────────────────────────────────────────

    @Test
    void s10_analytics_sentDamagedStaysOnTheDamagedLine() throws Exception {
        T t = tenant("s10");
        jdbc.update("UPDATE variants SET unit_cost = 100 WHERE id = ?", t.shirt());
        String moved = damagedByLookup(t, t.shirt());
        piece(t, t.shirt());
        AnalyticsPeriod period = AnalyticsPeriod.resolve("30d", null, null, LocalDate.now());
        StockAnalyticsService.Summary before = TenantContext.runAs(t.id(), () -> analytics.summary(period));
        roundTrip(t, moved);
        StockAnalyticsService.Summary after = TenantContext.runAs(t.id(), () -> analytics.summary(period));
        assertThat(before.damaged().pieces()).isEqualTo(1);
        assertThat(after.damaged().pieces()).isEqualTo(1);
        assertThat(after.damaged().valueAtCost()).isEqualByComparingTo("100");
        assertThat(after.inWarehouse()).isEqualTo(before.inWarehouse()).as("never sellable").isEqualTo(1);
    }

    // ── s11 ───────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void s11_lookupAndDetail() throws Exception {
        T t = tenant("s11");
        String moved = damagedByLookup(t, t.shirt());
        String good = piece(t, t.shirt());
        UUID tr = roundTrip(t, moved, good);

        Map<String, Object> lm = TenantContext.runAs(t.id(), () -> lookup.lookupPiece(barcode(moved), false));
        Map<String, Object> lg = TenantContext.runAs(t.id(), () -> lookup.lookupPiece(barcode(good), false));
        assertThat(lm).containsEntry("status", "out_on_transfer").containsEntry("sentDamaged", true);
        assertThat(lg).doesNotContainKey("sentDamaged");

        Map<String, Object> detail = TenantContext.runAs(t.id(), () -> transfers.getTransfer(tr));
        Map<String, Object> line = ((List<Map<String, Object>>) detail.get("lines")).get(0);
        assertThat(((Number) line.get("qty_sent_damaged")).intValue()).isEqualTo(1);
        assertThat(((Number) line.get("outstanding_sent_damaged")).intValue()).isEqualTo(1);
        assertThat(((Number) line.get("qty_still_damaged")).intValue()).isEqualTo(0);

        run(t, () -> transfers.beginReconcile(tr, t.owner()));
        run(t, () -> transfers.reconcileScanBack(tr, barcode(moved), "condemned", t.owner()));
        Map<String, Object> back = TenantContext.runAs(t.id(), () -> lookup.lookupPiece(barcode(moved), false));
        assertThat(back).doesNotContainKey("sentDamaged");
        assertThat(((List<Map<String, Object>>) back.get("timeline")).get(0)).containsEntry("phraseKey", "transfer_returned_damaged");
        Map<String, Object> line2 = ((List<Map<String, Object>>) TenantContext.runAs(t.id(), () -> transfers.getTransfer(tr))
            .get("lines")).get(0);
        assertThat(((Number) line2.get("qty_still_damaged")).intValue()).isEqualTo(1);
        assertThat(((Number) line2.get("outstanding_sent_damaged")).intValue()).isEqualTo(0);
    }

    // ── s12 ───────────────────────────────────────────────────────────────────

    @Test
    void s12_appUser_columnVisibleToItsTenantOnly() throws Exception {
        T a = tenant("s12a"), b = tenant("s12b");
        UUID tr = roundTrip(a, damagedByLookup(a, a.shirt()));
        assertThat(asAppUser(null, () -> appJdbc.queryForList(
            "SELECT status_at_send FROM transfer_pieces WHERE transfer_id = ?", String.class, tr))).isEmpty();
        assertThat(asAppUser(b.id(), () -> appJdbc.queryForList(
            "SELECT status_at_send FROM transfer_pieces WHERE transfer_id = ?", String.class, tr))).isEmpty();
        assertThat(asAppUser(a.id(), () -> appJdbc.queryForList(
            "SELECT status_at_send FROM transfer_pieces WHERE transfer_id = ?", String.class, tr))).containsExactly("damaged");
        // app_user may write it (the scan-out runs as app_user in production) — and the CHECK holds.
        assertThat(asAppUser(a.id(), () -> appJdbc.update(
            "UPDATE transfer_pieces SET status_at_send = 'damaged' WHERE transfer_id = ?", tr))).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> asAppUser(a.id(), () -> appJdbc.update(
            "UPDATE transfer_pieces SET status_at_send = 'lost' WHERE transfer_id = ?", tr)))
            .hasMessageContaining("status_at_send");
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private <R> R asAppUser(UUID tenant, java.util.function.Supplier<R> body) {
        TransactionTemplate tt = new TransactionTemplate(appTxm);
        if (tenant == null) return tt.execute(s -> body.get());
        return TenantContext.runAs(tenant, () -> tt.execute(s -> body.get()));
    }

    private void verifyNoInteractionsWithWrites() {
        verify(shopify, never()).pushTransferOut(any(), any(), anyList(), any(), any(), any());
        verify(shopify, never()).moveDamagedToAvailable(any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(shopify, never()).moveAvailableToDamaged(any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(shopify, never()).pushPieceIncrement(any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(shopify, never()).pushPieceWriteOff(any(), any(), any(), any(), anyInt(), any(), any());
        verify(shopify, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
    }

    private void run(T t, Runnable r) { TenantContext.runAs(t.id(), r); }

    private UUID create(T t, String mode) {
        return TenantContext.runAs(t.id(), () -> transfers.createTransfer("repair", t.away(), null, "trip", t.owner(), mode));
    }

    private TransferService.ScanOutResult scanOut(T t, UUID tr, String piece) {
        return TenantContext.runAs(t.id(), () -> transfers.scanOut(tr, barcode(piece), t.owner()));
    }

    /** A send-and-back: create, scan the pieces out, mark sent. */
    private UUID roundTrip(T t, String... pieces) {
        UUID tr = create(t, "round_trip");
        for (String p : pieces) assertThat(scanOut(t, tr, p).success()).as("scan-out " + p).isTrue();
        run(t, () -> transfers.markSent(tr, t.owner()));
        return tr;
    }

    private UUID bazarTransfer(T t) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO transfers (id, tenant_id, transfer_type, destination_location_id, created_by, transfer_mode, " +
            "source_location_id) VALUES (?, ?, 'bazar', ?, ?, 'round_trip', ?)", id, t.id(), t.away(), t.owner(), t.main());
        return id;
    }

    private String pieceStatus(String p) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, p);
    }

    private String statusAtSend(UUID tr, String p) {
        return jdbc.queryForObject("SELECT status_at_send FROM transfer_pieces WHERE transfer_id = ? AND piece_id = ?",
            String.class, tr, p);
    }

    private String shortCode(String p) {
        return jdbc.queryForObject("SELECT short_code FROM pieces WHERE id = ?", String.class, p);
    }

    private void awaitSync(UUID transfer, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            List<String> s = jdbc.queryForList("SELECT status FROM transfer_shopify_syncs WHERE transfer_id = ?", String.class, transfer);
            if (!s.isEmpty() && expected.equals(s.get(0))) return;
            if (System.currentTimeMillis() > deadline) throw new AssertionError("sync never reached " + expected + " (now " + s + ")");
            Thread.sleep(25);
        }
    }

    /** {@code triggerId} null = any claim of that type for the tenant. */
    private void awaitClaim(T t, String type, String triggerId, String status) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = ? " +
                "AND (?::text IS NULL OR trigger_id = ?::text) AND status = ?", t.id(), type, triggerId, triggerId, status) == 0) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError(type + " " + triggerId + " never reached " + status + ": " + jdbc.queryForList(
                    "SELECT trigger_type, trigger_id, status, skip_reason, error FROM shopify_inventory_adjustments " +
                    "WHERE tenant_id = ?", t.id()));
            }
            Thread.sleep(25);
        }
    }

    private int count(String sql, Object... args) { return jdbc.queryForObject(sql, Integer.class, args); }

    private static String barcode(String piece) { return "TD-" + piece; }

    /** Received at the main warehouse through a receipt whose receiving claim applied (Shopify counted it). */
    private String piece(T t, UUID variant) {
        String id = String.format("01TRANSFERDMG%013d", seq.incrementAndGet());
        UUID receipt = UUID.randomUUID();
        jdbc.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.id(), t.owner(), t.main());
        jdbc.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, payload, status) VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, '{}'::jsonb, 'applied')",
            t.id(), UUID.randomUUID(), variant, t.main(), receipt.toString());
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, receipt_id) " +
            "VALUES (?, ?, ?, ?, ?, 'available'::piece_status, ?, ?)", id, t.id(), variant, barcode(id), "D" + (1000000 + seq.get()),
            t.main(), receipt);
        return id;
    }

    /** A good piece damaged in Lookup: the real damage move (moveAvailableToDamaged) applied. */
    private String damagedByLookup(T t, UUID variant) throws Exception {
        String p = piece(t, variant);
        run(t, () -> adjust.adjustPiece(p, "damaged", "damaged_in_storage", null, t.owner()));
        long deadline = System.currentTimeMillis() + 10_000;
        while (count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = 'damage_move' " +
                "AND split_part(trigger_id, ':', 1) = ? AND status = 'applied'", t.id(), p) == 0) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("damage move never applied for " + p);
            Thread.sleep(25);
        }
        return p;
    }

    /** A piece graded damaged at return inspection (never back in Shopify's count). */
    private String inspectionDamaged(T t, UUID variant) {
        String p = piece(t, variant);
        jdbc.update("UPDATE pieces SET status = 'damaged', condition = 'damaged' WHERE id = ?", p);
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, actor_user_id) " +
            "VALUES (?, ?, 'delivered', 'with_courier', 'delivered', ?)", t.id(), p, t.owner());
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, actor_user_id) " +
            "VALUES (?, ?, 'return_received', 'delivered', 'return_pending_inspection', ?)", t.id(), p, t.owner());
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, from_status, to_status, actor_user_id) " +
            "VALUES (?, ?, 'damaged', 'return_pending_inspection', 'damaged', ?)", t.id(), p, t.owner());
        return p;
    }

    private T tenant(String name) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), owner = UUID.randomUUID();
        UUID main = UUID.randomUUID(), away = UUID.randomUUID(), product = UUID.randomUUID();
        String shop = name + "-" + tenant.toString().substring(0, 6) + ".myshopify.com";
        String traced = "gid://shopify/Location/" + shop;
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Transfer " + name);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            owner, tenant, name + "-" + tenant.toString().substring(0, 6) + "@test.local");
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes, last_sync_at) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', ?, now())", store, tenant, shop, SCOPES);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", main, tenant, traced);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
            "VALUES (?, ?, 'Showroom', 'warehouse', false, false)", away, tenant);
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
        return new T(tenant, owner, main, away, shirt, scarf, traced, shop);
    }
}
