package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.InventoryLedger;
import com.traceability.inventory.PieceStatus;
import com.traceability.inventory.TransitionContext;
import com.traceability.inventory.UlidGenerator;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.lambdas.JobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Stock take — pieces received / moved while the count is open (ClickUp 123ru7v2cc0, D1–D4, StockTakeDrift). The app
 * runs as app_user (RLS on); every stock-take call is real HTTP + JWT. The Shopify gateway is a mock that counts
 * pushStockTakeWriteOff; the finalize push job is captured at enqueue and run by the test.
 *
 *   r1   received during the count (real Receiving) → scan → match, counted (receivedDuringCount)
 *   r1b  a return scanned in Scan returns with NO location during the count → received during the count
 *   r1c  a Lookup Not sold during the count → received during the count
 *   r2   an earlier out_of_scope scan of a received piece reclassifies as counted on read, no rescan
 *   r3   received, never scanned → finalize: not written off, no Shopify call, listed in the moved / received section
 *   w1   the receiving session carries activeStockTake while a take is open there (absent otherwise)
 *   i1   another tenant's receipt never joins the take (positive control: a same-tenant receipt does)
 *   s1   variant_subset: a received piece of a variant outside the scope stays out_of_scope
 *   l1–l5, l7  round trips back to the status at open (unpick, unhold, Not sold, unsend, unpack, Back to good)
 *        → never written off, no Shopify call, in the section
 *   l6   pin: a piece that left and is still away is drift-skipped (unchanged behaviour)
 *   l8   the stock take's own Apply damaged never makes a piece "changed since open"
 *   c1   control: an untouched unscanned piece is written off and pushed exactly once
 *   r4   (123ru7v3w65) a bring-back (relocate_return) piece scanned mid-count → out_of_scope ON_TRANSFER_INBOUND naming the
 *        transfer; the transfer is received (mark sent → begin reconcile → scan back) → the re-scan is a match
 *   r5   (123ru7v3w65) a piece on a PREPARING send-out → ON_TRANSFER_OUTBOUND; the open response warns about it
 *   x1   (123ru7v3w65, app_user) the reason lookup and openTransfers (preview + session detail) never show another
 *        tenant's transfer; positive control: the tenant's own is shown
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StockTakeMovedDuringCountTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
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
        r.add("traced.catalog-backfill.enabled", () -> "false");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService       jwt;
    @Autowired InventoryLedger  ledger;
    @Autowired PlatformTransactionManager txm;
    @MockBean  ShopifyGateway   shopify;
    @MockBean  BostaGateway     bosta;
    @MockBean  JobScheduler     jobScheduler;
    @MockBean  ShopifyTokenProvider tokens;

    JdbcTemplate owner;   // postgres — fixtures and assertions only
    final List<JobLambda> enqueued = new ArrayList<>();

    record Tenant(UUID id, UUID location, UUID owner, UUID variant, UUID otherVariant, UUID store) {}

    @BeforeAll
    void setUp() {
        owner = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void stubs() {
        reset(shopify, tokens, jobScheduler);
        enqueued.clear();
        when(tokens.getValidToken(any())).thenReturn("tok");
        when(shopify.resolveInventoryItemId(anyString(), anyString(), anyString()))
            .thenAnswer(inv -> "gid://shopify/InventoryItem/" + inv.getArgument(2));
        when(jobScheduler.enqueue(any(JobLambda.class))).thenAnswer(inv -> { enqueued.add(inv.getArgument(0)); return null; });
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── r1 ───────────────────────────────────────────────────────────────────

    @Test
    void r1_receivedDuringCount_scan_isAMatch_andCounted() {
        Tenant t = tenant("r1");
        String seed = piece(t, "available");
        UUID session = open(t, false);
        scan(t, session, seed, "good");

        String received = receive(t, t.variant()).get(0);
        Map<String, Object> s = scan(t, session, received, "good");
        assertThat(s).as("r1: received during the count is expected").containsEntry("classification", "match");

        Map<String, Object> row = bucketRow(reconciliation(t, session), "on_shelf_counted", received);
        assertThat(row).as("r1: counted where it is now").isNotNull().containsEntry("receivedDuringCount", true);
        assertThat(bucketIds(reconciliation(t, session), "unexpected_finds")).doesNotContain(received);
    }

    // ── r1b ──────────────────────────────────────────────────────────────────

    @Test
    void r1b_returnScannedWithNoLocation_duringCount_isReceivedDuringCount() {
        Tenant t = tenant("r1b");
        String seed = piece(t, "available");
        String returning = returningPiece(t);   // return_in_transit, no current location
        UUID session = open(t, false);
        scan(t, session, seed, "good");

        String rs = (String) call(t, HttpMethod.POST, "/api/v1/returns/sessions", Map.of()).get("sessionId");
        Map<String, Object> body = new HashMap<>();
        body.put("scan", "PC-" + returning);
        body.put("locationId", null);
        call(t, HttpMethod.POST, "/api/v1/returns/sessions/" + rs + "/scan", body);
        assertThat(status(returning)).isEqualTo("return_pending_inspection");

        assertThat(movedIds(reconciliation(t, session), "received"))
            .as("r1b: the returned piece landed at the main warehouse during the count").containsExactly(returning);
    }

    // ── r1c ──────────────────────────────────────────────────────────────────

    @Test
    void r1c_notSoldDuringCount_isReceivedDuringCount() {
        Tenant t = tenant("r1c");
        String seed = piece(t, "available");
        String sold = piece(t, "available");
        post(t, "/api/v1/pieces/" + sold + "/sold", Map.of());
        UUID session = open(t, false);
        scan(t, session, seed, "good");

        post(t, "/api/v1/pieces/" + sold + "/not-sold", Map.of());
        assertThat(movedIds(reconciliation(t, session), "received")).as("r1c").containsExactly(sold);
        assertThat(scan(t, session, sold, "good")).as("r1c: scanned → counted").containsEntry("classification", "match");
    }

    // ── r2 ───────────────────────────────────────────────────────────────────

    @Test
    void r2_earlierOutOfScopeScan_reclassifiesOnRead_noRescan() {
        Tenant t = tenant("r2");
        String seed = piece(t, "available");
        UUID session = open(t, false);
        scan(t, session, seed, "good");
        String received = receive(t, t.variant()).get(0);
        // The row an out_of_scope scan wrote before the fix (stock_take_scans holds no classification).
        owner.update("INSERT INTO stock_take_scans (id, tenant_id, session_id, piece_id, scanned_condition, source, actor_user_id, scan_device) " +
            "VALUES (gen_random_uuid(), ?, ?, ?, 'good', 'scan', ?, 'hardware')", t.id(), session, received, t.owner());

        Map<String, Object> rec = reconciliation(t, session);
        assertThat(bucketIds(rec, "unexpected_finds")).as("r2: no longer an unexpected find").doesNotContain(received);
        assertThat(bucketRow(rec, "on_shelf_counted", received)).as("r2: counted, no rescan").isNotNull();
    }

    // ── r3 ───────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void r3_receivedNeverScanned_finalize_notWrittenOff_noShopifyCall_inSection() {
        Tenant t = tenant("r3");
        String seed = piece(t, "available");
        UUID session = open(t, false);
        scan(t, session, seed, "good");
        String received = receive(t, t.variant()).get(0);
        attest(t, session);

        Map<String, Object> rec = reconciliation(t, session);
        assertThat(movedIds(rec, "received")).as("r3: in the moved / received section").containsExactly(received);
        Map<String, Object> plan = (Map<String, Object>) rec.get("finalizePlan");
        assertThat(plan).containsEntry("writeOffs", 0).containsEntry("movedOrReceivedDuringCount", 1);

        finalizeSession(t, session, null);
        assertThat(status(received)).isEqualTo("available");
        assertNoWriteOffAndNoPush(session);
    }

    // ── w1 ───────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void w1_receivingSession_carriesActiveStockTake_whileOneIsOpen() {
        Tenant t = tenant("w1");
        UUID before = receivingSession(t);
        assertThat(call(t, HttpMethod.GET, "/api/v1/receiving/sessions/" + before, null))
            .as("w1 control: no take open").doesNotContainKey("activeStockTake");

        piece(t, "available");
        UUID take = open(t, false);
        Map<String, Object> active = (Map<String, Object>) call(t, HttpMethod.GET, "/api/v1/receiving/sessions/" + before, null)
            .get("activeStockTake");
        assertThat(active).as("w1").isNotNull()
            .containsEntry("sessionId", take.toString()).containsEntry("locationName", "Main Warehouse");
    }

    // ── i1 ───────────────────────────────────────────────────────────────────

    @Test
    void i1_anotherTenantsReceipt_neverJoinsTheTake_sameTenantDoes() {
        Tenant a = tenant("i1a"), b = tenant("i1b");
        String seed = piece(a, "available");
        UUID session = open(a, false);
        scan(a, session, seed, "good");

        String theirs = receive(b, b.variant()).get(0);
        String ours = receive(a, a.variant()).get(0);

        Map<String, Object> rec = reconciliation(a, session);
        assertThat(movedIds(rec, "received")).as("i1 positive control: our receipt joins").containsExactly(ours);
        assertThat(scan(a, session, theirs, "good")).as("i1: another tenant's piece is unknown here")
            .containsEntry("classification", "unknown");
        assertThat(reconciliationOf(b, session).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── s1 ───────────────────────────────────────────────────────────────────

    @Test
    void s1_variantSubset_receivedOutOfScopeVariant_staysOutOfScope() {
        Tenant t = tenant("s1");
        String seed = piece(t, "available");
        UUID session = open(t, true);   // scope: t.variant() only
        scan(t, session, seed, "good");

        String inScope = receive(t, t.variant()).get(0);
        String outOfScope = receive(t, t.otherVariant()).get(0);
        assertThat(scan(t, session, outOfScope, "good")).as("s1").containsEntry("classification", "out_of_scope");
        assertThat(scan(t, session, inScope, "good")).as("s1 control").containsEntry("classification", "match");
    }

    // ── l1–l5, l7: round trips ───────────────────────────────────────────────

    @Test void l1_unpick()      { roundTrip("l1", p -> { move(p, PieceStatus.AVAILABLE, PieceStatus.RESERVED, "scan", null);
                                                           move(p, PieceStatus.RESERVED, PieceStatus.AVAILABLE, "unscan", null); }, null); }

    @Test void l2_unhold()      { roundTrip("l2", null, (t, p) -> {
                                      post(t, "/api/v1/pieces/" + p + "/hold", Map.of("reason", "quality_check"));
                                      post(t, "/api/v1/pieces/" + p + "/unhold", Map.of()); }); }

    @Test void l3_notSold()     { roundTrip("l3", null, (t, p) -> {
                                      post(t, "/api/v1/pieces/" + p + "/sold", Map.of());
                                      post(t, "/api/v1/pieces/" + p + "/not-sold", Map.of()); }); }

    @Test void l4_unsend()      { roundTrip("l4", p -> { move(p, PieceStatus.AVAILABLE, PieceStatus.OUT_ON_TRANSFER, "transferred_out", null);
                                                           move(p, PieceStatus.OUT_ON_TRANSFER, PieceStatus.AVAILABLE, "removed_from_transfer", "MAIN"); }, null); }

    @Test void l5_returnUnpack(){ roundTrip("l5", p -> { move(p, PieceStatus.AVAILABLE, PieceStatus.RESERVED, "scan", null);
                                                           move(p, PieceStatus.RESERVED, PieceStatus.PACKED, "pack", null);
                                                           move(p, PieceStatus.PACKED, PieceStatus.AVAILABLE, "unpacked", null); }, null); }

    @Test void l7_backToGood()  { roundTrip("l7", null, (t, p) -> {
                                      post(t, "/api/v1/pieces/" + p + "/adjust", Map.of("toStatus", "damaged", "reason", "damaged_in_storage"));
                                      post(t, "/api/v1/pieces/" + p + "/restore", Map.of("reason", "repaired")); }); }

    // ── l6 pin ───────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void l6_leftAndStillAway_isDriftSkipped_notWrittenOff() {
        Tenant t = tenant("l6");
        String seed = piece(t, "available"), away = piece(t, "available");
        UUID session = open(t, false);
        scan(t, session, seed, "good");
        current = t;
        move(away, PieceStatus.AVAILABLE, PieceStatus.RESERVED, "scan", null);
        attest(t, session);

        Map<String, Object> plan = (Map<String, Object>) reconciliation(t, session).get("finalizePlan");
        assertThat(plan).containsEntry("writeOffs", 0).containsEntry("driftSkipped", 1);
        finalizeSession(t, session, null);
        assertThat(status(away)).isEqualTo("reserved");
        assertNoWriteOffAndNoPush(session);
    }

    // ── l8 ───────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void l8_theStockTakesOwnApplyDamaged_isNotAMove() {
        Tenant t = tenant("l8");
        String seed = piece(t, "available"), p = piece(t, "available");
        UUID session = open(t, false);
        scan(t, session, seed, "good");
        assertThat(scan(t, session, p, "damaged")).containsEntry("classification", "condition_mismatch");
        ResponseEntity<List> r = rest.exchange(url("/api/v1/stock-takes/sessions/" + session + "/resolve"), HttpMethod.POST,
            new HttpEntity<>(List.of(Map.of("pieceId", p, "action", "mark_damaged")), headers(t)), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(owner.queryForObject("SELECT metadata->>'session_id' FROM piece_events WHERE piece_id = ? " +
            "AND to_status = 'damaged' ORDER BY created_at DESC, id DESC LIMIT 1", String.class, p))
            .as("l8: the stock take's own event carries its session").isEqualTo(session.toString());
        // Undo the scan: the piece is unscanned again, and the only change since open is the stock take's own.
        assertThat(rest.exchange(url("/api/v1/stock-takes/sessions/" + session + "/scan/" + p), HttpMethod.DELETE,
            new HttpEntity<>(headers(t)), Void.class).getStatusCode().is2xxSuccessful()).isTrue();

        Map<String, Object> rec = reconciliation(t, session);
        assertThat(movedIds(rec, "moved")).as("l8").doesNotContain(p);
        assertThat((Map<String, Object>) rec.get("finalizePlan")).containsEntry("movedOrReceivedDuringCount", 0);
    }

    // ── c1 control ───────────────────────────────────────────────────────────

    @Test
    void c1_untouchedUnscannedPiece_isWrittenOff_andPushedOnce() {
        Tenant t = tenant("c1");
        String seed = piece(t, "available"), missing = piece(t, "available");
        UUID session = open(t, false);
        scan(t, session, seed, "good");
        attest(t, session);

        finalizeSession(t, session, 1);   // 1 of 2 written off → the typed confirmation
        assertThat(status(missing)).isEqualTo("lost");
        runEnqueued();
        verify(shopify, times(1)).pushStockTakeWriteOff(any(), any(), any(), any(), any(), any());
        assertThat(owner.queryForObject("SELECT status FROM stock_take_shopify_syncs WHERE session_id = ?", String.class, session))
            .isEqualTo("pushed");
    }

    // ── round-trip driver ────────────────────────────────────────────────────

    private Tenant current;

    @SuppressWarnings("unchecked")
    private void roundTrip(String tag, java.util.function.Consumer<String> viaLedger,
                           java.util.function.BiConsumer<Tenant, String> viaHttp) {
        Tenant t = tenant(tag);
        current = t;
        String seed = piece(t, "available"), p = piece(t, "available");
        UUID session = open(t, false);
        scan(t, session, seed, "good");

        if (viaLedger != null) viaLedger.accept(p);
        if (viaHttp != null) viaHttp.accept(t, p);
        assertThat(status(p)).as(tag + ": back in its status at open").isEqualTo("available");
        attest(t, session);

        Map<String, Object> rec = reconciliation(t, session);
        Map<String, Object> plan = (Map<String, Object>) rec.get("finalizePlan");
        // First: finalize would NOT write it off (before 123ru7v2cc0 it did — writeOffs 1).
        assertThat(plan.get("writeOffs")).as(tag + ": not a write-off").isEqualTo(0);
        assertThat(plan).as(tag).containsEntry("movedOrReceivedDuringCount", 1);
        assertThat(movedIds(rec, "moved")).as(tag + ": in the section").containsExactly(p);
        assertThat(bucketIds(rec, "on_shelf_uncounted")).as(tag + ": not 'uncounted'").doesNotContain(p);

        finalizeSession(t, session, null);
        assertThat(status(p)).as(tag + ": not written off").isEqualTo("available");
        assertNoWriteOffAndNoPush(session);
    }

    private void assertNoWriteOffAndNoPush(UUID session) {
        assertThat(owner.queryForObject("SELECT count(*) FROM piece_events WHERE metadata->>'session_id' = ? " +
            "AND metadata->>'reason' = 'stock_take_missing'", Integer.class, session.toString())).isZero();
        assertThat(owner.queryForObject("SELECT status FROM stock_take_shopify_syncs WHERE session_id = ?", String.class, session))
            .isEqualTo("nothing_to_push");
        runEnqueued();
        verify(shopify, never()).pushStockTakeWriteOff(any(), any(), any(), any(), any(), any());
    }

    /** Runs every job enqueued so far (the finalize push among them); other jobs' failures don't matter here. */
    private void runEnqueued() {
        for (JobLambda job : List.copyOf(enqueued)) {
            try { job.run(); } catch (Exception ignored) { }
        }
    }

    /** A ledger move as the tenant, on app_user, in its own transaction ("MAIN" = the main warehouse on the event). */
    private void move(String piece, PieceStatus from, PieceStatus to, String eventType, String location) {
        Tenant t = current;
        TenantContext.runAs(t.id(), () -> new TransactionTemplate(txm).executeWithoutResult(st ->
            ledger.transition(piece, from, to, eventType, t.owner(),
                new TransitionContext(null, null, "MAIN".equals(location) ? t.location() : null, null, null))));
    }

    // ── r4 / r5 / x1 (123ru7v3w65: out-of-scope reasons, open transfers) ─────

    @Test
    @SuppressWarnings("unchecked")
    void r4_bringBackReceivedMidCount_firstScanNamesTheTransfer_reScanIsAMatch() {
        Tenant t = tenant("r4");
        UUID lokaminia = location(t, "Lokaminia");
        String code = "P002243";
        String p = tagged(t, code);
        String out = createTransfer(t, "relocate_out", lokaminia, null);
        scanOut(t, out, code, "scan-out");
        post(t, "/api/v1/transfers/" + out + "/close-one-way", Map.of());
        String ret = createTransfer(t, "relocate_return", t.location(), lokaminia);
        scanOut(t, ret, code, "return-scan-out");
        assertThat(status(p)).isEqualTo("out_on_transfer");

        UUID session = open(t, true);
        Map<String, Object> first = scanCode(t, session, code, "good");
        assertThat(first).containsEntry("classification", "out_of_scope")
            .containsEntry("reason", "ON_TRANSFER_INBOUND");
        Map<String, Object> transfer = (Map<String, Object>) first.get("transfer");
        assertThat(transfer).containsEntry("id", ret).containsEntry("mode", "relocate_return")
            .containsEntry("status", "preparing").containsEntry("from", "Lokaminia")
            .containsEntry("to", "Main Warehouse").containsEntry("canReceivePiece", false);
        List<Map<String, Object>> warn = (List<Map<String, Object>>) call(t, HttpMethod.GET,
            "/api/v1/stock-takes/sessions/" + session, null).get("openTransfers");
        assertThat(warn).singleElement().satisfies(w -> assertThat(w).containsEntry("id", ret)
            .containsEntry("direction", "inbound").containsEntry("pieceCount", 1));

        post(t, "/api/v1/transfers/" + ret + "/mark-sent", Map.of());
        post(t, "/api/v1/transfers/" + ret + "/begin-reconcile", Map.of());
        Map<String, Object> reconciling = scanCode(t, session, code, "good");
        assertThat(reconciling).containsEntry("reason", "ON_TRANSFER_INBOUND");
        assertThat((Map<String, Object>) reconciling.get("transfer")).containsEntry("canReceivePiece", true);
        Map<String, Object> back = call(t, HttpMethod.POST, "/api/v1/transfers/" + ret + "/scan-back",
            Map.of("barcode", code, "condition", "good"));
        assertThat(back).containsEntry("success", true);

        Map<String, Object> again = scanCode(t, session, code, "good");
        assertThat(again).as("r4: received during the count → counted on re-scan")
            .containsEntry("classification", "match").containsEntry("alreadyScanned", true)
            .doesNotContainKeys("reason", "transfer");
        assertThat(call(t, HttpMethod.GET, "/api/v1/stock-takes/sessions/" + session, null))
            .as("r4: nothing left on the way in").doesNotContainKey("openTransfers");
    }

    @Test
    @SuppressWarnings("unchecked")
    void r5_preparingSendOut_onTransferOutbound_andTheOpenResponseWarns() {
        Tenant t = tenant("r5");
        UUID showroom = location(t, "Showroom");
        String code = "P002238";
        tagged(t, code);
        String rt = createTransfer(t, "round_trip", showroom, null);
        scanOut(t, rt, code, "scan-out");

        Map<String, Object> body = new HashMap<>();
        body.put("locationId", t.location().toString());
        body.put("scopeType", "variant_subset");
        body.put("variantIds", List.of(t.variant().toString()));
        Map<String, Object> opened = call(t, HttpMethod.POST, "/api/v1/stock-takes/sessions", body);
        assertThat(opened).as("r5: opening is never blocked").containsKey("sessionId");
        assertThat((List<Map<String, Object>>) opened.get("openTransfers")).singleElement()
            .satisfies(w -> assertThat(w).containsEntry("id", rt).containsEntry("direction", "outbound")
                .containsEntry("status", "preparing").containsEntry("from", "Main Warehouse")
                .containsEntry("to", "Showroom").containsEntry("pieceCount", 1));

        UUID session = UUID.fromString((String) opened.get("sessionId"));
        Map<String, Object> s = scanCode(t, session, code, "good");
        assertThat(s).containsEntry("classification", "out_of_scope").containsEntry("reason", "ON_TRANSFER_OUTBOUND");
        assertThat((Map<String, Object>) s.get("transfer")).containsEntry("id", rt).containsEntry("mode", "round_trip")
            .containsEntry("from", "Main Warehouse").containsEntry("to", "Showroom");
    }

    @Test
    @SuppressWarnings("unchecked")
    void x1_appUser_reasonAndOpenTransfers_neverShowAnotherTenantsTransfer() {
        Tenant a = tenant("x1a");
        Tenant b = tenant("x1b");
        String aTransfer = inboundTransfer(a, "P003101");
        String bTransfer = inboundTransfer(b, "P003101");   // the same printed code in another tenant

        current = a;
        List<Map<String, Object>> preview = (List<Map<String, Object>>) call(a, HttpMethod.GET,
            "/api/v1/stock-takes/open-transfers", null).get("openTransfers");
        assertThat(preview).extracting(w -> w.get("id")).as("x1: own transfer shown, never B's")
            .containsExactly(aTransfer);
        List<Map<String, Object>> scoped = (List<Map<String, Object>>) call(a, HttpMethod.GET,
            "/api/v1/stock-takes/open-transfers?variantIds=" + a.variant(), null).get("openTransfers");
        assertThat(scoped).extracting(w -> w.get("id")).containsExactly(aTransfer);
        List<Map<String, Object>> otherScope = (List<Map<String, Object>>) call(a, HttpMethod.GET,
            "/api/v1/stock-takes/open-transfers?variantIds=" + a.otherVariant(), null).get("openTransfers");
        assertThat(otherScope).as("x1: a variant with nothing on the way → nothing").isEmpty();

        UUID session = open(a, true);
        assertThat((List<Map<String, Object>>) call(a, HttpMethod.GET, "/api/v1/stock-takes/sessions/" + session, null)
            .get("openTransfers")).extracting(w -> w.get("id")).containsExactly(aTransfer);
        Map<String, Object> s = scanCode(a, session, "P003101", "good");
        assertThat(s).containsEntry("reason", "ON_TRANSFER_INBOUND");
        assertThat((Map<String, Object>) s.get("transfer")).containsEntry("id", aTransfer).containsEntry("from", "Lokaminia");

        current = b;
        List<Map<String, Object>> previewB = (List<Map<String, Object>>) call(b, HttpMethod.GET,
            "/api/v1/stock-takes/open-transfers", null).get("openTransfers");
        assertThat(previewB).extracting(w -> w.get("id")).containsExactly(bTransfer);
    }

    /** A tagged piece of the tenant's variant at the main warehouse, available, with a printed code like P002243. */
    private String tagged(Tenant t, String code) {
        String id = UlidGenerator.generate();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                     "VALUES (?, ?, ?, ?, ?, 'available', ?)", id, t.id(), t.variant(), "PC-" + id, code, t.location());
        return id;
    }

    private UUID location(Tenant t, String name) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
                     "VALUES (?, ?, ?, 'showroom', false, false)", id, t.id(), name);
        return id;
    }

    private String createTransfer(Tenant t, String mode, UUID destination, UUID source) {
        Map<String, Object> body = new HashMap<>();
        body.put("transferType", "other");
        body.put("destinationLocationId", destination.toString());
        body.put("transferMode", mode);
        if (source != null) body.put("sourceLocationId", source.toString());
        return (String) call(t, HttpMethod.POST, "/api/v1/transfers", body).get("id");
    }

    private void scanOut(Tenant t, String transfer, String code, String path) {
        Map<String, Object> r = call(t, HttpMethod.POST, "/api/v1/transfers/" + transfer + "/" + path, Map.of("barcode", code));
        assertThat(r).as(path + " " + code + " → " + r).containsEntry("success", true);
    }

    /** Moved one-way to Lokaminia, then put on a bring-back to the main warehouse (still preparing). */
    private String inboundTransfer(Tenant t, String code) {
        current = t;
        UUID lokaminia = location(t, "Lokaminia");
        tagged(t, code);
        String out = createTransfer(t, "relocate_out", lokaminia, null);
        scanOut(t, out, code, "scan-out");
        post(t, "/api/v1/transfers/" + out + "/close-one-way", Map.of());
        String ret = createTransfer(t, "relocate_return", t.location(), lokaminia);
        scanOut(t, ret, code, "return-scan-out");
        return ret;
    }

    private Map<String, Object> scanCode(Tenant t, UUID session, String code, String condition) {
        return call(t, HttpMethod.POST, "/api/v1/stock-takes/sessions/" + session + "/scan",
            Map.of("barcode", code, "condition", condition));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private List<String> receive(Tenant t, UUID variant) {
        UUID rs = receivingSession(t);
        call(t, HttpMethod.POST, "/api/v1/receiving/sessions/" + rs + "/lines", Map.of("variantId", variant.toString(), "quantity", 1));
        call(t, HttpMethod.POST, "/api/v1/receiving/sessions/" + rs + "/finalize", Map.of());
        return owner.queryForList("SELECT id FROM pieces WHERE receipt_id = ? ORDER BY id", String.class, rs);
    }

    private UUID receivingSession(Tenant t) {
        return UUID.fromString((String) call(t, HttpMethod.POST, "/api/v1/receiving/sessions",
            Map.of("locationId", t.location().toString(), "reference", "R-" + UUID.randomUUID())).get("sessionId"));
    }

    /** A piece coming back (RTO, return_in_transit) on its own order, packed allocation, no current location. */
    private String returningPiece(Tenant t) {
        UUID order = owner.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, customer_name, customer_phone, payment_method, placed_at) " +
            "VALUES (?, ?, ?, ?, 'returning'::order_status, 'Buyer', '01000000001', 'cod', now()) RETURNING id",
            UUID.class, t.id(), t.store(), "EXT-" + UUID.randomUUID(), "#" + (10000 + new java.util.Random().nextInt(89999)));
        owner.update("INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state) VALUES (?, ?, ?, ?, 'returning'::shipment_internal_state)",
            UUID.randomUUID(), t.id(), order, String.valueOf(9_000_000_000L + new java.util.Random().nextInt(999_999_999)));
        String id = UlidGenerator.generate();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, last_event_at) " +
            "VALUES (?, ?, ?, ?, 'M' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'return_in_transit', ?, now())",
            id, t.id(), t.variant(), "PC-" + id, id, order);
        UUID item = UUID.randomUUID();
        owner.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)", item, t.id(), order, t.variant());
        owner.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", t.id(), item, id);
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<Object> movedIds(Map<String, Object> rec, String why) {
        List<Map<String, Object>> rows = (List<Map<String, Object>>) rec.getOrDefault("movedOrReceivedDuringCount", List.of());
        return rows.stream().filter(r -> why.equals(r.get("why"))).map(r -> r.get("pieceId")).toList();
    }

    @SuppressWarnings("unchecked")
    private List<Object> bucketIds(Map<String, Object> rec, String bucket) {
        return ((Map<String, List<Map<String, Object>>>) rec.get("buckets")).get(bucket).stream().map(r -> r.get("pieceId")).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> bucketRow(Map<String, Object> rec, String bucket, String piece) {
        return ((Map<String, List<Map<String, Object>>>) rec.get("buckets")).get(bucket).stream()
            .filter(r -> piece.equals(r.get("pieceId"))).findFirst().orElse(null);
    }

    private ResponseEntity<Map> reconciliationOf(Tenant t, UUID session) {
        return rest.exchange(url("/api/v1/stock-takes/sessions/" + session + "/reconciliation"),
            HttpMethod.GET, new HttpEntity<>(headers(t)), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> reconciliation(Tenant t, UUID session) {
        ResponseEntity<Map> r = reconciliationOf(t, session);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> scan(Tenant t, UUID session, String piece, String condition) {
        return call(t, HttpMethod.POST, "/api/v1/stock-takes/sessions/" + session + "/scan",
            Map.of("barcode", owner.queryForObject("SELECT barcode FROM pieces WHERE id = ?", String.class, piece),
                   "condition", condition));
    }

    private void attest(Tenant t, UUID session) {
        call(t, HttpMethod.POST, "/api/v1/stock-takes/sessions/" + session + "/attest-complete", Map.of());
    }

    private void finalizeSession(Tenant t, UUID session, Integer confirm) {
        Map<String, Object> body = new HashMap<>();
        if (confirm != null) body.put("confirmWriteOffs", confirm);
        call(t, HttpMethod.POST, "/api/v1/stock-takes/sessions/" + session + "/finalize", body);
    }

    private UUID open(Tenant t, boolean subset) {
        Map<String, Object> body = new HashMap<>();
        body.put("locationId", t.location().toString());
        if (subset) { body.put("scopeType", "variant_subset"); body.put("variantIds", List.of(t.variant().toString())); }
        else body.put("scopeType", "all");
        return UUID.fromString((String) call(t, HttpMethod.POST, "/api/v1/stock-takes/sessions", body).get("sessionId"));
    }

    private void post(Tenant t, String path, Map<String, Object> body) {
        ResponseEntity<String> r = rest.exchange(url(path), HttpMethod.POST, new HttpEntity<>(body, headers(t)), String.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as(path + " → " + r.getBody()).isTrue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(Tenant t, HttpMethod method, String path, Object body) {
        ResponseEntity<Map> r = rest.exchange(url(path), method, new HttpEntity<>(body, headers(t)), Map.class);
        assertThat(r.getStatusCode().is2xxSuccessful()).as(path + " → " + r.getBody()).isTrue();
        return r.getBody() == null ? Map.of() : r.getBody();
    }

    private String status(String piece) {
        return owner.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, piece);
    }

    private String piece(Tenant t, String status) {
        String id = UlidGenerator.generate();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                     "VALUES (?, ?, ?, ?, 'K' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), ?::piece_status, ?)",
            id, t.id(), t.variant(), "PC-" + id, id, status, t.location());
        return id;
    }

    private Tenant tenant(String tag) {
        UUID id = UUID.randomUUID(), loc = UUID.randomUUID(), store = UUID.randomUUID();
        UUID product = UUID.randomUUID(), variant = UUID.randomUUID(), other = UUID.randomUUID(), user = UUID.randomUUID();
        owner.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Moved " + tag);
        owner.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
                     "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", loc, id, "gid://shopify/Location/" + loc);
        owner.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) " +
                     "VALUES (?, ?, ?, ?, 'h', 'owner'::user_role, true)", user, id, "Owner " + tag, tag + "-" + user + "@test.local");
        owner.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes, last_sync_at) " +
                     "VALUES (?, ?, 'shopify', ?, 'connected', 'idle', 'read_products,write_inventory', now())",
            store, id, "moved-" + store + ".myshopify.com");
        owner.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Moved Product', 'active')",
            product, id, store, "gid://shopify/Product/" + product);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'Blue / M', ?)",
            variant, id, product, "gid://shopify/ProductVariant/" + variant, "MV-" + tag);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'Red / L', ?)",
            other, id, product, "gid://shopify/ProductVariant/" + other, "MV2-" + tag);
        return new Tenant(id, loc, user, variant, other, store);
    }

    private HttpHeaders headers(Tenant t) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(jwt.issueAccessToken(t.owner(), t.id(), "owner"));
        return h;
    }

    private String url(String path) { return "http://localhost:" + port + path; }
}
