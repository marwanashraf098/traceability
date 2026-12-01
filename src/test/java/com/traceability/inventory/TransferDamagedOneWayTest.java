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
 * Damaged pieces on one-way moves (B3, approved by Marawan 2026-12-01). Real paths: TransferService (scan-out,
 * closeOneWay, returnScanOut, the bring-back's reconcile), the real Lookup damage move / Back to good, the transfer's
 * Shopify send claim, the restore decision, Main reconcile as app_user, stock by location, Lookup and Analytics.
 * Shopify is a mock.
 *
 *   o1  a one-way move takes a damaged piece; close → damaged AT THE DESTINATION (event moved_damaged: transfer_id,
 *       from / to location; no attributed_to; condition damaged), never transferred_out. The good piece on the same
 *       move goes exactly as before (transferred_out, relocated_out) and is the only one in the −N (remove mode).
 *   o2  no Shopify write on send or close for a damaged piece — remove mode (claim skipped sent_damaged) and leave mode
 *   o3  Main reconcile after a damaged one-way move: not in custody, not in away_counted, target 0 = Shopify's
 *       on_hand − damaged → no difference, no write (the damaged bucket shows as report-only damaged_only)
 *   o4  stock by location: never "At location" good stock (during the move nor after) — the breakdown counts it damaged
 *   o5  Bring back: the picker lists it (damaged), returnScanOut takes it (damaged → out_on_transfer, status_at_send
 *       damaged, sentDamaged); Still damaged → damaged at Main, returned_damaged, no Shopify write. A damaged piece not
 *       moved there one-way is refused.
 *   o6  Bring back, Back good: damage-move piece → damage_restore move (key piece:transfer), never transfer_return
 *   o7  Bring back, Back good: an inspection-damaged piece → +1 damaged_restore_increment
 *   o8  Lookup "Damaged · location" (damagedAway, phrase moved_damaged); Back to good refused there; Analytics keeps it
 *       on the damaged-at-cost line
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TransferDamagedOneWayTest {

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
    InventoryStockController stock;   // plain instance, as InventoryLocationStockTest builds it (no @PreAuthorize proxy)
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
        stock = new InventoryStockController(jdbc, txm, new VariantStockService(jdbc), java.time.Clock.systemUTC());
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

    // ── o1 ────────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void o1_oneWay_damagedEndsDamagedAtTheDestination_goodAsBefore() throws Exception {
        T t = tenant("o1");
        String d = damagedByLookup(t, t.shirt());
        String g = piece(t, t.scarf());
        UUID tr = create(t, "relocate_out");
        TransferService.ScanOutResult rd = scanOut(t, tr, d);
        TransferService.ScanOutResult rg = scanOut(t, tr, g);
        assertThat(rd.success()).isTrue();
        assertThat(rd.sentDamaged()).isTrue();
        assertThat(rg.sentDamaged()).isFalse();
        assertThat(statusAtSend(tr, d)).isEqualTo("damaged");

        run(t, () -> transfers.closeOneWay(tr, t.owner()));

        assertThat(pieceStatus(d)).isEqualTo("damaged");
        assertThat(location(d)).isEqualTo(t.away());
        assertThat(jdbc.queryForObject("SELECT condition FROM pieces WHERE id = ?", String.class, d)).isEqualTo("damaged");
        Map<String, Object> ev = jdbc.queryForMap("SELECT event_type, from_status::text AS f, metadata->>'transfer_id' AS tid, " +
            "metadata->>'from_location_id' AS fl, metadata->>'to_location_id' AS tl, jsonb_exists(metadata, 'attributed_to') AS vendor " +
            "FROM piece_events WHERE piece_id = ? ORDER BY occurred_at DESC, id DESC LIMIT 1", d);
        assertThat(ev).containsEntry("event_type", "moved_damaged").containsEntry("f", "out_on_transfer")
            .containsEntry("tid", tr.toString()).containsEntry("fl", t.main().toString()).containsEntry("tl", t.away().toString())
            .containsEntry("vendor", false);
        assertThat(count("SELECT COUNT(*) FROM piece_events WHERE piece_id = ? AND to_status = 'transferred_out'", d)).isZero();
        assertThat(jdbc.queryForObject("SELECT outcome FROM transfer_pieces WHERE transfer_id = ? AND piece_id = ?", String.class, tr, d))
            .isEqualTo("relocated");

        // The good piece: exactly as before.
        assertThat(pieceStatus(g)).isEqualTo("transferred_out");
        assertThat(location(g)).isEqualTo(t.away());
        assertThat(jdbc.queryForObject("SELECT event_type FROM piece_events WHERE piece_id = ? ORDER BY occurred_at DESC, id DESC LIMIT 1",
            String.class, g)).isEqualTo("relocated_out");
        assertThat(jdbc.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, tr)).isEqualTo("closed");

        // Remove mode: only the good piece is in the −N; the damaged one is excluded (sent_damaged).
        awaitSync(tr, "pushed");
        ArgumentCaptor<List> deltas = ArgumentCaptor.forClass(List.class);
        verify(shopify, times(1)).pushTransferOut(any(), any(), deltas.capture(), any(), any(), any());
        assertThat(deltas.getValue()).hasSize(1);
        assertThat(deltas.getValue().get(0).toString()).contains("gid://shopify/InventoryItem/" + t.scarf());
        String payload = jdbc.queryForObject("SELECT payload::text FROM transfer_shopify_syncs WHERE transfer_id = ?", String.class, tr);
        assertThat(payload).contains("sent_damaged").contains(d);
    }

    // ── o2 ────────────────────────────────────────────────────────────────────

    @Test
    void o2_noShopifyWrite_onSendOrClose_bothModes() throws Exception {
        T t = tenant("o2");
        String removeMode = damagedByLookup(t, t.shirt());
        UUID trRemove = create(t, "relocate_out");
        assertThat(scanOut(t, trRemove, removeMode).success()).isTrue();
        run(t, () -> transfers.closeOneWay(trRemove, t.owner()));
        awaitSync(trRemove, "skipped");
        assertThat(jdbc.queryForObject("SELECT reason FROM transfer_shopify_syncs WHERE transfer_id = ?", String.class, trRemove))
            .isEqualTo("sent_damaged");

        jdbc.update("UPDATE locations SET shopify_sync_mode = 'leave' WHERE id = ?", t.away());
        String leaveMode = damagedByLookup(t, t.scarf());
        Mockito.clearInvocations(shopify);
        UUID trLeave = create(t, "relocate_out");
        assertThat(scanOut(t, trLeave, leaveMode).success()).isTrue();
        run(t, () -> transfers.closeOneWay(trLeave, t.owner()));
        assertThat(count("SELECT COUNT(*) FROM transfer_shopify_syncs WHERE transfer_id = ?", trLeave)).isZero();

        Thread.sleep(300);
        verifyNoInteractionsWithWrites();
        assertThat(count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
            "AND trigger_type NOT IN ('receiving_session', 'initial_seed', 'damage_move')", t.id())).isZero();
        assertThat(pieceStatus(removeMode)).isEqualTo("damaged");
        assertThat(pieceStatus(leaveMode)).isEqualTo("damaged");
    }

    // ── o3 ────────────────────────────────────────────────────────────────────

    @Test
    void o3_mainReconcile_noMinusOrPlusOne_afterADamagedOneWayMove() throws Exception {
        T t = tenant("o3");
        String d = damagedByLookup(t, t.shirt());
        UUID tr = create(t, "relocate_out");
        assertThat(scanOut(t, tr, d).success()).isTrue();
        run(t, () -> transfers.closeOneWay(tr, t.owner()));
        awaitSync(tr, "skipped");
        // Shopify after the damage move: on_hand 1, all of it in the damaged bucket — and no write since.
        String item = "gid://shopify/InventoryItem/" + t.shirt();
        when(shopify.fetchMainLevels(any(), any(), any(), anyList())).thenReturn(
            List.of(new ShopifyGateway.MainLevel(item, true, 1, 0, 0, 1)));

        MainReconcileService s = new MainReconcileService(appJdbc, appTxm, shopify, tokenProvider, new StoreRepository(appJdbc, appTxm));
        s.setReportOnly(false); s.setWriteShops("all"); s.setPart1Since("2026-11-01T00:00:00Z"); s.setEnabled(true); s.setShops("");
        s.setConfirmAfterMinutes(0); s.setPart1WindowDays(30); s.setDebounceSeconds(0); s.setQueueBatch(500);
        s.setAmbiguousHoldMinutes(60); s.setPendingStaleMinutes(15);
        UUID run1 = TenantContext.runAs(t.id(), () -> s.runVariants(t.id(), List.of(t.shirt())));
        UUID run2 = TenantContext.runAs(t.id(), () -> s.runVariants(t.id(), List.of(t.shirt())));
        for (UUID run : List.of(run1, run2)) {
            Map<String, Object> diff = jdbc.queryForMap("SELECT status, custody_at_main, away_counted, target, delta, traced_damaged, " +
                "shopify_damaged FROM main_reconcile_diffs WHERE run_id = ? AND variant_id = ?", run, t.shirt());
            assertThat(diff).containsEntry("custody_at_main", 0).containsEntry("away_counted", 0).containsEntry("target", 0)
                .containsEntry("delta", 0)
                // The accepted v1 gap, report-only: Shopify's damaged bucket at Main still holds the unit.
                .containsEntry("status", "damaged_only").containsEntry("shopify_damaged", 1).containsEntry("traced_damaged", 0);
        }
        verify(shopify, never()).pushMainReconcile(any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    // ── o4 ────────────────────────────────────────────────────────────────────

    @Test
    void o4_stockByLocation_neverGoodAtLocation_shownDamaged() throws Exception {
        T t = tenant("o4");
        String d = damagedByLookup(t, t.shirt());
        String g = piece(t, t.shirt());
        UUID tr = create(t, "relocate_out");
        assertThat(scanOut(t, tr, d).success()).isTrue();
        assertThat(scanOut(t, tr, g).success()).isTrue();

        // During the move (both out_on_transfer at the destination): only the good piece is "At location".
        assertThat(atLocation(t, t.away())).isEqualTo(1);
        assertThat(awayRow(t).onHand()).isEqualTo(1);
        assertThat(awayRow(t).damaged()).isEqualTo(1);

        run(t, () -> transfers.closeOneWay(tr, t.owner()));
        assertThat(atLocation(t, t.away())).isEqualTo(1);
        assertThat(awayRow(t).onHand()).isEqualTo(1);
        assertThat(awayRow(t).damaged()).isEqualTo(1);
        assertThat(awayRow(t).available()).isNull();
        // JSON: the damaged key only where there is one.
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(om.writeValueAsString(awayRow(t))).contains("\"damaged\":1");
        InventoryStockController.LocationStock main = TenantContext.runAs(t.id(), () -> stock.breakdown(t.shirt())).locations()
            .stream().filter(r -> r.locationId().equals(t.main().toString())).findFirst().orElseThrow();
        assertThat(om.writeValueAsString(main)).doesNotContain("damaged");
    }

    // ── o5 ────────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void o5_bringBack_stillDamaged_damagedAtMain_noWrite() throws Exception {
        T t = tenant("o5");
        String d = movedDamaged(t, damagedByLookup(t, t.shirt()));
        String atMain = damagedByLookup(t, t.scarf());   // damaged, but never moved one-way

        List<Map<String, Object>> picker = TenantContext.runAs(t.id(), () -> transfers.listReturnablePieces(t.away()));
        assertThat(picker).extracting(m -> m.get("id")).containsExactly(d);
        assertThat(picker.get(0)).containsEntry("damaged", true);

        Mockito.clearInvocations(shopify);
        UUID back = bringBack(t);
        TransferService.ScanOutResult r = TenantContext.runAs(t.id(), () -> transfers.returnScanOut(back, barcode(d), t.owner()));
        assertThat(r.success()).isTrue();
        assertThat(r.sentDamaged()).isTrue();
        assertThat(pieceStatus(d)).isEqualTo("out_on_transfer");
        assertThat(statusAtSend(back, d)).isEqualTo("damaged");
        assertThat(jdbc.queryForObject("SELECT from_status::text FROM piece_events WHERE piece_id = ? AND event_type = 'return_transfer_out'",
            String.class, d)).isEqualTo("damaged");
        TransferService.ScanOutResult refused = TenantContext.runAs(t.id(), () -> transfers.returnScanOut(back, barcode(atMain), t.owner()));
        assertThat(refused.success()).isFalse();
        assertThat(refused.code()).isEqualTo("WRONG_STATUS");

        run(t, () -> transfers.markSent(back, t.owner()));
        run(t, () -> transfers.beginReconcile(back, t.owner()));
        TransferService.ScanBackResult sb = TenantContext.runAs(t.id(), () -> transfers.reconcileScanBack(back, barcode(d), "condemned", t.owner()));
        assertThat(sb.success()).isTrue();
        assertThat(sb.outcome()).isEqualTo("returned_damaged");
        assertThat(pieceStatus(d)).isEqualTo("damaged");
        assertThat(location(d)).isEqualTo(t.main());
        Thread.sleep(300);
        verifyNoInteractionsWithWrites();
        assertThat(count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? " +
            "AND trigger_type NOT IN ('receiving_session', 'initial_seed', 'damage_move')", t.id())).isZero();
    }

    // ── o6 ────────────────────────────────────────────────────────────────────

    @Test
    void o6_bringBack_backGood_damageRestoreMove_neverTransferReturn() throws Exception {
        T t = tenant("o6");
        String d = movedDamaged(t, damagedByLookup(t, t.shirt()));
        UUID back = bringBack(t);
        assertThat(TenantContext.runAs(t.id(), () -> transfers.returnScanOut(back, barcode(d), t.owner())).success()).isTrue();
        run(t, () -> transfers.markSent(back, t.owner()));
        run(t, () -> transfers.beginReconcile(back, t.owner()));
        TransferService.ScanBackResult sb = TenantContext.runAs(t.id(), () -> transfers.reconcileScanBack(back, barcode(d), "good", t.owner()));
        assertThat(sb.outcome()).isEqualTo("returned_good");

        awaitClaim(t, "damage_restore", d + ":" + back, "applied");
        verify(shopify, times(1)).moveDamagedToAvailable(any(), any(), eq("gid://shopify/InventoryItem/" + t.shirt()),
            eq(t.traced()), eq(1), any(), any(), any());
        Thread.sleep(300);
        assertThat(count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? AND trigger_type = 'transfer_return'",
            t.id())).isZero();
        verify(shopify, never()).pushPieceIncrement(any(), any(), any(), any(), anyInt(), any(), any(), any());
        assertThat(pieceStatus(d)).isEqualTo("available");
        assertThat(location(d)).isEqualTo(t.main());
    }

    // ── o7 ────────────────────────────────────────────────────────────────────

    @Test
    void o7_bringBack_backGood_inspectionDamaged_plusOne() throws Exception {
        T t = tenant("o7");
        String d = movedDamaged(t, inspectionDamaged(t, t.scarf()));
        UUID back = bringBack(t);
        assertThat(TenantContext.runAs(t.id(), () -> transfers.returnScanOut(back, barcode(d), t.owner())).success()).isTrue();
        run(t, () -> transfers.markSent(back, t.owner()));
        run(t, () -> transfers.beginReconcile(back, t.owner()));
        run(t, () -> transfers.reconcileScanBack(back, barcode(d), "good", t.owner()));
        awaitClaim(t, "damaged_restore_increment", d + ":" + back, "applied");
        verify(shopify, times(1)).pushPieceIncrement(any(), any(), eq("gid://shopify/InventoryItem/" + t.scarf()),
            eq(t.traced()), eq(1), any(), any(), any());
        verify(shopify, never()).moveDamagedToAvailable(any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    // ── o8 ────────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void o8_lookup_backToGoodRefusedAway_analytics() throws Exception {
        T t = tenant("o8");
        jdbc.update("UPDATE variants SET unit_cost = 100 WHERE id = ?", t.shirt());
        String d = movedDamaged(t, damagedByLookup(t, t.shirt()));
        String other = damagedByLookup(t, t.scarf());

        Map<String, Object> lm = TenantContext.runAs(t.id(), () -> lookup.lookupPiece(barcode(d), false));
        assertThat(lm).containsEntry("status", "damaged").containsEntry("damagedAway", true);
        assertThat(((Map<String, Object>) lm.get("currentLocation"))).containsEntry("name", "Showroom");
        assertThat(((List<Map<String, Object>>) lm.get("timeline")).get(0)).containsEntry("phraseKey", "moved_damaged");
        assertThat(TenantContext.runAs(t.id(), () -> lookup.lookupPiece(barcode(other), false))).doesNotContainKey("damagedAway");

        org.springframework.web.server.ResponseStatusException e = catchThrowableOfType(
            () -> run(t, () -> adjust.restore(d, "repaired", null, t.owner())),
            org.springframework.web.server.ResponseStatusException.class);
        assertThat(e).isNotNull();
        assertThat(e.getStatusCode().value()).isEqualTo(409);
        assertThat(e.getReason()).contains("bring it back");
        assertThat(pieceStatus(d)).isEqualTo("damaged");

        AnalyticsPeriod period = AnalyticsPeriod.resolve("30d", null, null, LocalDate.now());
        StockAnalyticsService.Summary s = TenantContext.runAs(t.id(), () -> analytics.summary(period));
        assertThat(s.damaged().pieces()).isEqualTo(2);
        assertThat(s.damaged().valueAtCost()).isEqualByComparingTo("100");
    }

    // ── o-helpers ───────────────────────────────────────────────────────────

    /** Moves a damaged piece one-way to the away location (closed). */
    private String movedDamaged(T t, String p) throws Exception {
        UUID tr = create(t, "relocate_out");
        assertThat(scanOut(t, tr, p).success()).isTrue();
        run(t, () -> transfers.closeOneWay(tr, t.owner()));
        awaitSync(tr, "skipped");
        assertThat(pieceStatus(p)).isEqualTo("damaged");
        return p;
    }

    private UUID bringBack(T t) {
        return TenantContext.runAs(t.id(), () -> transfers.createTransfer("repair", t.main(), null, "back", t.owner(),
            "relocate_return", t.away()));
    }

    private UUID location(String p) {
        return jdbc.queryForObject("SELECT current_location_id FROM pieces WHERE id = ?", UUID.class, p);
    }

    private long atLocation(T t, UUID location) {
        InventoryStockController.StockPage page = TenantContext.runAs(t.id(),
            () -> stock.stock(null, location, false, null, null, 20));
        return page.items().stream().flatMap(p -> p.variants().stream())
            .filter(v -> v.id().equals(t.shirt().toString())).findFirst().map(InventoryStockController.StockVariant::onHand).orElse(0L);
    }

    private InventoryStockController.LocationStock awayRow(T t) {
        return TenantContext.runAs(t.id(), () -> stock.breakdown(t.shirt())).locations().stream()
            .filter(r -> r.locationId().equals(t.away().toString())).findFirst().orElseThrow();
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

    private static String barcode(String piece) { return "TO-" + piece; }

    /** Received at the main warehouse through a receipt whose receiving claim applied (Shopify counted it). */
    private String piece(T t, UUID variant) {
        String id = String.format("01TRANSFERONEWAY%010d", seq.incrementAndGet());
        UUID receipt = UUID.randomUUID();
        jdbc.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.id(), t.owner(), t.main());
        jdbc.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, payload, status) VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, '{}'::jsonb, 'applied')",
            t.id(), UUID.randomUUID(), variant, t.main(), receipt.toString());
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, receipt_id) " +
            "VALUES (?, ?, ?, ?, ?, 'available'::piece_status, ?, ?)", id, t.id(), variant, barcode(id), "O" + (1000000 + seq.get()),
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
