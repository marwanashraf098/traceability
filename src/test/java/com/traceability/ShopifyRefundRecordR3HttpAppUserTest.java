package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ReturnsWriteResponse;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyReturnsGateway;
import com.traceability.integrations.shopify.ShopifyReturnsWriteGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.UlidGenerator;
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
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Returns → Shopify R3 (2026-12-07) — the refund record over the REAL HTTP path, the WHOLE app on app_user + RLS
 * (fixture copied from ShopifyReturnEndR2HttpAppUserTest).
 *
 *   h1  COD: the app's own job records the refund (claim row with return_refund_id / amount / refund gid under RLS),
 *       then closes; the drawer shows it recorded
 *   h2  card-paid: skipped, the drawer offers "I recorded it in Shopify"; POST …/refund-recorded: worker 403, tenant B
 *       404 (A's row unchanged), owner 204 → resolved + audit row with the actor + the sync enqueued; again → 409
 *   h3  V286: an action 'refund' needs its return_refunds row and only 'refund' may carry one; the action CHECK
 *       still refuses anything else
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyRefundRecordR3HttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static {
        POSTGRES.start();
        // Migrations grant to app_user; the role must exist with a password before the app connects as it.
        try (var c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static final UUID TENANT_A = UUID.fromString("5a310000-0000-4000-8000-0000000000a1");
    static final UUID TENANT_B = UUID.fromString("5a310000-0000-4000-8000-0000000000b2");
    static final UUID TENANT_OFF = UUID.fromString("5a310000-0000-4000-8000-0000000000c3");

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
        r.add("traced.shopify-returns-sync.tenants", () -> TENANT_A + "," + TENANT_B);
    }

    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper mapper;
    @Autowired ShopifyReturnSyncJob syncJob;
    @Autowired JdbcTemplate appJdbc;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean ShopifyReturnsGateway reads;
    @MockBean ShopifyReturnsWriteGateway writes;

    /** Fixtures and assertions only — postgres, outside the app. The app itself never uses this connection. */
    JdbcTemplate pg;

    static final AtomicLong IDS = new AtomicLong(62_000_000_000L);
    final Map<String, List<ShopifyReturnsWriteGateway.Returnable>> returnable = new HashMap<>();
    final Map<String, ObjectNode> returns = new HashMap<>();
    Shop a, b, off;

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        a = new Shop(TENANT_A, "a");
        b = new Shop(TENANT_B, "b");
        off = new Shop(TENANT_OFF, "off");
    }

    @BeforeEach
    void stubs() {
        reset(shopifyGateway, tokenProvider, jobScheduler, bostaV2, reads, writes);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        when(reads.fetchFallbackReturnReasonId(anyString(), anyString())).thenReturn("gid://shopify/ReturnReasonDefinition/1");
        when(writes.returnableFulfillments(anyString(), anyString(), anyString())).thenAnswer(i ->
            new ShopifyReturnsWriteGateway.Returnables(returnable.getOrDefault(i.getArgument(2, String.class), List.of()), false));
        when(writes.returnCreate(anyString(), anyString(), anyString(), any(), anyList())).thenAnswer(i -> {
            String orderGid = i.getArgument(2);
            List<ShopifyReturnsWriteGateway.CreateLine> lines = i.getArgument(4);
            long n = IDS.incrementAndGet();
            ObjectNode ret = mapper.createObjectNode().put("id", "gid://shopify/Return/" + n).put("name", "#X-R" + n)
                .put("status", "OPEN");
            ret.putObject("order").put("id", orderGid);
            ArrayNode ln = ret.putObject("returnLineItems").putArray("nodes");
            ret.putObject("reverseFulfillmentOrders").putArray("nodes");
            for (ShopifyReturnsWriteGateway.CreateLine l : lines) {
                String lineItem = returnable.get(orderGid).stream()
                    .filter(r -> r.fulfillmentLineItemGid().equals(l.fulfillmentLineItemGid())).findFirst().orElseThrow().lineItemGid();
                ObjectNode node = ln.addObject().put("id", "gid://shopify/ReturnLineItem/" + n).put("quantity", l.quantity())
                    .put("processedQuantity", 0).put("returnReasonNote", l.note());
                node.putObject("fulfillmentLineItem").put("id", l.fulfillmentLineItemGid()).putObject("lineItem").put("id", lineItem);
            }
            returns.put(ret.path("id").asText(), ret);
            ObjectNode p = mapper.createObjectNode();
            p.set("return", ret.deepCopy());
            p.putArray("userErrors");
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.OK, p, null, null, List.of());
        });
        when(reads.fetchReturn(anyString(), anyString(), anyString())).thenAnswer(i -> {
            ObjectNode r = returns.get(i.getArgument(2, String.class));
            return r == null ? null : r.deepCopy();
        });
        // R2: process / close / cancel on the fake return (an answer queued in closeAnswers / cancelAnswers wins).
        closeAnswers.clear();
        cancelAnswers.clear();
        when(writes.returnProcessNotRestocked(anyString(), anyString(), anyString(), anyString(), any(), anyInt(), any()))
            .thenAnswer(i -> {
                ObjectNode r = returns.get(i.getArgument(2, String.class));
                for (var l : r.path("returnLineItems").path("nodes")) {
                    if (l.path("id").asText().equals(i.getArgument(3))) {
                        ((ObjectNode) l).put("processedQuantity", l.path("processedQuantity").asInt() + 1);
                    }
                }
                return okEmpty();
            });
        when(writes.returnClose(anyString(), anyString(), anyString())).thenAnswer(i -> {
            ReturnsWriteResponse ans = closeAnswers.poll();
            if (ans == null) { returns.get(i.getArgument(2, String.class)).put("status", "CLOSED"); return okEmpty(); }
            return ans;
        });
        when(writes.returnCancel(anyString(), anyString(), anyString())).thenAnswer(i -> {
            ReturnsWriteResponse ans = cancelAnswers.poll();
            if (ans == null) { returns.get(i.getArgument(2, String.class)).put("status", "CANCELED"); return okEmpty(); }
            return ans;
        });
    }

    final Deque<ReturnsWriteResponse> closeAnswers = new ArrayDeque<>();
    final Deque<ReturnsWriteResponse> cancelAnswers = new ArrayDeque<>();

    ReturnsWriteResponse okEmpty() {
        ObjectNode p = mapper.createObjectNode();
        p.putArray("userErrors");
        return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.OK, p, null, null, List.of());
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── fixture ────────────────────────────────────────────────────────────────────────────────

    class Shop {
        final UUID tenant, store = UUID.randomUUID(), product, variant, owner;
        final String ownerToken, domain;

        Shop(UUID tenant, String tag) {
            this.tenant = tenant;
            this.domain = "r3h-" + tag + ".myshopify.com";
            pg.update("INSERT INTO tenants (id, name, portal_slug, shopify_returns_sync_enabled, shopify_returns_sync_since) " +
                "VALUES (?, ?, ?, true, now() - interval '1 day')", tenant, "R3h " + tag, "r3h-" + tag);
            pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, connection_type, returns_access, " +
                "access_token_scopes, import_status) VALUES (?, ?, 'shopify', ?, 'connected', 'oauth', 'granted', " +
                "'read_orders,write_orders,write_inventory,read_products,write_returns,read_returns', 'idle')", store, tenant, domain);
            owner = pg.queryForObject("INSERT INTO users (tenant_id, name, email, password_hash, role, active) " +
                "VALUES (?, 'owner', ?, 'x', 'owner'::user_role, true) RETURNING id",
                UUID.class, tenant, "owner-" + UUID.randomUUID() + "@test.com");
            product = pg.queryForObject("INSERT INTO products (tenant_id, store_id, external_id, title, status) " +
                "VALUES (?, ?, ?, 'Linen Shirt', 'active') RETURNING id", UUID.class, tenant, store,
                "gid://shopify/Product/" + IDS.incrementAndGet());
            long n = IDS.incrementAndGet();
            variant = pg.queryForObject("INSERT INTO variants (tenant_id, product_id, external_id, sku, title, " +
                "    shopify_inventory_item_id) VALUES (?, ?, ?, ?, 'White / M', ?) RETURNING id", UUID.class, tenant, product,
                "gid://shopify/ProductVariant/" + n, "LS-" + n, "gid://shopify/InventoryItem/" + n);
            ownerToken = jwt.issueAccessToken(owner, tenant, "owner");
        }
    }

    /**
     * An approved refund request (decided after switch-on) for a delivered Shopify order whose line Shopify can
     * return, with the given Shopify sync state.
     */
    UUID request(Shop s, String syncStatus, int attempts, String error) {
        String gid = "gid://shopify/Order/" + IDS.incrementAndGet();
        String lineGid = "gid://shopify/LineItem/" + IDS.incrementAndGet();
        String fli = "gid://shopify/FulfillmentLineItem/" + IDS.incrementAndGet();
        UUID order = pg.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, customer_name, customer_phone, cod_amount, " +
            "    payment_method, placed_at) VALUES (?, ?, ?, ?, 'delivered', 'Mona Adel', '01012345678', 900, 'cod', " +
            "    now() - interval '8 days') RETURNING id",
            UUID.class, s.tenant, s.store, gid, "#" + (IDS.incrementAndGet() % 100000));
        UUID item = pg.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id) " +
            "VALUES (?, ?, ?, 1, ?) RETURNING id", UUID.class, s.tenant, order, s.variant, lineGid);
        String piece = UlidGenerator.generate();
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, " +
            "    last_event_at, last_user_id) VALUES (?, ?, ?, ?, ?, 'delivered'::piece_status, ?, now(), ?)",
            piece, s.tenant, s.variant, "PC-" + piece, "P" + String.format("%06d", Math.floorMod(piece.hashCode(), 999_999) + 1),
            order, s.owner);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed'::allocation_status)",
            s.tenant, item, piece);
        UUID rr = pg.queryForObject("INSERT INTO return_requests (tenant_id, order_id, type, status, reference, decided_at, " +
            "    shopify_sync_status, shopify_sync_attempts, shopify_sync_error) " +
            "VALUES (?, ?, 'refund', 'approved', ?, now(), ?, ?, ?) RETURNING id",
            UUID.class, s.tenant, order, reference(), syncStatus, attempts, error);
        pg.update("INSERT INTO return_request_items (tenant_id, request_id, piece_id, variant_id, reason_code) " +
            "VALUES (?, ?, ?, ?, 'wrong_size')", s.tenant, rr, piece, s.variant);
        returnable.put(gid, List.of(new ShopifyReturnsWriteGateway.Returnable(fli, lineGid, 1, Instant.parse("2026-11-01T10:00:00Z"))));
        return rr;
    }

    static String reference() {
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        StringBuilder sb = new StringBuilder("RR-");
        java.util.concurrent.ThreadLocalRandom rnd = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
        return sb.toString();
    }

    Map<String, Object> row(UUID rr) {
        return pg.queryForMap("SELECT shopify_sync_status, shopify_sync_attempts, shopify_sync_error, shopify_return_gid " +
            "FROM return_requests WHERE id = ?", rr);
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> post(String token, String path) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(null, h), Map.class);
    }

    /** The URL frontend/src/api.ts builds: `${BASE}/return-requests/${id}/shopify-sync/${action}`, BASE = /api/v1. */
    static String url(UUID rr, String action) {
        return "/api/v1/return-requests/" + rr + "/shopify-sync/" + action;
    }

    int calls(String method) {
        return (int) mockingDetails(writes).getInvocations().stream().filter(i -> i.getMethod().getName().equals(method)).count();
    }

    /** The (tenant, request) of every ShopifyReturnSyncJob enqueued so far. */
    List<UUID[]> syncJobsEnqueued() {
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
                for (Invocation p : mockingDetails(probe).getInvocations()) {
                    out.add(new UUID[] { p.getArgument(1), p.getArgument(0) });   // job.sync(requestId, tenantId)
                }
            }
        }
        return out;
    }

    // ── R2 helpers ─────────────────────────────────────────────────────────────────────────────

    /** Runs every sync job enqueued so far (the app's own bean, on app_user), then forgets them. */
    void runJobs() {
        List<UUID[]> jobs = syncJobsEnqueued();
        clearInvocations(jobScheduler);
        for (UUID[] j : jobs) syncJob.sync(j[1], j[0]);
    }

    void gradeAndEnd(UUID rr, String status) {
        pg.update("UPDATE return_request_items SET item_status = 'done', active = false, arrived_at = now(), done_at = now(), " +
            "arrived_condition = 'sellable' WHERE request_id = ?", rr);
        pg.update("UPDATE return_requests SET status = ?::return_request_status WHERE id = ?", status, rr);
    }

    void nothingBackAndClose(UUID rr) {
        pg.update("UPDATE return_request_items SET item_status = 'not_coming', active = false WHERE request_id = ?", rr);
        pg.update("UPDATE return_requests SET status = 'closed' WHERE id = ?", rr);
    }

    String action(UUID rr, String action) {
        List<String> s = pg.queryForList("SELECT status || COALESCE(':' || reason, '') FROM shopify_return_actions " +
            "WHERE request_id = ? AND action = ?", String.class, rr, action);
        return s.isEmpty() ? null : s.get(0);
    }

    /** A created request: the app's own job creates it in (fake) Shopify. */
    UUID createdRequest(Shop s) {
        UUID rr = request(s, null, 0, null);
        syncJob.sync(rr, s.tenant);
        assertThat(row(rr).get("shopify_sync_status")).isEqualTo("created");
        clearInvocations(jobScheduler);
        return rr;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    Map<String, Object> drawer(String token, UUID rr) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        ResponseEntity<Map> r = rest.exchange("/api/v1/return-requests/" + rr, HttpMethod.GET, new HttpEntity<>(h), Map.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return (Map<String, Object>) r.getBody().get("shopifySync");
    }

    String token(Shop s, String role) {
        UUID u = pg.queryForObject("INSERT INTO users (tenant_id, name, email, password_hash, role, active) " +
            "VALUES (?, ?, ?, 'x', ?::user_role, true) RETURNING id", UUID.class, s.tenant, role,
            role + "-" + UUID.randomUUID() + "@test.com", role);
        return jwt.issueAccessToken(u, s.tenant, role);
    }


    // ── R3 ─────────────────────────────────────────────────────────────────────────────────────

    final Map<String, List<ShopifyReturnsWriteGateway.PaymentTx>> txs = new HashMap<>();

    void payments() {
        when(writes.orderPaymentState(anyString(), anyString(), anyString())).thenAnswer(i ->
            new ShopifyReturnsWriteGateway.PaymentState(txs.getOrDefault(i.getArgument(2, String.class), List.of()), List.of()));
        when(writes.refundCreateRecord(anyString(), anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                anyString())).thenAnswer(i -> {
            ObjectNode p = mapper.createObjectNode();
            p.putObject("refund").put("id", "gid://shopify/Refund/" + IDS.incrementAndGet());
            p.putArray("userErrors");
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.OK, p, null, null, List.of());
        });
    }

    String orderGid(UUID rr) {
        return pg.queryForObject("SELECT o.external_id FROM return_requests r JOIN orders o ON o.id = r.order_id WHERE r.id = ?",
            String.class, rr);
    }

    UUID refundRow(Shop s, UUID rr, String amount) {
        return pg.queryForObject("INSERT INTO return_refunds (tenant_id, request_id, kind, method, amount, refunded_on, " +
            "recorded_by) VALUES (?, ?, 'refund', 'cash', ?, current_date, ?) RETURNING id", UUID.class,
            s.tenant, rr, new java.math.BigDecimal(amount), s.owner);
    }

    void pay(UUID rr, String gateway, boolean manual) {
        txs.put(orderGid(rr), List.of(new ShopifyReturnsWriteGateway.PaymentTx("gid://shopify/OrderTransaction/" +
            IDS.incrementAndGet(), "SALE", "SUCCESS", gateway, manual, new java.math.BigDecimal("900.00"), null)));
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> refunds(Map<String, Object> drawer) { return (List<Map<String, Object>>) drawer.get("refunds"); }

    @Test
    void h1_cod_recordedByTheAppsJob_asAppUser() {
        payments();
        UUID rr = createdRequest(a);
        pay(rr, "Cash on Delivery (COD)", true);
        gradeAndEnd(rr, "refunded");
        UUID f = refundRow(a, rr, "900.00");
        syncJob.sync(rr, a.tenant);
        assertThat(calls("refundCreateRecord")).isEqualTo(1);
        Map<String, Object> act = pg.queryForMap("SELECT status, return_refund_id, amount, shopify_refund_gid FROM " +
            "shopify_return_actions WHERE request_id = ? AND action = 'refund'", rr);
        assertThat(act.get("status")).isEqualTo("applied");
        assertThat(act.get("return_refund_id")).isEqualTo(f);
        assertThat((java.math.BigDecimal) act.get("amount")).isEqualByComparingTo("900");
        assertThat((String) act.get("shopify_refund_gid")).startsWith("gid://shopify/Refund/");
        assertThat(action(rr, "close")).isEqualTo("applied");
        assertThat(refunds(drawer(a.ownerToken, rr))).singleElement()
            .satisfies(x -> assertThat(x).containsEntry("state", "recorded"));
    }

    @Test
    void h2_card_skipped_button_ownerManagerOnly_ownTenantOnly() {
        payments();
        UUID rr = createdRequest(a);
        pay(rr, "shopify_payments", false);
        gradeAndEnd(rr, "refunded");
        refundRow(a, rr, "900.00");
        syncJob.sync(rr, a.tenant);
        assertThat(calls("refundCreateRecord")).isZero();
        assertThat(action(rr, "refund")).isEqualTo("skipped:not_manual_payment");
        Map<String, Object> d = drawer(a.ownerToken, rr);
        assertThat(d).containsEntry("canMarkRefundRecorded", true);
        assertThat(refunds(d)).singleElement().satisfies(x -> assertThat(x).containsEntry("state", "record_yourself_payment"));
        clearInvocations(jobScheduler);

        assertThat(post(token(a, "worker"), url(rr, "refund-recorded")).getStatusCode().value()).isEqualTo(403);
        assertThat(post(b.ownerToken, url(rr, "refund-recorded")).getStatusCode().value()).isEqualTo(404);
        assertThat(action(rr, "refund")).isEqualTo("skipped:not_manual_payment");

        assertThat(post(token(a, "manager"), url(rr, "refund-recorded")).getStatusCode().value()).isEqualTo(204);
        assertThat(action(rr, "refund")).isEqualTo("resolved:recorded_by_person");
        assertThat(pg.queryForObject("SELECT COUNT(*) FROM audit_log WHERE tenant_id = ? AND action = " +
            "'shopify_refund_recorded_by_person' AND target_id = ? AND actor_user_id IS NOT NULL", Integer.class,
            a.tenant, rr.toString())).isEqualTo(1);
        assertThat(syncJobsEnqueued()).anySatisfy(j -> assertThat(j[1]).isEqualTo(rr));
        assertThat(drawer(a.ownerToken, rr)).doesNotContainKey("refunds").doesNotContainKey("canMarkRefundRecorded");
        assertThat(post(a.ownerToken, url(rr, "refund-recorded")).getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void h3_v286_refundShape() {
        UUID rr = createdRequest(a);
        UUID f = refundRow(a, rr, "100.00");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pg.update("INSERT INTO shopify_return_actions (tenant_id, " +
            "request_id, action, unit_key, status) VALUES (?, ?, 'refund', 'x', 'pending')", a.tenant, rr))
            .hasMessageContaining("shopify_return_actions_refund_shape");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pg.update("INSERT INTO shopify_return_actions (tenant_id, " +
            "request_id, action, unit_key, status, return_refund_id) VALUES (?, ?, 'close', 'y', 'pending', ?)", a.tenant, rr, f))
            .hasMessageContaining("shopify_return_actions_refund_shape");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pg.update("INSERT INTO shopify_return_actions (tenant_id, " +
            "request_id, action, unit_key, status) VALUES (?, ?, 'restock', 'z', 'pending')", a.tenant, rr))
            .hasMessageContaining("shopify_return_actions_action_check");
        pg.update("INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, status, return_refund_id, " +
            "amount) VALUES (?, ?, 'refund', ?, 'pending', ?, 100)", a.tenant, rr, f.toString(), f);
    }
}
