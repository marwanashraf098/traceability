package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ReturnsWriteResponse;
import com.traceability.integrations.shopify.ShopifyExchangeHoldGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyReturnsGateway;
import com.traceability.integrations.shopify.ShopifyReturnsWriteGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.FulfillService;
import com.traceability.inventory.PickupSessionService;
import com.traceability.inventory.UlidGenerator;
import com.traceability.inventory.VariantStockService;
import com.traceability.portal.ShopifyReturnSyncJob;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.lambdas.IocJobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.mockito.invocation.Invocation;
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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * R4 (approved 2026-12-08) — a portal exchange held in Shopify, end to end, over the real HTTP path with the WHOLE app
 * on app_user + RLS. Shopify is a small in-memory model ({@link FakeShopify}) behind the three gateways.
 * <ul>
 *   <li>f1 submit (HTTP) → marked held, sync enqueued → returnCreate WITH the exchange line + appliedDiscount → process
 *       → read back (price matched) → move to Traced Main → hold (ours) → rows 'held'; Traced counts the replacement as
 *       committed from submit; approve → waybill → pack → pickup: Step 5a SKIPPED (no −1), the sync releases ours +
 *       AWAITING_PAYMENT and fulfils with the tracking number → 'fulfilled'</li>
 *   <li>e1 reject before dispatch → refundCreate CANCEL at the FO's location, rows 'undone', then returnCancel</li>
 *   <li>e2 rest not coming after approval → the same undo, the replacement order cancelled, return ended</li>
 *   <li>p1 a cheaper replacement than the price paid → no discount, price_unmatched recorded, still held</li>
 *   <li>g1 switch off = today: not marked, no R4 call, no sync job at submit (golden)</li>
 *   <li>g2 scopes missing = today: not marked, no R4 call</li>
 *   <li>d1 a person put a hold Traced doesn't own on the FO → never released, 'fulfil_failed' + the LOW alert</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyExchangeHoldHttpAppUserTest {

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

    /** Tenants handed out in order; all listed for the S5 sync (the R4 switch is the tenant's own column). */
    static final List<UUID> TENANTS = new ArrayList<>();
    static {
        for (int i = 0; i < 24; i++) TENANTS.add(UUID.fromString(String.format("4a0f0000-0000-4000-8000-%012d", i + 1)));
    }
    static final AtomicInteger NEXT = new AtomicInteger();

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
        r.add("traced.shopify-returns-sync.tenants", () -> String.join(",", TENANTS.stream().map(UUID::toString).toList()));
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper mapper;
    @Autowired ShopifyReturnSyncJob syncJob;
    @Autowired FulfillService fulfill;
    @Autowired PickupSessionService pickups;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired com.traceability.portal.ShopifyExchangeHoldAutoRelease autoRelease;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean ShopifyReturnsGateway reads;
    @MockBean ShopifyReturnsWriteGateway writes;
    @MockBean ShopifyExchangeHoldGateway holdWrites;

    JdbcTemplate pg;
    FakeShopify shopify;
    static final AtomicLong IDS = new AtomicLong(71_000_000_000L);
    static final String OTHER_LOCATION = "gid://shopify/Location/9999";

    record T(UUID id, String slug, UUID store, UUID location, String mainGid, UUID m, UUID l, String mGid, String lGid,
             UUID owner, UUID worker, String ownerToken) {}
    record O(UUID id, String number, String phone, String piece, String gid, String lineGid) {}

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    @BeforeEach
    void stubs() {
        reset(shopifyGateway, tokenProvider, jobScheduler, bostaV2, reads, writes, holdWrites);
        shopify = new FakeShopify();
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        when(shopifyGateway.resolveInventoryItemId(anyString(), anyString(), anyString())).thenReturn("gid://shopify/InventoryItem/9");
        when(reads.fetchFallbackReturnReasonId(anyString(), anyString())).thenReturn("gid://shopify/ReturnReasonDefinition/1");
        when(reads.fetchReturn(anyString(), anyString(), anyString())).thenAnswer(i -> shopify.read(i.getArgument(2)));
        when(writes.returnableFulfillments(anyString(), anyString(), anyString())).thenAnswer(i ->
            new ShopifyReturnsWriteGateway.Returnables(shopify.returnable.getOrDefault(i.getArgument(2, String.class), List.of()), false));
        when(writes.returnCancel(anyString(), anyString(), anyString())).thenAnswer(i -> shopify.end(i.getArgument(2), "CANCELED"));
        when(writes.returnClose(anyString(), anyString(), anyString())).thenAnswer(i -> shopify.end(i.getArgument(2), "CLOSED"));
        when(holdWrites.prices(anyString(), anyString(), anyList())).thenAnswer(i -> {
            Map<String, BigDecimal> out = new HashMap<>();
            for (String id : i.<List<String>>getArgument(2)) if (shopify.prices.containsKey(id)) out.put(id, shopify.prices.get(id));
            return out;
        });
        when(holdWrites.returnCreateWithExchange(anyString(), anyString(), anyString(), any(), anyList(), anyList()))
            .thenAnswer(i -> shopify.create(i.getArgument(2), i.getArgument(4), i.getArgument(5)));
        when(holdWrites.exchangeState(anyString(), anyString(), anyString())).thenAnswer(i -> shopify.read(i.getArgument(2)));
        when(holdWrites.returnProcessExchange(anyString(), anyString(), anyString(), anyMap()))
            .thenAnswer(i -> shopify.process(i.getArgument(2)));
        when(holdWrites.fulfillmentOrderMove(anyString(), anyString(), anyString(), anyString()))
            .thenAnswer(i -> shopify.move(i.getArgument(2), i.getArgument(3)));
        when(holdWrites.fulfillmentOrderHold(anyString(), anyString(), anyString(), any()))
            .thenAnswer(i -> shopify.hold(i.getArgument(2)));
        when(holdWrites.fulfillmentOrderReleaseHold(anyString(), anyString(), anyString(), anyList()))
            .thenAnswer(i -> shopify.release(i.getArgument(2), i.getArgument(3)));
        when(holdWrites.fulfillmentCreate(anyString(), anyString(), anyString(), any(), any()))
            .thenAnswer(i -> shopify.fulfil(i.getArgument(2)));
        when(holdWrites.exchangeLineCancel(anyString(), anyString(), anyString(), anyString(), anyInt(), any(), any(), anyString()))
            .thenAnswer(i -> shopify.cancelLine(i.getArgument(3)));
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── tests ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void h0_theAppRunsAsAppUser() {
        assertThat(appJdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("app_user");
    }

    @Test
    void f1_submit_held_dispatch_fulfilled() throws Exception {
        T t = tenant(true, true);
        O o = delivered(t, "#9101");
        String spare = stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("450.00"));

        UUID rr = submit(t, o);
        assertThat(pg.queryForObject("SELECT shopify_exchange_hold FROM return_requests WHERE id = ?", Boolean.class, rr)).isTrue();
        assertThat(syncJobs()).anySatisfy(j -> assertThat(j[1]).isEqualTo(rr));
        assertThat(committed(t, t.l())).as("the replacement is committed from submit").isEqualTo(1);

        sync(t, rr);
        verify(holdWrites, times(1)).returnCreateWithExchange(anyString(), anyString(), eq(o.gid()), any(), anyList(),
            argThat(l -> l.size() == 1 && t.lGid().equals(l.get(0).variantGid())
                && new BigDecimal("50.00").compareTo(l.get(0).discount()) == 0));
        verify(writes, never()).returnCreate(anyString(), anyString(), anyString(), any(), anyList());
        assertThat(holdRows(rr)).containsExactly("held|matched|" + t.mainGid());
        verify(holdWrites, times(1)).fulfillmentOrderMove(anyString(), anyString(), anyString(), eq(t.mainGid()));
        verify(holdWrites, times(1)).fulfillmentOrderHold(anyString(), anyString(), anyString(), any());
        assertThat(pg.queryForList("SELECT quantity FROM order_items WHERE external_id = ?", Integer.class,
            shopify.orderLineOf(t.lGid()))).as("ingest never counts the exchange line").allMatch(q -> q == 0);

        // a re-run changes nothing in Shopify
        sync(t, rr);
        verify(holdWrites, times(1)).fulfillmentOrderHold(anyString(), anyString(), anyString(), any());

        assertThat(post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/approve", null).getStatusCode().value()).isEqualTo(204);
        UUID replacement = pg.queryForObject("SELECT replacement_order_id FROM return_requests WHERE id = ?", UUID.class, rr);
        assertThat(committed(t, t.l())).as("counted once — by the replacement order now").isEqualTo(1);
        assertThat(post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/manual-courier",
            Map.of("carrier", "Aramex", "outboundTrackingNumber", "AR-OUT-9101")).getStatusCode().value()).isEqualTo(200);

        packAndHandOver(t, replacement, spare, "AR-OUT-9101");
        awaitClaim(spare);
        assertThat(pg.queryForList("SELECT status || ':' || COALESCE(skip_reason, '') FROM shopify_inventory_adjustments " +
            "WHERE trigger_type = 'exchange_dispatch' AND trigger_id = ?", String.class, pieceId(spare)))
            .containsExactly("skipped:shopify_exchange_line");
        verify(shopifyGateway, never()).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), anyInt(),
            anyString(), anyString());

        sync(t, rr);
        verify(holdWrites, times(1)).fulfillmentOrderReleaseHold(anyString(), anyString(), anyString(),
            argThat(ids -> ids.size() == 2));
        verify(holdWrites, times(1)).fulfillmentCreate(anyString(), anyString(), anyString(), eq("Aramex"), eq("AR-OUT-9101"));
        assertThat(pg.queryForObject("SELECT state || '|' || tracking_number FROM shopify_exchange_holds WHERE request_id = ?",
            String.class, rr)).isEqualTo("fulfilled|AR-OUT-9101");
        sync(t, rr);
        verify(holdWrites, times(1)).fulfillmentCreate(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void e1_reject_undoes_thenCancelsTheReturn() {
        T t = tenant(true, true);
        O o = delivered(t, "#9102");
        stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        assertThat(holdRows(rr)).containsExactly("held|matched|" + t.mainGid());

        assertThat(post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/reject", Map.of("reason", "x"))
            .getStatusCode().value()).isEqualTo(204);
        assertThat(syncJobs()).as("reject nudges the sync").anySatisfy(j -> assertThat(j[1]).isEqualTo(rr));
        sync(t, rr);
        verify(holdWrites, times(1)).exchangeLineCancel(anyString(), anyString(), eq(o.gid()), anyString(), eq(1),
            eq(t.mainGid()), anyString(), anyString());
        assertThat(holdRows(rr)).containsExactly("undone|matched|" + t.mainGid());
        sync(t, rr);
        verify(writes, times(1)).returnCancel(anyString(), anyString(), anyString());
        assertThat(committed(t, t.l())).isZero();
    }

    @Test
    void e2_restNotComing_afterApproval_undoes_andCancelsTheReplacement() {
        T t = tenant(true, true);
        O o = delivered(t, "#9103");
        stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/approve", null);
        UUID replacement = pg.queryForObject("SELECT replacement_order_id FROM return_requests WHERE id = ?", UUID.class, rr);

        assertThat(post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/rest-not-coming", null).getStatusCode().value())
            .isEqualTo(204);
        sync(t, rr);
        sync(t, rr);
        verify(holdWrites, times(1)).exchangeLineCancel(anyString(), anyString(), anyString(), anyString(), eq(1),
            anyString(), anyString(), anyString());
        assertThat(holdRows(rr)).containsExactly("undone|matched|" + t.mainGid());
        assertThat(pg.queryForObject("SELECT status::text FROM orders WHERE id = ?", String.class, replacement)).isEqualTo("cancelled");
        verify(writes, times(1)).returnCancel(anyString(), anyString(), anyString());
    }

    @Test
    void p1_cheaperReplacement_noDiscount_unmatched_stillHeld() {
        T t = tenant(true, true);
        O o = delivered(t, "#9104");
        stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("400.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        verify(holdWrites).returnCreateWithExchange(anyString(), anyString(), anyString(), any(), anyList(),
            argThat(l -> l.get(0).discount() == null));
        assertThat(holdRows(rr)).containsExactly("held|unmatched|" + t.mainGid());
    }

    @Test
    void g1_switchOff_today() {
        T t = tenant(false, true);
        O o = delivered(t, "#9105");
        stockPiece(t, t.l());
        UUID rr = submit(t, o);
        assertThat(pg.queryForObject("SELECT shopify_exchange_hold FROM return_requests WHERE id = ?", Boolean.class, rr)).isFalse();
        assertThat(syncJobs()).isEmpty();
        sync(t, rr);
        verifyNoInteractions(holdWrites);
        assertThat(pg.queryForObject("SELECT shopify_sync_status FROM return_requests WHERE id = ?", String.class, rr)).isNull();
        assertThat(committed(t, t.l())).as("not counted before approval, as today").isZero();
    }

    @Test
    void g2_scopesMissing_today() {
        T t = tenant(true, false);
        O o = delivered(t, "#9106");
        stockPiece(t, t.l());
        UUID rr = submit(t, o);
        assertThat(pg.queryForObject("SELECT shopify_exchange_hold FROM return_requests WHERE id = ?", Boolean.class, rr)).isFalse();
        sync(t, rr);
        verifyNoInteractions(holdWrites);
    }

    @Test
    void d1_someoneElsesHold_neverReleased_fulfilFailed_alert() throws Exception {
        T t = tenant(true, true);
        O o = delivered(t, "#9107");
        String spare = stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        shopify.addForeignHold();
        post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/approve", null);
        UUID replacement = pg.queryForObject("SELECT replacement_order_id FROM return_requests WHERE id = ?", UUID.class, rr);
        post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/manual-courier",
            Map.of("carrier", "Aramex", "outboundTrackingNumber", "AR-OUT-9107"));
        packAndHandOver(t, replacement, spare, "AR-OUT-9107");
        awaitClaim(spare);
        sync(t, rr);
        verify(holdWrites, never()).fulfillmentOrderReleaseHold(anyString(), anyString(), anyString(), anyList());
        verify(holdWrites, never()).fulfillmentCreate(anyString(), anyString(), anyString(), any(), any());
        assertThat(pg.queryForObject("SELECT state || '|' || state_reason FROM shopify_exchange_holds WHERE request_id = ?",
            String.class, rr)).isEqualTo("fulfil_failed|other_hold");
        verify(shopifyGateway, never()).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), anyInt(),
            anyString(), anyString());
        @SuppressWarnings("unchecked")
        Map<String, Object> ex = (Map<String, Object>) get(t.ownerToken(), "/api/v1/exceptions").getBody();
        assertThat(String.valueOf(ex)).contains("exchange_fulfil_failed");
    }

    @Test
    void a1_autoRelease_undoes_thenApproval_holdsAgainWithAFreshReturn() {
        T t = tenant(true, true);
        O o = delivered(t, "#9108");
        stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        assertThat(holdRows(rr)).containsExactly("held|matched|" + t.mainGid());

        assertThat(autoRelease.releaseDue(t.id())).as("not yet: 3 days by default").isZero();
        pg.update("UPDATE return_requests SET created_at = now() - interval '4 days' WHERE id = ?", rr);
        assertThat(autoRelease.releaseDue(t.id())).isEqualTo(1);
        assertThat(autoRelease.releaseDue(t.id())).as("once").isZero();
        assertThat(syncJobs()).anySatisfy(j -> assertThat(j[1]).isEqualTo(rr));
        sync(t, rr);
        sync(t, rr);
        verify(holdWrites, times(1)).exchangeLineCancel(anyString(), anyString(), anyString(), anyString(), eq(1),
            eq(t.mainGid()), anyString(), anyString());
        verify(writes, times(1)).returnCancel(anyString(), anyString(), anyString());
        assertThat(holdRows(rr)).containsExactly("undone|matched|" + t.mainGid());
        assertThat(pg.queryForObject("SELECT status::text FROM return_requests WHERE id = ?", String.class, rr))
            .as("the request itself still waits for the merchant").isEqualTo("requested");
        assertThat(committed(t, t.l())).as("released: no longer kept aside").isZero();
        assertThat(String.valueOf(get(t.ownerToken(), "/api/v1/return-requests/" + rr).getBody())).contains("released_not_approved");

        assertThat(post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/approve", null).getStatusCode().value()).isEqualTo(204);
        assertThat(committed(t, t.l())).isEqualTo(1);
        sync(t, rr);
        sync(t, rr);
        verify(holdWrites, times(2)).returnCreateWithExchange(anyString(), anyString(), eq(o.gid()), any(), anyList(), anyList());
        assertThat(holdRows(rr)).containsExactly("undone|matched|" + t.mainGid(), "held|matched|" + t.mainGid());
        assertThat(pg.queryForObject("SELECT COUNT(DISTINCT return_gid) FROM shopify_exchange_holds WHERE request_id = ?",
            Integer.class, rr)).isEqualTo(2);
        assertThat(pg.queryForObject("SELECT shopify_sync_status || '|' || (shopify_hold_released_at IS NULL) " +
            "FROM return_requests WHERE id = ?", String.class, rr)).isEqualTo("created|true");
        sync(t, rr);
        verify(holdWrites, times(2)).fulfillmentOrderHold(anyString(), anyString(), anyString(), any());
        verify(writes, times(1)).returnCancel(anyString(), anyString(), anyString());
    }

    @Test
    void a2_keepHeldUntilIAct_neverReleased_settingsAudited() {
        T t = tenant(true, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> got = (Map<String, Object>) exchange(t.ownerToken(), HttpMethod.PUT,
            "/api/v1/tenant/shopify-returns-sync/exchange-hold", Map.of("enabled", true)).getBody();
        assertThat(String.valueOf(got.get("exchangeHold"))).contains("releaseDays=null").contains("enabled=true");
        assertThat(exchange(t.ownerToken(), HttpMethod.PUT, "/api/v1/tenant/shopify-returns-sync/exchange-hold",
            Map.of("enabled", true, "releaseDays", 31)).getStatusCode().value()).isEqualTo(400);
        O o = delivered(t, "#9109");
        stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        pg.update("UPDATE return_requests SET created_at = now() - interval '40 days' WHERE id = ?", rr);
        assertThat(autoRelease.releaseDue(t.id())).isZero();
        assertThat(holdRows(rr)).containsExactly("held|matched|" + t.mainGid());
        assertThat(pg.queryForList("SELECT action FROM audit_log WHERE tenant_id = ? ORDER BY created_at", String.class, t.id()))
            .containsExactly("shopify_exchange_hold_release_days");
    }

    @Test
    void m1_merge_undoesEach_andHoldsOneFreshReturnWithEveryLine() {
        T t = tenant(true, true);
        UUID s = pg.queryForObject("INSERT INTO variants (tenant_id, product_id, external_id, sku, title) " +
            "SELECT tenant_id, product_id, ?, 'SH-S-9110', 'Sand / S' FROM variants WHERE id = ? RETURNING id", UUID.class,
            "gid://shopify/ProductVariant/" + IDS.incrementAndGet(), t.m());
        O o = delivered(t, "#9110");
        String line2 = "gid://shopify/LineItem/" + IDS.incrementAndGet();
        UUID item2 = pg.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id) " +
            "VALUES (?, ?, ?, 1, ?) RETURNING id", UUID.class, t.id(), o.id(), s, line2);
        String p2 = piece(t, s, "delivered", o.id());
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed'::allocation_status)",
            t.id(), item2, pieceId(p2));
        List<ShopifyReturnsWriteGateway.Returnable> both = new ArrayList<>(shopify.returnable.get(o.gid()));
        both.add(new ShopifyReturnsWriteGateway.Returnable("gid://shopify/FulfillmentLineItem/" + IDS.incrementAndGet(), line2, 1,
            java.time.Instant.now().minusSeconds(600_000)));
        shopify.returnable.put(o.gid(), both);
        stockPiece(t, t.l());
        stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        shopify.prices.put(line2, new BigDecimal("500.00"));

        UUID r1 = submit(t, o, t.m(), t.l());
        sync(t, r1);
        UUID r2 = submit(t, o, s, t.l());
        sync(t, r2);
        assertThat(holdRows(r1)).containsExactly("held|matched|" + t.mainGid());
        assertThat(holdRows(r2)).containsExactly("held|matched|" + t.mainGid());
        assertThat(committed(t, t.l())).isEqualTo(2);

        // "Approve together" is for Bosta orders only — the delivery becomes a Bosta one before the merge.
        pg.update("UPDATE shipments SET provider = 'bosta', tracking_number = ?, tracking_key = NULL, carrier_name = NULL, " +
            "source = NULL WHERE order_id = ?", "9110" + (IDS.incrementAndGet() % 100_000), o.id());
        ResponseEntity<Object> merged = post(t.ownerToken(), "/api/v1/return-requests/" + r1 + "/approve-together",
            Map.of("requestIds", List.of(r2.toString())));
        assertThat(merged.getStatusCode().value()).as(String.valueOf(merged.getBody())).isEqualTo(200);
        assertThat(committed(t, t.l())).as("still both, now on the survivor").isEqualTo(2);
        for (int i = 0; i < 3; i++) {
            sync(t, r2);
            sync(t, r1);
        }
        assertThat(holdRows(r2)).containsExactly("undone|matched|" + t.mainGid());
        assertThat(holdRows(r1)).containsExactly("undone|matched|" + t.mainGid(), "held|matched|" + t.mainGid(),
            "held|matched|" + t.mainGid());
        verify(writes, times(2)).returnCancel(anyString(), anyString(), anyString());
        verify(holdWrites).returnCreateWithExchange(anyString(), anyString(), eq(o.gid()), any(),
            argThat(l -> l.size() == 2), argThat(l -> l.size() == 2));
        assertThat(pg.queryForObject("SELECT shopify_sync_status FROM return_requests WHERE id = ?", String.class, r1))
            .isEqualTo("created");
    }

    @Test
    void l1_lookupExchange_handedOverAtCreate_heldThenFulfilledWithTracking_step5aSkipped() throws Exception {
        T t = tenant(true, true);
        O o = delivered(t, "#9111");
        String spare = stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        @SuppressWarnings("unchecked")
        ResponseEntity<Object> created = post(t.ownerToken(), "/api/v1/pieces/" + pieceId(spare) + "/exchange", Map.of(
            "orderId", o.id().toString(), "returningPieceId", pieceId(o.piece()),
            "carrier", "Aramex", "outboundTrackingNumber", "AR-LK-9111"));
        assertThat(created.getStatusCode().value()).as(String.valueOf(created.getBody())).isEqualTo(201);
        UUID rr = UUID.fromString((String) ((Map<String, Object>) created.getBody()).get("requestId"));
        assertThat(pg.queryForObject("SELECT shopify_exchange_hold FROM return_requests WHERE id = ?", Boolean.class, rr)).isTrue();
        awaitClaim(spare);
        assertThat(pg.queryForList("SELECT status || ':' || COALESCE(skip_reason, '') FROM shopify_inventory_adjustments " +
            "WHERE trigger_type = 'exchange_dispatch' AND trigger_id = ?", String.class, pieceId(spare)))
            .as("held before Shopify has the line: Step 5a still skipped").containsExactly("skipped:shopify_exchange_line");

        sync(t, rr);
        verify(holdWrites, times(1)).returnCreateWithExchange(anyString(), anyString(), eq(o.gid()), any(), anyList(), anyList());
        verify(holdWrites, times(1)).fulfillmentOrderMove(anyString(), anyString(), anyString(), eq(t.mainGid()));
        verify(holdWrites, times(1)).fulfillmentCreate(anyString(), anyString(), anyString(), eq("Aramex"), eq("AR-LK-9111"));
        assertThat(pg.queryForObject("SELECT state || '|' || tracking_number FROM shopify_exchange_holds WHERE request_id = ?",
            String.class, rr)).isEqualTo("fulfilled|AR-LK-9111");
        verify(shopifyGateway, never()).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), anyInt(),
            anyString(), anyString());
        sync(t, rr);
        verify(holdWrites, times(1)).fulfillmentCreate(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void l2_lookupExchange_switchOff_today() throws Exception {
        T t = tenant(false, true);
        when(writes.returnCreate(anyString(), anyString(), anyString(), any(), anyList()))
            .thenAnswer(i -> shopify.create(i.getArgument(2), i.getArgument(4), List.of()));
        O o = delivered(t, "#9112");
        String spare = stockPiece(t, t.l());
        assertThat(post(t.ownerToken(), "/api/v1/pieces/" + pieceId(spare) + "/exchange", Map.of(
            "orderId", o.id().toString(), "returningPieceId", pieceId(o.piece()))).getStatusCode().value()).isEqualTo(201);
        UUID rr = pg.queryForObject("SELECT id FROM return_requests WHERE order_id = ?", UUID.class, o.id());
        assertThat(pg.queryForObject("SELECT shopify_exchange_hold FROM return_requests WHERE id = ?", Boolean.class, rr)).isFalse();
        sync(t, rr);
        verifyNoInteractions(holdWrites);
        verify(writes, times(1)).returnCreate(anyString(), anyString(), eq(o.gid()), any(), anyList());
    }

    @Test
    void w1_drawerWarnings_priceUnmatched_staleBalance_processedNoRefund() {
        T t = tenant(true, true);
        O o = delivered(t, "#9113");
        stockPiece(t, t.l());
        pg.update("UPDATE order_items SET raw = '{\"paid_unit_price\": \"500.00\"}'::jsonb WHERE order_id = ?", o.id());
        pg.update("UPDATE orders SET raw = '{\"financial_status\": \"paid\"}'::jsonb WHERE id = ?", o.id());
        shopify.prices.put(t.lGid(), new BigDecimal("400.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        String drawer = String.valueOf(get(t.ownerToken(), "/api/v1/return-requests/" + rr).getBody());
        assertThat(drawer).contains("code=price_unmatched, amount=100.00").doesNotContain("stale_balance");

        post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/approve", null);
        UUID item = pg.queryForObject("SELECT id FROM return_request_items WHERE request_id = ?", UUID.class, rr);
        pg.update("INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, request_item_id, status, done_at) " +
            "VALUES (?, ?, 'process', ?, ?, 'applied', now())", t.id(), rr, "w1:" + item, item);
        assertThat(post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/close", Map.of("reason", "no_refund"))
            .getStatusCode().value()).isEqualTo(204);
        sync(t, rr);
        sync(t, rr);
        assertThat(holdRows(rr)).containsExactly("undone|unmatched|" + t.mainGid());
        drawer = String.valueOf(get(t.ownerToken(), "/api/v1/return-requests/" + rr).getBody());
        assertThat(drawer).contains("code=stale_balance, amount=400.00").contains("code=processed_no_refund")
            .contains("code=price_unmatched");
    }

    @Test
    void f2_ambiguousFulfil_neverResent_settledByReading() throws Exception {
        T t = tenant(true, true);
        O o = delivered(t, "#9114");
        String spare = stockPiece(t, t.l());
        shopify.prices.put(t.lGid(), new BigDecimal("500.00"));
        shopify.prices.put(o.lineGid(), new BigDecimal("500.00"));
        UUID rr = submit(t, o);
        sync(t, rr);
        post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/approve", null);
        UUID replacement = pg.queryForObject("SELECT replacement_order_id FROM return_requests WHERE id = ?", UUID.class, rr);
        post(t.ownerToken(), "/api/v1/return-requests/" + rr + "/manual-courier",
            Map.of("carrier", "Aramex", "outboundTrackingNumber", "AR-OUT-9114"));
        // Shopify times out on the fulfil — it did NOT land (the fake changes nothing).
        doReturn(new ReturnsWriteResponse(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null, "timeout", List.of()))
            .when(holdWrites).fulfillmentCreate(anyString(), anyString(), anyString(), any(), any());
        packAndHandOver(t, replacement, spare, "AR-OUT-9114");
        awaitClaim(spare);
        for (int i = 0; i < 4; i++) sync(t, rr);
        verify(holdWrites, times(1)).fulfillmentCreate(anyString(), anyString(), anyString(), any(), any());
        assertThat(pg.queryForList("SELECT status FROM shopify_return_actions WHERE request_id = ? AND action = 'fulfil'",
            String.class, rr)).allMatch(st -> !st.equals("applied") && !st.equals("pending")).isNotEmpty();
        assertThat(pg.queryForObject("SELECT state FROM shopify_exchange_holds WHERE request_id = ?", String.class, rr))
            .isNotEqualTo("fulfilled");
    }

    // ── Shopify model ────────────────────────────────────────────────────────────────────────────

    final class FakeShopify {
        final Map<String, BigDecimal> prices = new HashMap<>();
        final Map<String, List<ShopifyReturnsWriteGateway.Returnable>> returnable = new HashMap<>();
        final Map<String, ObjectNode> returns = new HashMap<>();
        ObjectNode last;

        ObjectNode read(String returnGid) {
            ObjectNode r = returns.get(returnGid);
            return r == null ? null : r.deepCopy();
        }

        ReturnsWriteResponse ok(String field, ObjectNode payload) {
            payload.putArray("userErrors");
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.OK, payload, null, null, List.of());
        }

        ReturnsWriteResponse create(String orderGid, List<ShopifyReturnsWriteGateway.CreateLine> lines,
                                    List<ShopifyExchangeHoldGateway.ExchangeLineIn> xs) {
            long n = IDS.incrementAndGet();
            ObjectNode ret = mapper.createObjectNode().put("id", "gid://shopify/Return/" + n).put("name", "#R" + n).put("status", "OPEN");
            ObjectNode order = ret.putObject("order").put("id", orderGid);
            order.putObject("fulfillmentOrders").putArray("nodes");
            ArrayNode rl = ret.putObject("returnLineItems").putArray("nodes");
            ret.putObject("reverseFulfillmentOrders").putArray("nodes");
            for (ShopifyReturnsWriteGateway.CreateLine l : lines) {
                String lineItem = returnable.get(orderGid).stream()
                    .filter(r -> r.fulfillmentLineItemGid().equals(l.fulfillmentLineItemGid())).findFirst().orElseThrow().lineItemGid();
                ObjectNode node = rl.addObject().put("id", "gid://shopify/ReturnLineItem/" + IDS.incrementAndGet())
                    .put("quantity", l.quantity()).put("processedQuantity", 0).put("returnReasonNote", l.note());
                node.putObject("fulfillmentLineItem").put("id", l.fulfillmentLineItemGid()).putObject("lineItem").put("id", lineItem);
            }
            ArrayNode xl = ret.putObject("exchangeLineItems").putArray("nodes");
            for (ShopifyExchangeHoldGateway.ExchangeLineIn x : xs) {
                ObjectNode node = xl.addObject().put("id", "gid://shopify/ExchangeLineItem/" + IDS.incrementAndGet())
                    .put("quantity", x.quantity()).put("processedQuantity", 0);
                node.putObject("variant").put("id", x.variantGid());
                node.putArray("lineItems");
                BigDecimal unit = prices.get(x.variantGid()).subtract(x.discount() == null ? BigDecimal.ZERO : x.discount());
                node.put("_unit", unit.toPlainString());
            }
            returns.put(ret.path("id").asText(), ret);
            last = ret;
            ObjectNode p = mapper.createObjectNode();
            p.set("return", ret.deepCopy());
            return ok("returnCreate", p);
        }

        ReturnsWriteResponse process(String returnGid) {
            ObjectNode ret = returns.get(returnGid);
            ArrayNode fos = (ArrayNode) ret.path("order").path("fulfillmentOrders").path("nodes");
            for (JsonNode xn : ret.path("exchangeLineItems").path("nodes")) {
                ObjectNode x = (ObjectNode) xn;
                if (x.path("processedQuantity").asInt() > 0) continue;
                x.put("processedQuantity", x.path("quantity").asInt());
                String line = "gid://shopify/LineItem/" + IDS.incrementAndGet();
                ObjectNode li = ((ArrayNode) x.path("lineItems")).addObject().put("id", line).put("currentQuantity", 1);
                li.putObject("discountedUnitPriceAfterAllDiscountsSet").putObject("shopMoney").put("amount", x.path("_unit").asText());
                ObjectNode fo = fos.addObject().put("id", "gid://shopify/FulfillmentOrder/" + IDS.incrementAndGet()).put("status", "ON_HOLD");
                fo.putObject("assignedLocation").putObject("location").put("id", OTHER_LOCATION);
                fo.putArray("fulfillmentHolds").addObject().put("id", "gid://shopify/FulfillmentHold/" + IDS.incrementAndGet())
                    .put("handle", "").put("reason", "AWAITING_PAYMENT");
                ObjectNode fl = ((ArrayNode) fo.putObject("lineItems").putArray("nodes")).addObject()
                    .put("id", "gid://shopify/FulfillmentOrderLineItem/" + IDS.incrementAndGet()).put("remainingQuantity", 1);
                fl.putObject("lineItem").put("id", line);
            }
            ObjectNode p = mapper.createObjectNode();
            p.putObject("return").put("id", returnGid).put("status", "OPEN");
            return ok("returnProcess", p);
        }

        ObjectNode fo(String id) {
            for (ObjectNode r : returns.values()) {
                for (JsonNode f : r.path("order").path("fulfillmentOrders").path("nodes")) {
                    if (id.equals(f.path("id").asText())) return (ObjectNode) f;
                }
            }
            throw new AssertionError("no FO " + id);
        }

        ReturnsWriteResponse move(String foGid, String location) {
            ObjectNode f = fo(foGid);
            f.put("id", "gid://shopify/FulfillmentOrder/" + IDS.incrementAndGet());   // Shopify may answer with a new FO
            ((ObjectNode) f.path("assignedLocation").path("location")).put("id", location);
            ObjectNode p = mapper.createObjectNode();
            p.putObject("movedFulfillmentOrder").put("id", f.path("id").asText());
            return ok("fulfillmentOrderMove", p);
        }

        ReturnsWriteResponse hold(String foGid) {
            String id = "gid://shopify/FulfillmentHold/" + IDS.incrementAndGet();
            ((ArrayNode) fo(foGid).path("fulfillmentHolds")).addObject().put("id", id).put("handle", "traced-exchange").put("reason", "OTHER");
            ObjectNode p = mapper.createObjectNode();
            p.putObject("fulfillmentHold").put("id", id).put("handle", "traced-exchange");
            return ok("fulfillmentOrderHold", p);
        }

        void addForeignHold() {
            for (JsonNode f : last.path("order").path("fulfillmentOrders").path("nodes")) {
                ((ArrayNode) f.path("fulfillmentHolds")).addObject().put("id", "gid://shopify/FulfillmentHold/" + IDS.incrementAndGet())
                    .put("handle", "someone-else").put("reason", "INCORRECT_ADDRESS");
            }
        }

        ReturnsWriteResponse release(String foGid, List<String> ids) {
            ArrayNode holds = (ArrayNode) fo(foGid).path("fulfillmentHolds");
            for (int i = holds.size() - 1; i >= 0; i--) if (ids.contains(holds.get(i).path("id").asText())) holds.remove(i);
            ObjectNode p = mapper.createObjectNode();
            p.putObject("fulfillmentOrder").put("id", foGid);
            return ok("fulfillmentOrderReleaseHold", p);
        }

        ReturnsWriteResponse fulfil(String foGid) {
            ObjectNode f = fo(foGid);
            if (!f.path("fulfillmentHolds").isEmpty()) {
                return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.DEFINITE, null, null, "userErrors", List.of("HELD"));
            }
            f.put("status", "CLOSED");
            for (JsonNode l : f.path("lineItems").path("nodes")) ((ObjectNode) l).put("remainingQuantity", 0);
            ObjectNode p = mapper.createObjectNode();
            p.putObject("fulfillment").put("id", "gid://shopify/Fulfillment/" + IDS.incrementAndGet()).put("status", "SUCCESS");
            return ok("fulfillmentCreate", p);
        }

        ReturnsWriteResponse cancelLine(String lineGid) {
            for (ObjectNode r : returns.values()) {
                for (JsonNode x : r.path("exchangeLineItems").path("nodes")) {
                    for (JsonNode li : x.path("lineItems")) if (lineGid.equals(li.path("id").asText())) ((ObjectNode) li).put("currentQuantity", 0);
                }
                for (JsonNode f : r.path("order").path("fulfillmentOrders").path("nodes")) {
                    for (JsonNode l : f.path("lineItems").path("nodes")) {
                        if (lineGid.equals(l.path("lineItem").path("id").asText())) {
                            ((ObjectNode) l).put("remainingQuantity", 0);
                            ((ObjectNode) f).put("status", "CLOSED");
                        }
                    }
                }
            }
            ObjectNode p = mapper.createObjectNode();
            p.putObject("refund").put("id", "gid://shopify/Refund/" + IDS.incrementAndGet());
            return ok("refundCreate", p);
        }

        ReturnsWriteResponse end(String returnGid, String status) {
            ObjectNode r = returns.get(returnGid);
            if (r != null) r.put("status", status);
            ObjectNode p = mapper.createObjectNode();
            p.putObject("return").put("id", returnGid).put("status", status);
            return ok("returnEnd", p);
        }

        String orderLineOf(String variantGid) {
            for (ObjectNode r : returns.values()) {
                for (JsonNode x : r.path("exchangeLineItems").path("nodes")) {
                    if (variantGid.equals(x.path("variant").path("id").asText()) && !x.path("lineItems").isEmpty()) {
                        return x.path("lineItems").get(0).path("id").asText();
                    }
                }
            }
            return "none";
        }
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

    T tenant(boolean holdOn, boolean scopes) {
        UUID id = TENANTS.get(NEXT.getAndIncrement());
        int n = NEXT.get();
        UUID store = UUID.randomUUID(), location = UUID.randomUUID();
        String slug = "r4h-" + n;
        String mainGid = "gid://shopify/Location/" + (6000 + n);
        pg.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled, portal_exchanges_enabled, portal_exchanges_since, " +
            "    generic_courier_enabled, portal_generic_returns_enabled, portal_generic_returns_since, " +
            "    shopify_returns_sync_enabled, shopify_returns_sync_since, shopify_exchange_hold_enabled, shopify_exchange_hold_since) " +
            "VALUES (?, ?, ?, true, true, now() - interval '1 day', true, true, now() - interval '1 day', " +
            "        true, now() - interval '1 day', ?, CASE WHEN ? THEN now() - interval '1 day' END)",
            id, "R4h " + n, slug, holdOn, holdOn);
        String s = "read_orders,write_inventory,read_products,write_returns,read_returns" +
            (scopes ? ",write_orders,write_merchant_managed_fulfillment_orders" : "");
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, connection_type, returns_access, " +
            "access_token_scopes, import_status) VALUES (?, ?, 'shopify', ?, 'connected', 'oauth', 'granted', ?, 'idle')",
            store, id, slug + ".myshopify.com", s);
        pg.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment, shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'Main', true, ?, 'linked')", location, id, mainGid);
        UUID owner = user(id, "owner"), worker = user(id, "worker");
        UUID product = pg.queryForObject("INSERT INTO products (tenant_id, store_id, external_id, title, status) " +
            "VALUES (?, ?, ?, 'Linen Shirt', 'active') RETURNING id", UUID.class, id, store, "gid://shopify/Product/" + IDS.incrementAndGet());
        String mGid = "gid://shopify/ProductVariant/" + IDS.incrementAndGet(), lGid = "gid://shopify/ProductVariant/" + IDS.incrementAndGet();
        UUID m = pg.queryForObject("INSERT INTO variants (tenant_id, product_id, external_id, sku, title) " +
            "VALUES (?, ?, ?, ?, 'Sand / M') RETURNING id", UUID.class, id, product, mGid, "SH-M-" + n);
        UUID l = pg.queryForObject("INSERT INTO variants (tenant_id, product_id, external_id, sku, title) " +
            "VALUES (?, ?, ?, ?, 'Sand / L') RETURNING id", UUID.class, id, product, lGid, "SH-L-" + n);
        return new T(id, slug, store, location, mainGid, m, l, mGid, lGid, owner, worker, jwt.issueAccessToken(owner, id, "owner"));
    }

    UUID user(UUID tenant, String role) {
        return pg.queryForObject("INSERT INTO users (tenant_id, name, email, password_hash, role, active) " +
            "VALUES (?, ?, ?, 'x', ?::user_role, true) RETURNING id",
            UUID.class, tenant, role, role + "-" + UUID.randomUUID() + "@test.com", role);
    }

    /** A Shopify order (one line, size M) whose generic forward leg was delivered two days ago. */
    O delivered(T t, String number) {
        String phone = "0104444" + number.substring(1);
        String gid = "gid://shopify/Order/" + IDS.incrementAndGet();
        String lineGid = "gid://shopify/LineItem/" + IDS.incrementAndGet();
        UUID order = pg.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, customer_name, customer_phone, cod_amount, " +
            "    payment_method, placed_at, shopify_address) VALUES (?, ?, ?, ?, 'delivered', 'Youssef Adel', ?, 900, 'cod', " +
            "    now() - interval '8 days', '{\"address1\": \"5 Tahrir St\", \"city\": \"Cairo\"}'::jsonb) RETURNING id",
            UUID.class, t.id(), t.store(), gid, number, phone);
        UUID item = pg.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id) " +
            "VALUES (?, ?, ?, 1, ?) RETURNING id", UUID.class, t.id(), order, t.m(), lineGid);
        String piece = piece(t, t.m(), "delivered", order);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed'::allocation_status)",
            t.id(), item, pieceId(piece));
        UUID leg = pg.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, tracking_key, carrier_name, internal_state, " +
            "    shipment_leg, source, handed_over_at, delivered_at, created_at) " +
            "VALUES (?, ?, 'generic', ?, ?, 'Aramex', 'delivered', 'forward', 'shopify_fulfillment', now() - interval '6 days', " +
            "    now() - interval '2 days', now() - interval '7 days') RETURNING id",
            UUID.class, t.id(), order, "AR-" + number.substring(1), "AR" + number.substring(1));
        pg.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, occurred_at, source) " +
            "VALUES (?, ?, 'with_courier', now() - interval '6 days', 'pickup_scan'), (?, ?, 'delivered', now() - interval '2 days', 'manual')",
            t.id(), leg, t.id(), leg);
        shopify.returnable.put(gid, List.of(new ShopifyReturnsWriteGateway.Returnable(
            "gid://shopify/FulfillmentLineItem/" + IDS.incrementAndGet(), lineGid, 1, java.time.Instant.now().minusSeconds(600_000))));
        return new O(order, number, phone, piece, gid, lineGid);
    }

    String piece(T t, UUID variant, String status, UUID order) {
        String id = UlidGenerator.generate();
        String code = "P" + String.format("%06d", Math.floorMod(id.hashCode(), 999_999) + 1);
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, current_location_id, " +
            "    last_event_at, last_user_id) VALUES (?, ?, ?, ?, ?, ?::piece_status, ?, ?, now(), ?)",
            id, t.id(), variant, "PC-" + id, code, status, order, order == null ? t.location() : null, t.worker());
        pg.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, actor_user_id, from_status, to_status) " +
            "VALUES (?, ?, 'received', ?, NULL, 'available'::piece_status)", t.id(), id, t.worker());
        return code;
    }

    String stockPiece(T t, UUID variant) { return piece(t, variant, "available", null); }

    String pieceId(String code) {
        return pg.queryForObject("SELECT id FROM pieces WHERE short_code = ?", String.class, code);
    }

    /** The customer asks for size L instead of M — lookup and submit over HTTP, as the portal does. */
    @SuppressWarnings("rawtypes")
    UUID submit(T t, O o) { return submit(t, o, t.m(), t.l()); }

    @SuppressWarnings("rawtypes")
    UUID submit(T t, O o, UUID from, UUID to) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> l = rest.exchange(base() + "/api/v1/portal/" + t.slug() + "/lookup", HttpMethod.POST,
            new HttpEntity<>(Map.of("orderNumber", o.number().substring(1), "phone", o.phone()), h), Map.class);
        assertThat(l.getStatusCode().value()).as(String.valueOf(l.getBody())).isEqualTo(200);
        h.setBearerAuth((String) l.getBody().get("token"));
        Map<String, Object> body = new HashMap<>();
        body.put("lines", List.of(Map.of("variantId", from.toString(), "quantity", 1, "reasonCode", "wrong_size")));
        body.put("mode", "exchange");
        body.put("replacementVariantId", to.toString());
        body.put("refundFallbackOk", false);
        ResponseEntity<Map> s;
        try {
            s = rest.exchange(base() + "/api/v1/portal/" + t.slug() + "/requests", HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), h), Map.class);
        } catch (Exception e) { throw new RuntimeException(e); }
        assertThat(s.getStatusCode().value()).as(String.valueOf(s.getBody())).isEqualTo(201);
        return pg.queryForObject("SELECT id FROM return_requests WHERE order_id = ? ORDER BY created_at DESC LIMIT 1", UUID.class, o.id());
    }

    void sync(T t, UUID rr) { syncJob.sync(rr, t.id()); }

    List<String> holdRows(UUID rr) {
        return pg.queryForList("SELECT state || '|' || COALESCE(price_status, '') || '|' || COALESCE(fo_location_gid, '') " +
            "FROM shopify_exchange_holds WHERE request_id = ? ORDER BY created_at", String.class, rr);
    }

    int committed(T t, UUID variant) {
        return TenantContext.runAs(t.id(), () -> new TransactionTemplate(txm).execute(st -> {
            VariantStockService s = new VariantStockService(appJdbc);
            return (int) s.forVariant(s.computeAll(), variant).committed();
        }));
    }

    void packAndHandOver(T t, UUID order, String piece, String waybill) {
        TenantContext.set(t.id());
        assertThat(fulfill.scan(order, piece, t.worker()).success()).isTrue();
        fulfill.complete(order, t.worker());
        UUID pickup = pickups.openSession(t.id(), t.worker(), LocalDate.now(), null, null);
        assertThat(pickups.scan(t.id(), pickup, t.worker(), waybill).outcome()).isEqualTo(PickupSessionService.ScanOutcome.ACCEPTED);
        pickups.closeSession(t.id(), pickup, t.worker());
        TenantContext.clear();
    }

    void awaitClaim(String piece) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Integer done = pg.queryForObject("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE trigger_type = 'exchange_dispatch' " +
                "AND trigger_id = ? AND status <> 'pending'", Integer.class, pieceId(piece));
            if (done != null && done >= 1) {
                Thread.sleep(200);   // the after-commit dispatch nudge runs right after the claim
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("timed out waiting for the exchange_dispatch claim of " + piece);
    }

    /** The (tenant, request) of every ShopifyReturnSyncJob enqueued so far. */
    List<UUID[]> syncJobs() {
        List<UUID[]> out = new ArrayList<>();
        for (Invocation i : mockingDetails(jobScheduler).getInvocations()) {
            if (!i.getMethod().getName().equals("enqueue")) continue;
            for (Object arg : i.getArguments()) {
                if (!(arg instanceof IocJobLambda<?> lambda)) continue;
                ShopifyReturnSyncJob probe = mock(ShopifyReturnSyncJob.class);
                try {
                    @SuppressWarnings("unchecked") IocJobLambda<ShopifyReturnSyncJob> l = (IocJobLambda<ShopifyReturnSyncJob>) lambda;
                    l.accept(probe);
                } catch (ClassCastException notOurs) {
                    continue;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                for (Invocation p : mockingDetails(probe).getInvocations()) out.add(new UUID[] { p.getArgument(1), p.getArgument(0) });
            }
        }
        return out;
    }

    String base() { return "http://localhost:" + port; }

    ResponseEntity<Object> get(String token, String path) { return exchange(token, HttpMethod.GET, path, null); }

    ResponseEntity<Object> post(String token, String path, Object body) { return exchange(token, HttpMethod.POST, path, body); }

    ResponseEntity<Object> exchange(String token, HttpMethod method, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(base() + path, method, new HttpEntity<>(body, h), Object.class);
    }
}
