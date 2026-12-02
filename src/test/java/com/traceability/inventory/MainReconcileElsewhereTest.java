package com.traceability.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.junit.jupiter.api.*;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Main reconcile — fulfilled_elsewhere_unshipped (E, 2026-12-02): units Shopify fulfilled at an OPTED-IN non-Main
 * location (traced.main-reconcile.elsewhere-locations) that Traced still holds or hasn't picked are taken off Main at
 * fulfillment; Part 1 skips those lines (covered_by_target). Every run goes through the real service on an app_user
 * connection (RLS); fixtures are written as postgres; Shopify is a mock whose Main levels the test sets (writes move
 * them). After every test: reads and the two named writes only, every write at the tenant's Traced Main location.
 *
 *   e1   lifecycle, write store: fulfilled elsewhere → picked → packed → awaiting_pickup → with_courier → delivered —
 *        Main drops ONCE (−1 at fulfillment), never bounces; Part 1 makes no claim (covered_by_target)
 *   e2   gate pins: a picked (allocated), a packed and an awaiting_pickup line stay counted (allocated pieces are
 *        never subtracted from E)
 *   e3   a partly allocated line is counted once; a line fulfilled half at Main, half elsewhere is never counted twice
 *   e4   cutoff: a fulfillment before the location's since is not in E and Part 1 claims it as before; at/after since
 *        → covered_by_target, no claim row
 *   e5   not opted in: another location of an opted store, and a store with no entry, are unchanged (E 0, Part 1 as
 *        before, no summary keys); the Main location listed by mistake is never E
 *   e6   a cancelled waybill and a waybill deleted in Bosta that never moved still count; a cancelled fulfillment at an
 *        opted location inside the window skips the variant (fulfillment_cancelled)
 *   e7   u5 (the waybill moved without a Traced pick) and the partly shipped order are not subtracted — counted in the
 *        run summary (elsewhere_shipped_untraced / elsewhere_partly_shipped)
 *   e8   floor at 0; a refund restock at the fulfilling location or at Main, a cancelled order and an exchange line
 *        item are never in E
 *   e9   configuration: valid entries parse; a malformed entry, an instant without an offset or a duplicate stops
 *   x1   cross-tenant as app_user, with a same-tenant positive control
 *   g1   EVALUATE_ELSEWHERE_SQL with hash / merge joins, materialize and memoize OFF never re-scans the tenant's orders
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MainReconcileElsewhereTest {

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
    /** The opted-in elsewhere location (the merchant's shop location the Bosta app fulfills from). */
    static final String X = "424242";
    /** Another non-Main location, never opted in. */
    static final String Y = "434343";
    static final String SINCE = "2026-11-10T00:00+02:00";
    static final String BEFORE = "2026-11-05T08:00:00Z";
    static final String AFTER = "2026-11-12T08:00:00Z";
    static final Set<String> ALLOWED = Set.of("fetchMainLevels", "fetchMainLevelsPage", "resolveInventoryItemIds",
        "pushMainReconcile", "pushPart1MainDecrement");

    @Autowired JdbcTemplate jdbc;               // postgres — fixtures only
    @Autowired ObjectMapper mapper;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;

    JdbcTemplate appJdbc;
    DataSourceTransactionManager appTxm;

    final Map<String, ShopifyGateway.MainLevel> shopifyMain = new HashMap<>();
    final AtomicInteger seq = new AtomicInteger();

    record T(UUID tenant, UUID store, UUID main, String mainGid, UUID user, String shop) {
        String mainNum() { return mainGid.replaceAll("^.*/", ""); }
    }
    record V(UUID id, long shopifyId, String item) {}

    @BeforeAll
    void appUser() {
        DataSource appDs = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        appJdbc = new JdbcTemplate(appDs);
        appTxm = new DataSourceTransactionManager(appDs);
    }

    MainReconcileService service(String writeShops, String elsewhere) {
        MainReconcileService s = new MainReconcileService(appJdbc, appTxm, shopifyGateway, tokenProvider,
            new StoreRepository(appJdbc, appTxm));
        s.setReportOnly(false);
        s.setWriteShops(writeShops);
        s.setPart1Since(CUTOFF);
        s.setElsewhereLocations(elsewhere);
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

    static String optIn(T t) { return t.shop() + ":" + X + "@" + SINCE; }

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
        doAnswer(inv -> { move(inv.getArgument(2), inv.getArgument(4)); return null; })
            .when(shopifyGateway).pushMainReconcile(any(), any(), any(), any(), anyInt(), any(), any(), any());
        doAnswer(inv -> { move(inv.getArgument(2), inv.getArgument(4)); return null; })
            .when(shopifyGateway).pushPart1MainDecrement(any(), any(), any(), any(), anyInt(), any(), any());
    }

    private void move(String item, int delta) {
        ShopifyGateway.MainLevel l = shopifyMain.get(item);
        if (l != null) shopifyMain.put(item, new ShopifyGateway.MainLevel(item, true, l.onHand() + delta,
            l.available() + delta, l.committed(), l.damaged()));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
        assertWritesOnlyAtMain();
    }

    // ── e1: lifecycle ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void e1_lifecycle_mainDropsOnceAtFulfillment_neverBounces_part1Covered() {
        T t = tenant("e1");
        V v = variant(t);
        String p = piece(t, v, "available", t.main());
        UUID o = awaitingPick(t, fulfillments(fAt("9601", X, "success", AFTER, line("96011", v, 1))));
        UUID leg = newestLeg(o);
        level(v, 1, 1, 0, 0);
        MainReconcileService s = service("all", optIn(t));

        // Fulfilled elsewhere, not picked: E = 1 → target 0 → one −1 at Main.
        UUID r1 = run(s, t, v);
        assertThat(onlyDiff(t, r1)).containsEntry("fulfilled_elsewhere_unshipped", 1).containsEntry("target", 0)
            .containsEntry("delta", -1);
        run(s, t, v);
        assertThat(onHand(v)).isZero();
        assertThat(jdbc.queryForObject("SELECT fulfilled_elsewhere_unshipped FROM main_reconcile_writes WHERE tenant_id = ?",
            Integer.class, t.tenant())).isEqualTo(1);
        stable(s, t, v, "fulfilled elsewhere");

        // Picked: the piece is reserved and allocated.
        UUID line = orderItem(t, o, v, 1);
        jdbc.update("UPDATE pieces SET status = 'reserved' WHERE id = ?", p);
        allocate(t, line, p, "active");
        status(o, "picking");
        stable(s, t, v, "picked");

        // Packed.
        jdbc.update("UPDATE pieces SET status = 'packed' WHERE id = ?", p);
        jdbc.update("UPDATE allocations SET status = 'packed' WHERE piece_id = ?", p);
        status(o, "packed");
        stable(s, t, v, "packed");

        // Awaiting pickup.
        jdbc.update("UPDATE pieces SET status = 'awaiting_pickup' WHERE id = ?", p);
        status(o, "awaiting_pickup");
        stable(s, t, v, "awaiting_pickup");

        // With the courier: the piece left — custody 0, E 0 (left covers it). Part 1 never claims the line.
        jdbc.update("UPDATE pieces SET status = 'with_courier' WHERE id = ?", p);
        leftCustody(t, p, o, "with_courier", 0);
        legState(leg, "with_courier");
        UUID rc = stable(s, t, v, "with_courier");
        assertThat(part1(rc)).containsEntry(MainReconcileRules.P1_COVERED_BY_TARGET, 1)
            .containsEntry(MainReconcileRules.SUMMARY_ELSEWHERE_SHIPPED_UNTRACED, 0);

        // Delivered.
        jdbc.update("UPDATE pieces SET status = 'delivered' WHERE id = ?", p);
        leftCustody(t, p, o, "delivered", 0);
        legState(leg, "delivered");
        stable(s, t, v, "delivered");

        assertThat(onHand(v)).isZero();
        verify(shopifyGateway, times(1)).pushMainReconcile(any(), any(), eq(v.item()), any(), anyInt(), any(), any(), any());
        verify(shopifyGateway, times(1)).pushMainReconcile(any(), any(), eq(v.item()), eq(t.mainGid()), eq(-1), any(), any(), any());
        verify(shopifyGateway, never()).pushPart1MainDecrement(any(), any(), any(), any(), anyInt(), any(), any());
        assertThat(claims(t)).isZero();
    }

    // ── e2: gate pins ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void e2_pickedPackedAwaitingPickup_stayCounted_allocatedNeverSubtracted() {
        T t = tenant("e2");
        Map<String, V> byStage = new LinkedHashMap<>();
        for (String[] st : new String[][]{{"picking", "reserved", "active"}, {"packed", "packed", "packed"},
                                          {"awaiting_pickup", "awaiting_pickup", "packed"}}) {
            V v = variant(t);
            String p = piece(t, v, st[1], t.main());
            UUID o = awaitingPick(t, fulfillments(fAt(String.valueOf(9620 + seq.incrementAndGet()), X, "success", AFTER,
                line(String.valueOf(96200 + seq.incrementAndGet()), v, 1))));
            allocate(t, orderItem(t, o, v, 1), p, st[2]);
            status(o, st[0]);
            level(v, 5, 5, 0, 0);                       // off on purpose: the diff row records the target
            byStage.put(st[0], v);
        }
        UUID r = run(service("", optIn(t)), t, byStage.values().toArray(V[]::new));
        byStage.forEach((stage, v) -> assertThat(onlyDiffFor(t, r, v)).as(stage)
            .containsEntry("custody_at_main", 1).containsEntry("fulfilled_elsewhere_unshipped", 1).containsEntry("target", 0));
    }

    // ── e3: partly allocated, counted once ────────────────────────────────────────────────────────────────────

    @Test
    void e3_partlyAllocatedLine_countedOnce_mainPlusElsewhere_neverTwice() {
        T t = tenant("e3");
        V v = variant(t), w = variant(t);
        // v: 2 units fulfilled elsewhere; one picked (reserved + allocated), one still on the shelf.
        UUID o = awaitingPick(t, fulfillments(fAt("9631", X, "success", AFTER, line("96311", v, 2))));
        allocate(t, orderItem(t, o, v, 2), piece(t, v, "reserved", t.main()), "active");
        piece(t, v, "available", t.main());
        piece(t, v, "available", t.main());             // a third piece nobody ordered
        status(o, "picking");
        // w: 1 unit fulfilled at Main, 1 at the elsewhere location; both pieces picked.
        UUID ow = awaitingPick(t, fulfillments(fAt("9632", t.mainNum(), "success", AFTER, line("96321", w, 1)),
                                               fAt("9633", X, "success", AFTER, line("96331", w, 1))));
        UUID lw = orderItem(t, ow, w, 2);
        allocate(t, lw, piece(t, w, "reserved", t.main()), "active");
        allocate(t, lw, piece(t, w, "reserved", t.main()), "active");
        status(ow, "picking");
        level(v, 9, 9, 0, 0);
        level(w, 9, 9, 0, 0);
        UUID r = run(service("", optIn(t)), t, v, w);
        assertThat(onlyDiffFor(t, r, v)).containsEntry("custody_at_main", 3).containsEntry("fulfilled_elsewhere_unshipped", 2)
            .containsEntry("fulfilled_unpicked", 0).containsEntry("fulfilled_from_main", 0).containsEntry("target", 1);
        Map<String, Object> dw = onlyDiffFor(t, r, w);
        assertThat(dw).containsEntry("custody_at_main", 2).containsEntry("target", 0);
        assertThat(((Number) dw.get("fulfilled_from_main")).intValue() + ((Number) dw.get("fulfilled_unpicked")).intValue()
            + ((Number) dw.get("fulfilled_elsewhere_unshipped")).intValue()).as("each unit once").isEqualTo(2);
        assertThat(dw).containsEntry("fulfilled_elsewhere_unshipped", 1);
    }

    // ── e4: cutoff ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void e4_beforeSince_notInE_part1AsBefore_afterSince_covered() {
        T t = tenant("e4");
        V u = variant(t), v = variant(t), w = variant(t);
        // u: awaiting pick, fulfilled elsewhere BEFORE since → not in E (Main keeps it, as today).
        piece(t, u, "available", t.main());
        awaitingPick(t, fulfillments(fAt("9640", X, "success", BEFORE, line("96401", u, 1))));
        level(u, 1, 1, 0, 0);
        // v (before since) and w (after) were shipped by Traced: Part 1 claims v as before; w is covered.
        shippedElsewhere(t, v, "9641", "96411", BEFORE);
        shippedElsewhere(t, w, "9642", "96421", AFTER);
        MainReconcileService s = service("all", optIn(t));
        UUID r = run(s, t, u, v, w);
        assertThat(diffs(t, r).stream().filter(d -> u.id().equals(d.get("variant_id")))).as("u in sync").isEmpty();
        assertThat(p1Status(t, "9641")).isEqualTo("applied");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM main_reconcile_part1_claims WHERE tenant_id = ? AND fulfillment_id = '9642'",
            Integer.class, t.tenant())).isZero();
        assertThat(part1(r)).containsEntry(MainReconcileRules.P1_WOULD_SUBTRACT, 1)
            .containsEntry(MainReconcileRules.P1_COVERED_BY_TARGET, 1);
        verify(shopifyGateway, times(1)).pushPart1MainDecrement(any(), any(), eq(v.item()), eq(t.mainGid()), eq(-1), any(), any());
        verify(shopifyGateway, never()).pushPart1MainDecrement(any(), any(), eq(w.item()), any(), anyInt(), any(), any());
    }

    // ── e5: not opted in ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    void e5_notOptedIn_unchanged_mainListedByMistake_neverE() {
        T t = tenant("e5a"), other = tenant("e5b");
        // t: a fulfillment at ANOTHER location Y (not opted) → nothing.
        V y = variant(t);
        piece(t, y, "available", t.main());
        awaitingPick(t, fulfillments(fAt("9651", Y, "success", AFTER, line("96511", y, 1))));
        level(y, 1, 1, 0, 0);
        // t: Main itself listed by mistake → only fulfilled_unpicked (as today), never also E.
        V m = variant(t);
        for (int i = 0; i < 2; i++) piece(t, m, "available", t.main());
        awaitingPick(t, fulfillments(fAt("9652", t.mainNum(), "success", AFTER, line("96521", m, 1))));
        level(m, 9, 9, 0, 0);
        String cfg = optIn(t) + "," + t.shop() + ":" + t.mainNum() + "@" + SINCE;
        UUID r = run(service("", cfg), t, y, m);
        assertThat(diffs(t, r).stream().filter(d -> y.id().equals(d.get("variant_id")))).as("y in sync").isEmpty();
        assertThat(onlyDiffFor(t, r, m)).containsEntry("fulfilled_unpicked", 1).containsEntry("fulfilled_elsewhere_unshipped", 0)
            .containsEntry("target", 1);

        // other: no entry at all — same location X after since: no E, Part 1 claims as before, no summary keys.
        V a = variant(other), b = variant(other);
        piece(other, a, "available", other.main());
        awaitingPick(other, fulfillments(fAt("9653", X, "success", AFTER, line("96531", a, 1))));
        level(a, 1, 1, 0, 0);
        shippedElsewhere(other, b, "9654", "96541", AFTER);
        UUID ro = run(service("all", cfg), other, a, b);
        assertThat(diffs(other, ro).stream().filter(d -> a.id().equals(d.get("variant_id")))).as("a in sync").isEmpty();
        assertThat(p1Status(other, "9654")).isEqualTo("applied");
        assertThat(part1(ro)).doesNotContainKeys(MainReconcileRules.P1_COVERED_BY_TARGET,
            MainReconcileRules.SUMMARY_ELSEWHERE_SHIPPED_UNTRACED, MainReconcileRules.SUMMARY_ELSEWHERE_PARTLY_SHIPPED);
    }

    // ── e6: waybills / cancelled fulfillment ──────────────────────────────────────────────────────────────────

    @Test
    void e6_cancelledOrDeletedUnmovedWaybill_stillCounted_cancelledFulfillment_skips() {
        T t = tenant("e6");
        V c = variant(t), d = variant(t), k = variant(t);
        piece(t, c, "available", t.main());
        UUID oc = order(t, fulfillments(fAt("9661", X, "success", AFTER, line("96611", c, 1))));
        leg(t, oc, "cancelled");                                      // waybill cancelled before it ever moved
        piece(t, d, "available", t.main());
        UUID od = awaitingPick(t, fulfillments(fAt("9662", X, "success", AFTER, line("96621", d, 1))));
        jdbc.update("UPDATE shipments SET provider_deleted_at = now(), provider_deleted_reason = 'deleted_in_bosta' WHERE order_id = ?", od);   // deleted in Bosta
        piece(t, k, "available", t.main());
        awaitingPick(t, fulfillments("{\"id\": 9663, \"location_id\": " + X + ", \"status\": \"cancelled\", " +
            "\"created_at\": \"" + AFTER + "\", \"updated_at\": \"" + Instant.now() + "\", " +
            "\"line_items\": [" + line("96631", k, 1) + "]}"));
        for (V v : List.of(c, d, k)) level(v, 1, 1, 0, 0);
        UUID r = run(service("", optIn(t)), t, c, d, k);
        assertThat(onlyDiffFor(t, r, c)).containsEntry("fulfilled_elsewhere_unshipped", 1).containsEntry("target", 0);
        assertThat(onlyDiffFor(t, r, d)).containsEntry("fulfilled_elsewhere_unshipped", 1).containsEntry("target", 0);
        assertThat(onlyDiffFor(t, r, k)).containsEntry("status", "skipped")
            .containsEntry("skip_reason", MainReconcileRules.FULFILLMENT_CANCELLED);
    }

    // ── e7: u5 + partly shipped ───────────────────────────────────────────────────────────────────────────────

    @Test
    void e7_u5_andPartlyShipped_notSubtracted_countedInTheSummary() {
        T t = tenant("e7");
        V v = variant(t), w = variant(t);
        // v: the waybill moved without a Traced pick; the piece is still on the shelf.
        piece(t, v, "available", t.main());
        UUID o = order(t, fulfillments(fAt("9671", X, "success", AFTER, line("96711", v, 1))));
        leg(t, o, "with_courier");
        level(v, 1, 1, 0, 0);
        // w: 2 fulfilled elsewhere, Traced shipped 1, the other unit is neither held nor waiting.
        UUID ow = order(t, fulfillments(fAt("9672", X, "success", AFTER, line("96721", w, 2))));
        leg(t, ow, "with_courier");
        String gone = piece(t, w, "with_courier", t.main());
        allocate(t, orderItem(t, ow, w, 2), gone, "packed");
        leftCustody(t, gone, ow, "with_courier", 0);
        piece(t, w, "available", t.main());
        status(ow, "awaiting_pickup");
        level(w, 1, 1, 0, 0);
        UUID r = run(service("", optIn(t)), t, v, w);
        assertThat(runRow(t, r)).containsEntry("variants_in_sync", 2);
        assertThat(part1(r)).containsEntry(MainReconcileRules.SUMMARY_ELSEWHERE_SHIPPED_UNTRACED, 1)
            .containsEntry(MainReconcileRules.SUMMARY_ELSEWHERE_PARTLY_SHIPPED, 1);
    }

    // ── e8: floor / restock / cancelled order / exchange line ─────────────────────────────────────────────────

    @Test
    void e8_floor_restocks_cancelledOrder_exchangeLine() {
        T t = tenant("e8");
        V fl = variant(t), rx = variant(t), rm = variant(t), co = variant(t), ex = variant(t);
        for (V v : List.of(fl, rx, rm, co, ex)) { piece(t, v, "available", t.main()); level(v, 1, 1, 0, 0); }
        awaitingPick(t, fulfillments(fAt("9681", X, "success", AFTER, line("96811", fl, 3))));   // 3 > the 1 held
        awaitingPick(t, withRefund(fulfillments(fAt("9682", X, "success", AFTER, line("96821", rx, 1))), rx, X));
        awaitingPick(t, withRefund(fulfillments(fAt("9683", X, "success", AFTER, line("96831", rm, 1))), rm, t.mainNum()));
        UUID oc = awaitingPick(t, fulfillments(fAt("9684", X, "success", AFTER, line("96841", co, 1))));
        jdbc.update("UPDATE orders SET status = 'cancelled'::order_status WHERE id = ?", oc);
        UUID oe = awaitingPick(t, fulfillments(fAt("9685", X, "success", AFTER, line("96851", ex, 1))));
        exchangeLine(t, oe, "gid://shopify/LineItem/96851");
        UUID r = run(service("", optIn(t)), t, fl, rx, rm, co, ex);
        assertThat(runRow(t, r)).containsEntry("variants_in_sync", 4);
        assertThat(onlyDiffFor(t, r, fl)).containsEntry("fulfilled_elsewhere_unshipped", 3).containsEntry("target", 0)
            .containsEntry("delta", -1).containsEntry("note", MainReconcileRules.NOTE_TARGET_FLOORED);
    }

    // ── e9: configuration ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void e9_config_validEntriesParse_badEntriesStopStartup() {
        MainReconcileService s = service("", " 7j7jq3-tb.myshopify.com:71597129782@2026-11-23T00:00+02:00 , " +
            "Other-Shop.myshopify.com:1@2026-11-01T00:00:00Z,7j7jq3-tb.myshopify.com:5@2026-11-24T00:00Z");
        assertThat(s.elsewhereFor("7j7jq3-tb.myshopify.com")).extracting(MainReconcileService.ElsewhereLocation::locationNum)
            .containsExactly("71597129782", "5");
        assertThat(s.elsewhereFor("7J7JQ3-TB.myshopify.com").get(0).since())
            .isEqualTo(Instant.parse("2026-11-22T22:00:00Z"));
        assertThat(s.elsewhereFor("other-shop.myshopify.com")).hasSize(1);
        assertThat(s.elsewhereFor("nobody.myshopify.com")).isEmpty();
        assertThat(service("", "").elsewhereFor("7j7jq3-tb.myshopify.com")).isEmpty();
        assertThat(s.describeWriteConfig()).contains("7j7jq3-tb.myshopify.com:71597129782@2026-11-22T22:00:00Z");
        for (String bad : List.of("shop.example.com:1@2026-11-23T00:00+02:00", "a.myshopify.com:abc@2026-11-23T00:00+02:00",
                                  "a.myshopify.com:1@2026-11-23", "a.myshopify.com:1@2026-11-23T00:00",
                                  "a.myshopify.com:1", "a.myshopify.com@2026-11-23T00:00Z",
                                  "a.myshopify.com:1@2026-11-23T00:00Z,a.myshopify.com:1@2026-11-24T00:00Z")) {
            assertThatThrownBy(() -> service("", bad)).as(bad).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elsewhere-locations");
        }
    }

    // ── x1: cross-tenant ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    void x1_crossTenant_appUser_positiveControl() {
        T a = tenant("xa"), b = tenant("xb");
        V v = variant(a);
        piece(a, v, "available", a.main());
        awaitingPick(a, fulfillments(fAt("9691", X, "success", AFTER, line("96911", v, 1))));
        level(v, 1, 1, 0, 0);
        MainReconcileService s = service("", optIn(a) + "," + optIn(b));
        assertThat(runRow(b, run(s, b, v))).containsEntry("variants_checked", 0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM main_reconcile_diffs WHERE tenant_id = ?", Integer.class, b.tenant()))
            .isZero();
        assertThat(onlyDiff(a, run(s, a, v))).as("positive control")
            .containsEntry("fulfilled_elsewhere_unshipped", 1).containsEntry("target", 0).containsEntry("delta", -1);
        // No tenant context on the app_user connection: the E inputs read zero rows.
        Integer visible = new TransactionTemplate(appTxm).execute(st -> appJdbc.queryForObject(
            "SELECT COUNT(*) FROM merchant_orders", Integer.class));
        assertThat(visible).isZero();
    }

    // ── g1: no repeated tenant-wide scan of orders ────────────────────────────────────────────────────────────

    @Test
    void g1_elsewhereEvaluate_forcedNestedLoops_neverRescansOrders() throws Exception {
        T t = tenant("g1");
        int variants = 200, orders = 3000;
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) " +
            "SELECT gen_random_uuid(), ?, (SELECT id FROM products WHERE tenant_id = ? LIMIT 1), " +
            "  'gid://shopify/ProductVariant/' || (8800000000 + g), 'V', 'G1-' || g, 'gid://shopify/InventoryItem/' || (9900000000 + g) " +
            "FROM generate_series(1, ?) g", t.tenant(), t.tenant(), variants);
        jdbc.update("INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at, raw) " +
            "SELECT ?, ?, 'gid://shopify/Order/G1' || g, '#G1' || g, " +
            "  (ARRAY['new','picking','packed','awaiting_pickup','delivered'])[1 + g % 5]::order_status, 'cod', now(), " +
            "  jsonb_build_object('fulfillments', jsonb_build_array(jsonb_build_object('id', 700000 + g, " +
            "    'location_id', CASE WHEN g % 3 = 0 THEN ?::bigint ELSE ?::bigint END, 'status', 'success', " +
            "    'created_at', ?, 'line_items', jsonb_build_array(jsonb_build_object('id', 800000 + g, " +
            "      'variant_id', 8800000000 + (g % ?) + 1, 'quantity', 1))))) " +
            "FROM generate_series(1, ?) g",
            t.tenant(), t.store(), Long.parseLong(t.mainNum()), Long.parseLong(X), AFTER, variants, orders);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id) " +
            "SELECT '01G1PIECE' || lpad(g::text, 17, '0'), ?, v.id, 'available', 'G1-' || g, 'G' || lpad(g::text, 7, '0'), ? " +
            "FROM generate_series(1, ?) g JOIN LATERAL (SELECT id FROM variants WHERE tenant_id = ? AND sku = 'G1-' || ((g % ?) + 1)) v ON true",
            t.tenant(), t.main(), variants * 3, t.tenant(), variants);
        jdbc.execute("ANALYZE");
        List<UUID> ids = jdbc.queryForList("SELECT id FROM variants WHERE tenant_id = ? AND sku LIKE 'G1-%'", UUID.class, t.tenant());
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(appJdbc);
        MapSqlParameterSource params = new MapSqlParameterSource("t", t.tenant()).addValue("main", t.main())
            .addValue("mainGid", t.mainGid()).addValue("mainNum", t.mainNum()).addValue("ids", MainReconcileService.uuidArray(ids))
            .addValue("cancelWindowMinutes", 60).addValue("settle", false).addValue("holdMinutes", 60)
            .addValue("feLocs", "{" + X + "}").addValue("feSince", "{\"" + SINCE + "\"}")
            .addValue("feMinSince", Timestamp.from(java.time.OffsetDateTime.parse(SINCE).toInstant()));
        TransactionTemplate tx = new TransactionTemplate(appTxm);
        // Sanity: the fixture reaches E.
        List<Map<String, Object>> rows = TenantContext.runAs(t.tenant(), () -> tx.execute(st ->
            named.queryForList(MainReconcileRules.EVALUATE_ELSEWHERE_SQL, params)));
        assertThat(rows).hasSize(variants);
        assertThat(rows.stream().mapToInt(r -> ((Number) r.get("fulfilled_elsewhere_unshipped")).intValue()).sum()).isPositive();
        String json = TenantContext.runAs(t.tenant(), () -> tx.execute(st -> {
            for (String off : List.of("enable_hashjoin", "enable_mergejoin", "enable_material", "enable_memoize"))
                appJdbc.execute("SET LOCAL " + off + " = off");
            return named.queryForObject("EXPLAIN (ANALYZE, TIMING OFF, FORMAT JSON) " + MainReconcileRules.EVALUATE_ELSEWHERE_SQL,
                params, String.class);
        }));
        JsonNode plan = mapper.readTree(json).get(0);
        List<String> repeated = new ArrayList<>();
        walk(plan.get("Plan"), repeated);
        System.out.println("MainReconcileElsewhereTest.g1: execution time " + plan.get("Execution Time") + " ms");
        assertThat(repeated).as("tenant-wide scans of orders that ran more than once").isEmpty();
    }

    private static void walk(JsonNode node, List<String> repeated) {
        if ("orders".equals(node.path("Relation Name").asText())) {
            String cond = node.path("Index Cond").asText("") + " " + node.path("Recheck Cond").asText("");
            boolean byId = cond.matches("(?s).*\\(id = .*");
            long loops = node.path("Actual Loops").asLong();
            if (!byId && loops > 1) repeated.add(node.path("Node Type").asText() + " " + node.path("Index Name").asText("") +
                " cond=[" + cond.trim() + "] loops=" + loops);
        }
        for (JsonNode c : node.path("Plans")) walk(c, repeated);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────

    /** Two runs, both in sync — a difference would be confirmed and written by the second (confirm-after 0). */
    private UUID stable(MainReconcileService s, T t, V v, String stage) {
        UUID last = null;
        for (int i = 0; i < 2; i++) {
            last = run(s, t, v);
            assertThat(runRow(t, last)).as("%s, run %d: %s", stage, i + 1, diffs(t, last))
                .containsEntry("variants_in_sync", 1).containsEntry("writes_attempted", 0);
        }
        return last;
    }

    private int onHand(V v) { return shopifyMain.get(v.item()).onHand(); }

    private int claims(T t) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM main_reconcile_part1_claims WHERE tenant_id = ?", Integer.class, t.tenant());
    }

    private void status(UUID order, String status) {
        jdbc.update("UPDATE orders SET status = ?::order_status WHERE id = ?", status, order);
    }

    private UUID newestLeg(UUID order) {
        return jdbc.queryForObject("SELECT id FROM shipments WHERE order_id = ? AND shipment_leg = 'forward' " +
            "ORDER BY created_at DESC, id DESC LIMIT 1", UUID.class, order);
    }

    private void legState(UUID leg, String state) {
        jdbc.update("UPDATE shipments SET internal_state = ?::shipment_internal_state WHERE id = ?", state, leg);
    }

    /** A piece Traced shipped for a line Shopify fulfilled at X (fulfillment created at createdAt); Main still shows 1. */
    private void shippedElsewhere(T t, V v, String fulfillmentId, String lineId, String createdAt) {
        UUID o = order(t, fulfillments(fAt(fulfillmentId, X, "success", createdAt, line(lineId, v, 1))));
        leg(t, o, "with_courier");
        status(o, "awaiting_pickup");
        String p = piece(t, v, "with_courier", t.main());
        allocate(t, orderItem(t, o, v, 1), p, "packed");
        leftCustody(t, p, o, "with_courier", 0);
        level(v, 1, 1, 0, 0);
    }

    /** The order's raw plus one refund restocking 1 unit of v at the given location. */
    private static String withRefund(String raw, V v, String locationNum) {
        return raw.substring(0, raw.length() - 1) + ", \"refunds\": [{\"refund_line_items\": [{\"quantity\": 1, " +
            "\"restock_type\": \"return\", \"location_id\": " + locationNum + ", \"line_item\": {\"variant_id\": " +
            v.shopifyId() + "}}]}]}";
    }

    /** A mirrored Shopify return of the order whose exchange line produced the given order line item. */
    private void exchangeLine(T t, UUID order, String lineGid) {
        UUID ret = jdbc.queryForObject("INSERT INTO shopify_returns (tenant_id, store_id, return_gid, order_id, order_gid, status, raw) " +
            "VALUES (?, ?, ?, ?, 'gid://shopify/Order/x', 'OPEN', '{}'::jsonb) RETURNING id",
            UUID.class, t.tenant(), t.store(), "gid://shopify/Return/" + seq.incrementAndGet(), order);
        jdbc.update("INSERT INTO shopify_exchange_lines (tenant_id, return_id, line_gid, quantity, order_line_gids, raw) " +
            "VALUES (?, ?, ?, 1, ARRAY[?], '{}'::jsonb)", t.tenant(), ret, "gid://shopify/ExchangeLineItem/" + seq.incrementAndGet(), lineGid);
    }

    /** An order still waiting to be picked in Traced: status 'new', its waybill created and never moved. */
    private UUID awaitingPick(T t, String raw) {
        UUID o = order(t, raw);
        leg(t, o, "created");
        return o;
    }

    private void leg(T t, UUID order, String state) {
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
            "VALUES (?, ?, 'bosta', ?, ?::shipment_internal_state, 'forward')",
            t.tenant(), order, String.valueOf(6_000_000_000L + seq.incrementAndGet()), state);
    }

    /** After every test: reads and the two named writes only; every write names the tenant's Traced Main location. */
    private void assertWritesOnlyAtMain() {
        Set<String> mainGids = new HashSet<>(jdbc.queryForList(
            "SELECT shopify_location_id FROM locations WHERE is_fulfillment AND shopify_location_id IS NOT NULL", String.class));
        for (Invocation inv : Mockito.mockingDetails(shopifyGateway).getInvocations()) {
            String m = inv.getMethod().getName();
            assertThat(ALLOWED).as("Shopify call %s", m).contains(m);
            if (m.startsWith("fetchMainLevels") || m.startsWith("push")) {
                assertThat(mainGids).as("%s location", m).contains((String) inv.getArgument(m.startsWith("push") ? 3 : 2));
            }
        }
    }

    private UUID run(MainReconcileService s, T t, V... vs) {
        List<UUID> ids = Arrays.stream(vs).map(V::id).toList();
        UUID id = TenantContext.runAs(t.tenant(), () -> s.runVariants(t.tenant(), ids));
        assertThat(id).isNotNull();
        assertThat(runRow(t, id)).containsEntry("status", "completed");
        return id;
    }


    private Map<String, Object> runRow(T t, UUID run) {
        return jdbc.queryForMap("SELECT * FROM main_reconcile_runs WHERE id = ? AND tenant_id = ?", run, t.tenant());
    }

    private List<Map<String, Object>> diffs(T t, UUID run) {
        return jdbc.queryForList("SELECT * FROM main_reconcile_diffs WHERE run_id = ? AND tenant_id = ?", run, t.tenant());
    }

    private Map<String, Object> onlyDiff(T t, UUID run) {
        List<Map<String, Object>> d = diffs(t, run);
        assertThat(d).hasSize(1);
        return d.get(0);
    }

    private Map<String, Object> onlyDiffFor(T t, UUID run, V v) {
        List<Map<String, Object>> d = diffs(t, run).stream().filter(r -> v.id().equals(r.get("variant_id"))).toList();
        assertThat(d).hasSize(1);
        return d.get(0);
    }


    private List<Map<String, Object>> writesFor(T t, V v) {
        return jdbc.queryForList("SELECT * FROM main_reconcile_writes WHERE tenant_id = ? AND variant_id = ? ORDER BY created_at",
            t.tenant(), v.id());
    }


    private String p1Status(T t, String fulfillmentId) {
        return jdbc.queryForObject("SELECT status FROM main_reconcile_part1_claims WHERE tenant_id = ? AND fulfillment_id = ?",
            String.class, t.tenant(), fulfillmentId);
    }


    @SuppressWarnings("unchecked")
    private Map<String, Object> part1(UUID run) {
        try {
            return mapper.readValue(jdbc.queryForObject("SELECT part1_summary::text FROM main_reconcile_runs WHERE id = ?",
                String.class, run), Map.class);
        } catch (Exception e) { throw new RuntimeException(e); }
    }




    private void level(V v, int onHand, int available, int committed, int damaged) {
        shopifyMain.put(v.item(), new ShopifyGateway.MainLevel(v.item(), true, onHand, available, committed, damaged));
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
        return new T(tenant, store, location, mainGid, user, shop);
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

    private String piece(T t, V v, String status, UUID location) {
        int k = seq.incrementAndGet();
        String id = String.format("01MAINELSEW%015d", k);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, created_at) " +
            "VALUES (?, ?, ?, ?::piece_status, ?, ?, ?, now() - interval '30 days')",
            id, t.tenant(), v.id(), status, "ME-" + k, String.format("W%07d", k), location);
        return id;
    }

    private UUID order(T t, String raw) {
        int k = seq.incrementAndGet();
        return jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at, raw) " +
            "VALUES (?, ?, ?, ?, 'new'::order_status, 'cod', now(), ?::jsonb) RETURNING id",
            UUID.class, t.tenant(), t.store(), "gid://shopify/Order/ME" + k, "#ME" + k, raw);
    }

    private UUID orderItem(T t, UUID order, V v, int qty) {
        return jdbc.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?) RETURNING id",
            UUID.class, t.tenant(), order, v.id(), qty);
    }

    private void allocate(T t, UUID orderItem, String piece, String status) {
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, ?::allocation_status)",
            t.tenant(), orderItem, piece, status);
        UUID order = jdbc.queryForObject("SELECT order_id FROM order_items WHERE id = ?", UUID.class, orderItem);
        jdbc.update("UPDATE pieces SET current_order_id = ? WHERE id = ?", order, piece);
    }

    private void leftCustody(T t, String piece, UUID order, String to, int daysAgo) {
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, order_id, from_status, to_status, actor_user_id, occurred_at) " +
            "VALUES (?, ?, ?, ?, 'packed', ?::piece_status, ?, now() - make_interval(days => ?))",
            t.tenant(), piece, "delivered".equals(to) ? "delivered" : "handed_to_courier", order, to, t.user(), daysAgo);
    }

    // ── fulfillment JSON ──────────────────────────────────────────────────────────────────────────────────────

    private static String line(String id, V v, int qty) {
        return "{\"id\": " + id + ", \"variant_id\": " + v.shopifyId() + ", \"quantity\": " + qty + "}";
    }

    private static String f(String id, String locationNum, String status, String... lines) {
        return fAt(id, locationNum, status, "2026-11-02T08:00:00Z", lines);
    }

    private static String fAt(String id, String locationNum, String status, String createdAt, String... lines) {
        return "{\"id\": " + id + ", \"location_id\": " + locationNum + ", \"status\": \"" + status +
            "\", \"created_at\": \"" + createdAt + "\", \"line_items\": [" + String.join(", ", lines) + "]}";
    }

    private static String fulfillments(String... fs) {
        return "{\"fulfillments\": [" + String.join(", ", fs) + "]}";
    }
}
