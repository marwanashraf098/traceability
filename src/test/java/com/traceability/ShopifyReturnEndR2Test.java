package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.integrations.shopify.ReturnsWriteResponse;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyReturnsGateway;
import com.traceability.integrations.shopify.ShopifyReturnsWriteGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.ExceptionService;
import com.traceability.inventory.ShopifyReturnIntake;
import com.traceability.portal.ReturnRequestService;
import com.traceability.portal.ShopifyReturnSyncRollout;
import com.traceability.portal.ShopifyReturnSyncService;
import com.traceability.portal.ShopifyReturnSyncSettingsService;
import com.traceability.returncases.ShopifyReturnsView;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Returns → Shopify R2 (2026-12-06) — when a request ends in Traced, its Shopify return ends too. Same fake Shopify as
 * ShopifyReturnSyncTest (copied, not shared). The rule itself: portal.ShopifyReturnEndBlockersTest.
 *
 * <pre>
 *   t1  every end state → the right Shopify call: refunded (process + close), exchanged (process + close), closed with
 *       an item back but ungraded (process + close), closed nothing back (cancel), rest_not_coming nothing back
 *       (cancel), exchange_failed (cancel), Lookup cancel-exchange before anything came back (cancel); rejected and
 *       merged never get a return; ended before any create → skipped request_ended, no call
 *   t2  the end waits while an item is awaited / back ungraded: no close, no Shopify read; the drawer says
 *       endBlockers [item_pending]; after grading → process, then close, in that order
 *   g1  gap 1: needs_review with a return → "I checked it" → created (read-back accepted, event) → a later grading +
 *       end flow through the normal sync; without a return → resolved as before; a legacy 'resolved' with a return
 *       is re-armed by the sweep and ended
 *   g2  gap 2: a stuck close (unconfirmed) → drawer canRetryEnd → Try again re-reads Shopify: still OPEN → the action
 *       starts fresh, the job closes it ONCE; already CANCELED / CLOSED → only recorded, no call; out of automatic
 *       attempts → same; the read fails → 409 SHOPIFY_SYNC_UNREACHABLE, nothing changed; nothing stuck → unchanged
 *       ALREADY_CREATED refusal
 *   g3  gap 3: switch off after the create → the return is still processed and closed; a new approval while off
 *       creates nothing; an UNLISTED tenant holding a created return → sync, the sweep job and the drawer follow it
 *       to its end; its never-created request → nothing (golden)
 *   g4  gap 4: 50 requests whose end waits for a person don't starve a newer request — the sweep (cap 50) still
 *       creates it
 * </pre>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyReturnEndR2Test {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    static final UUID TENANT_A = UUID.fromString("5a2e0000-0000-4000-8000-0000000000a1");
    static final UUID TENANT_B = UUID.fromString("5a2e0000-0000-4000-8000-0000000000b2");
    static final UUID TENANT_OFF = UUID.fromString("5a2e0000-0000-4000-8000-0000000000c3");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.shopify-returns-sync.tenants", () -> TENANT_A + "," + TENANT_B);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired ShopifyReturnSyncService sync;
    @Autowired ShopifyReturnSyncSettingsService settings;
    @Autowired ShopifyReturnSyncRollout rollout;
    @Autowired ReturnRequestService requests;
    @Autowired ExceptionService exceptions;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyReturnsGateway reads;
    @MockBean ShopifyReturnsWriteGateway writes;

    JdbcTemplate appJdbc;
    DataSourceTransactionManager appTxm;
    FakeShopify shopify;

    static final AtomicLong IDS = new AtomicLong(58_000_000_000L);
    static final String ALERT = "shopify_return_sync_check";

    Shop a, b, off;

    @BeforeAll
    void setUp() {
        DataSource ds = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        appJdbc = new JdbcTemplate(ds);
        appTxm = new DataSourceTransactionManager(ds);
        a = new Shop(TENANT_A, "a");
        b = new Shop(TENANT_B, "b");
        off = new Shop(TENANT_OFF, "off");
    }

    @BeforeEach
    void stubs() {
        Mockito.reset(shopifyGateway, tokenProvider, jobScheduler, reads, writes);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        shopify = new FakeShopify();
        shopify.wire();
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── fake Shopify ───────────────────────────────────────────────────────────────────────────

    /** Per order GID: what's returnable, and the return Traced created (lines, processed, dispositions, status). */
    class FakeShopify {
        final Map<String, List<ShopifyReturnsWriteGateway.Returnable>> returnable = new HashMap<>();
        final Map<String, FakeReturn> returns = new LinkedHashMap<>();
        final Deque<ReturnsWriteResponse> createAnswers = new ArrayDeque<>();
        final Deque<ReturnsWriteResponse> processAnswers = new ArrayDeque<>();
        final Deque<ReturnsWriteResponse> closeAnswers = new ArrayDeque<>();
        final Deque<ReturnsWriteResponse> cancelAnswers = new ArrayDeque<>();
        final Deque<ReturnsWriteResponse> removeAnswers = new ArrayDeque<>();
        /** Apply the effect even when the answer is AMBIGUOUS (Shopify did it, the answer was lost). */
        boolean applyOnAmbiguous = false;
        int n = 0;

        void wire() {
            when(writes.returnableFulfillments(anyString(), anyString(), anyString())).thenAnswer(i ->
                new ShopifyReturnsWriteGateway.Returnables(returnable.getOrDefault(i.getArgument(2, String.class), List.of()), false));
            when(writes.returnCreate(anyString(), anyString(), anyString(), any(), anyList())).thenAnswer(i -> {
                String orderGid = i.getArgument(2);
                List<ShopifyReturnsWriteGateway.CreateLine> lines = i.getArgument(4);
                ReturnsWriteResponse ans = createAnswers.isEmpty() ? null : createAnswers.poll();
                boolean apply = ans == null || ans.ok() || (ans.ambiguous() && applyOnAmbiguous);
                FakeReturn fr = null;
                if (apply) {
                    n = (int) IDS.incrementAndGet();
                    fr = new FakeReturn("gid://shopify/Return/" + n, "#R-" + n, orderGid);
                    for (ShopifyReturnsWriteGateway.CreateLine l : lines) {
                        fr.lines.add(new FakeLine("gid://shopify/ReturnLineItem/" + n + l.fulfillmentLineItemGid().hashCode(),
                            l.fulfillmentLineItemGid(), lineItemOf(orderGid, l.fulfillmentLineItemGid()), l.quantity(), l.note()));
                    }
                    returns.put(fr.gid, fr);
                }
                if (ans != null && !ans.ok()) return ans;
                ObjectNode p = mapper.createObjectNode();
                p.putObject("return").put("id", fr.gid).put("name", fr.name).put("status", "OPEN");
                p.putArray("userErrors");
                return ok(p);
            });
            when(reads.fetchReturn(anyString(), anyString(), anyString())).thenAnswer(i -> {
                FakeReturn fr = returns.get(i.getArgument(2, String.class));
                return fr == null ? null : fr.json();
            });
            when(writes.orderReturnNotes(anyString(), anyString(), anyString())).thenAnswer(i -> {
                ObjectNode order = mapper.createObjectNode().put("id", i.getArgument(2, String.class));
                ArrayNode nodes = order.putObject("returns").putArray("nodes");
                for (FakeReturn fr : returns.values()) {
                    if (!fr.orderGid.equals(i.getArgument(2))) continue;
                    ObjectNode r = nodes.addObject().put("id", fr.gid).put("name", fr.name).put("status", fr.status);
                    ArrayNode ln = r.putObject("returnLineItems").putArray("nodes");
                    for (FakeLine l : fr.lines) ln.addObject().put("quantity", l.quantity).put("returnReasonNote", l.note);
                }
                return order;
            });
            when(writes.returnProcessNotRestocked(anyString(), anyString(), anyString(), anyString(), any(), anyInt(), any()))
                .thenAnswer(i -> {
                    ReturnsWriteResponse ans = processAnswers.isEmpty() ? null : processAnswers.poll();
                    FakeReturn fr = returns.get(i.getArgument(2, String.class));
                    boolean apply = ans == null || ans.ok() || (ans.ambiguous() && applyOnAmbiguous);
                    if (apply) {
                        for (FakeLine l : fr.lines) if (l.id.equals(i.getArgument(3))) { l.processed += i.getArgument(5, Integer.class); l.disposed += i.getArgument(5, Integer.class); }
                    }
                    return ans != null ? ans : okEmpty();
                });
            when(writes.returnClose(anyString(), anyString(), anyString())).thenAnswer(i -> {
                ReturnsWriteResponse ans = closeAnswers.isEmpty() ? null : closeAnswers.poll();
                if (ans == null || ans.ok()) returns.get(i.getArgument(2, String.class)).status = "CLOSED";
                return ans != null ? ans : okEmpty();
            });
            when(writes.returnCancel(anyString(), anyString(), anyString())).thenAnswer(i -> {
                ReturnsWriteResponse ans = cancelAnswers.isEmpty() ? null : cancelAnswers.poll();
                if (ans == null || ans.ok()) returns.get(i.getArgument(2, String.class)).status = "CANCELED";
                return ans != null ? ans : okEmpty();
            });
            when(writes.removeFromReturn(anyString(), anyString(), anyString(), anyString(), anyInt())).thenAnswer(i -> {
                ReturnsWriteResponse ans = removeAnswers.isEmpty() ? null : removeAnswers.poll();
                if (ans == null || ans.ok()) {
                    for (FakeLine l : returns.get(i.getArgument(2, String.class)).lines) {
                        if (l.id.equals(i.getArgument(3))) l.quantity -= i.getArgument(4, Integer.class);
                    }
                }
                return ans != null ? ans : okEmpty();
            });
        }

        String lineItemOf(String orderGid, String fli) {
            for (ShopifyReturnsWriteGateway.Returnable r : returnable.getOrDefault(orderGid, List.of())) {
                if (r.fulfillmentLineItemGid().equals(fli)) return r.lineItemGid();
            }
            return null;
        }

        FakeReturn only() {
            assertThat(returns).hasSize(1);
            return returns.values().iterator().next();
        }
    }

    class FakeReturn {
        final String gid, name, orderGid;
        String status = "OPEN";
        final List<FakeLine> lines = new ArrayList<>();
        FakeReturn(String gid, String name, String orderGid) { this.gid = gid; this.name = name; this.orderGid = orderGid; }

        JsonNode json() {
            ObjectNode r = mapper.createObjectNode().put("id", gid).put("name", name).put("status", status);
            r.putObject("order").put("id", orderGid);
            ArrayNode ln = r.putObject("returnLineItems").putArray("nodes");
            ArrayNode rfo = r.putObject("reverseFulfillmentOrders").putArray("nodes").addObject().put("id", "rfo-" + gid)
                .putObject("lineItems").putArray("nodes");
            for (FakeLine l : lines) {
                ObjectNode n = ln.addObject().put("id", l.id).put("quantity", l.quantity).put("processedQuantity", l.processed)
                    .put("returnReasonNote", l.note);
                n.putObject("fulfillmentLineItem").put("id", l.fli).putObject("lineItem").put("id", l.lineItem);
                ObjectNode o = rfo.addObject().put("id", "rfol-" + l.id).put("totalQuantity", l.quantity);
                o.putObject("fulfillmentLineItem").put("id", l.fli);
                ArrayNode d = o.putArray("dispositions");
                if (l.disposed > 0) d.addObject().put("quantity", l.disposed).put("type", "NOT_RESTOCKED");
            }
            return r;
        }
    }

    static class FakeLine {
        final String id, fli, lineItem, note;
        int quantity, processed, disposed;
        FakeLine(String id, String fli, String lineItem, int quantity, String note) {
            this.id = id; this.fli = fli; this.lineItem = lineItem; this.quantity = quantity; this.note = note;
        }
    }

    static ReturnsWriteResponse ok(ObjectNode payload) {
        return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.OK, payload, null, null, List.of());
    }

    ReturnsWriteResponse okEmpty() {
        return ok((ObjectNode) mapper.createObjectNode().set("userErrors", mapper.createArrayNode()));
    }

    static ReturnsWriteResponse definite() {
        return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.DEFINITE, null, null, "userErrors [INVALID]", List.of("INVALID"));
    }

    static ReturnsWriteResponse ambiguous() {
        return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null, "HTTP 502", List.of());
    }

    static ReturnsWriteResponse denied() {
        return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.ACCESS_DENIED, null, null, "ACCESS_DENIED", List.of());
    }

    // ── fixture ────────────────────────────────────────────────────────────────────────────────

    class Shop {
        final UUID tenant, store = UUID.randomUUID(), main = UUID.randomUUID(), user = UUID.randomUUID(), product;
        final UUID v;
        final String domain;
        final String mainGid = "gid://shopify/Location/" + IDS.incrementAndGet();

        Shop(UUID tenant, String tag) {
            this.tenant = tenant;
            this.domain = "r2e-" + tag + ".myshopify.com";
            jdbc.update("INSERT INTO tenants (id, name, shopify_returns_sync_enabled, shopify_returns_sync_since) " +
                "VALUES (?, ?, true, now() - interval '1 day')", tenant, "S5a " + tag);
            jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
                user, tenant, "r2e-" + tag + "@test.local");
            jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, connection_type, returns_access, " +
                "access_token_scopes, import_status, last_sync_at) VALUES (?, ?, 'shopify', ?, 'connected', 'oauth', 'granted', " +
                "'read_orders,write_inventory,read_products,write_returns,read_merchant_managed_fulfillment_orders', 'completed', now())",
                store, tenant, domain);
            jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, " +
                "shopify_sync_status) VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", main, tenant, mainGid);
            product = jdbc.queryForObject("INSERT INTO products (tenant_id, store_id, external_id, title, status) " +
                "VALUES (?, ?, ?, 'TEE', 'active') RETURNING id", UUID.class, tenant, store, "gid://shopify/Product/" + IDS.incrementAndGet());
            long vn = IDS.incrementAndGet();
            v = jdbc.queryForObject("INSERT INTO variants (tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) " +
                "VALUES (?, ?, ?, 'Black / M', ?, ?) RETURNING id", UUID.class, tenant, product,
                "gid://shopify/ProductVariant/" + vn, "S5A-" + vn, "gid://shopify/InventoryItem/" + vn);
        }

        <T> T as(java.util.concurrent.Callable<T> body) { return TenantContext.runAs(tenant, body); }
    }

    /** An order with one line of {@code qty} units; its LineItem GID and the fulfillment line Shopify can return. */
    class Order {
        final UUID id, line;
        final String gid, lineGid, fli;
        Order(Shop s, int qty, int returnable) {
            gid = "gid://shopify/Order/" + IDS.incrementAndGet();
            lineGid = "gid://shopify/LineItem/" + IDS.incrementAndGet();
            fli = "gid://shopify/FulfillmentLineItem/" + IDS.incrementAndGet();
            id = jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at) " +
                "VALUES (?, ?, ?, ?, 'delivered', 'cod', now() - interval '5 days') RETURNING id", UUID.class,
                s.tenant, s.store, gid, "#" + IDS.incrementAndGet() % 100000);
            line = jdbc.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id) " +
                "VALUES (?, ?, ?, ?, ?) RETURNING id", UUID.class, s.tenant, id, s.v, qty, lineGid);
            if (returnable > 0) {
                shopify.returnable.put(gid, List.of(new ShopifyReturnsWriteGateway.Returnable(fli, lineGid, returnable,
                    Instant.parse("2026-11-01T10:00:00Z"))));
            }
        }
    }

    /** A request on the order with {@code units} untracked items of its line. */
    class Req {
        final UUID id;
        final String reference;
        final List<UUID> items = new ArrayList<>();
        Req(Shop s, Order o, int units, String type, String status, String decidedAt) {
            reference = reference();
            id = jdbc.queryForObject(
                "INSERT INTO return_requests (tenant_id, order_id, type, status, reference, decided_at) " +
                "VALUES (?, ?, ?, ?::return_request_status, ?, " + decidedAt + ") RETURNING id", UUID.class,
                s.tenant, o.id, type, status, reference);
            for (int u = 1; u <= units; u++) {
                items.add(jdbc.queryForObject(
                    "INSERT INTO return_request_items (tenant_id, request_id, order_item_id, unit_no, variant_id, reason_code, " +
                    "    item_status, active) VALUES (?, ?, ?, ?, ?, 'wrong_size', 'awaiting', true) RETURNING id",
                    UUID.class, s.tenant, id, o.line, u, s.v));
            }
        }
        Req(Shop s, Order o, int units) { this(s, o, units, "refund", "approved", "now()"); }
    }

    void grade(UUID item) {
        jdbc.update("UPDATE return_request_items SET item_status = 'done', active = false, arrived_at = now(), done_at = now(), " +
            "arrived_condition = 'sellable' WHERE id = ?", item);
    }

    void ungrade(UUID item) {
        jdbc.update("UPDATE return_request_items SET item_status = 'awaiting', active = true, arrived_at = NULL, done_at = NULL, " +
            "arrived_condition = NULL WHERE id = ?", item);
    }

    void notComing(UUID item) {
        jdbc.update("UPDATE return_request_items SET item_status = 'not_coming', active = false WHERE id = ?", item);
    }

    void status(Req r, String st) {
        jdbc.update("UPDATE return_requests SET status = ?::return_request_status WHERE id = ?", st, r.id);
    }

    Map<String, Object> row(Req r) {
        return jdbc.queryForMap("SELECT shopify_sync_status, shopify_sync_reason, shopify_sync_attempts, shopify_return_gid, " +
            "shopify_return_name, shopify_sync_verified_at FROM return_requests WHERE id = ?", r.id);
    }

    String action(Req r, String action, String key) {
        List<String> s = jdbc.queryForList("SELECT status || COALESCE(':' || reason, '') FROM shopify_return_actions " +
            "WHERE request_id = ? AND action = ? AND unit_key = ?", String.class, r.id, action, key);
        return s.isEmpty() ? null : s.get(0);
    }

    List<Map<String, Object>> alerts(Shop s) {
        return s.as(() -> exceptions.detectAllOpen().stream().filter(x -> ALERT.equals(x.get("type"))).toList());
    }

    int creates() { return (int) mockingDetails(writes).getInvocations().stream()
        .filter(i -> i.getMethod().getName().equals("returnCreate")).count(); }

    int calls(String method) { return (int) mockingDetails(writes).getInvocations().stream()
        .filter(i -> i.getMethod().getName().equals(method)).count(); }

    List<Invocation> callsOf(String method) { return mockingDetails(writes).getInvocations().stream()
        .filter(i -> i.getMethod().getName().equals(method)).toList(); }

    int enqueues() { return (int) mockingDetails(jobScheduler).getInvocations().stream()
        .filter(i -> i.getMethod().getName().equals("enqueue")).count(); }

    static String reference() {
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        StringBuilder sb = new StringBuilder("RR-");
        java.util.concurrent.ThreadLocalRandom rnd = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
        return sb.toString();
    }

    // ── R2 helpers ─────────────────────────────────────────────────────────────────────────────

    @Autowired com.traceability.portal.LookupExchangeService lookupExchanges;
    @Autowired DataSource dataSource;

    Req created(Shop s, int units, String type) {
        Order o = new Order(s, units, units);
        Req r = new Req(s, o, units, type, "approved", "now()");
        sync.sync(s.tenant, r.id);
        assertThat(row(r).get("shopify_sync_status")).isEqualTo("created");
        return r;
    }

    Req created(int units) { return created(a, units, "refund"); }

    void arrivedUngraded(UUID item) {
        jdbc.update("UPDATE return_request_items SET item_status = 'arrived', active = true, arrived_at = now() WHERE id = ?", item);
    }

    FakeReturn returnOf(Req r) {
        return shopify.returns.get((String) row(r).get("shopify_return_gid"));
    }

    /** The Shopify write calls in order (method names), from {@code from} on. */
    List<String> writeOrder() {
        return mockingDetails(writes).getInvocations().stream().map(i -> i.getMethod().getName())
            .filter(n -> !n.equals("returnableFulfillments") && !n.equals("orderReturnNotes")).toList();
    }

    int reads() { return (int) mockingDetails(reads).getInvocations().stream()
        .filter(i -> i.getMethod().getName().equals("fetchReturn")).count(); }

    @SuppressWarnings("unchecked")
    Map<String, Object> drawer(Shop s, Req r) {
        return (Map<String, Object>) s.as(() -> requests.detail(r.id)).get("shopifySync");
    }

    // ── t1: every end state ────────────────────────────────────────────────────────────────────

    @Test
    void t1a_refunded_processThenClose() {
        Req r = created(1);
        grade(r.items.get(0));
        status(r, "refunded");
        sync.sync(a.tenant, r.id);
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "returnClose");
        assertThat(calls("returnCancel")).isZero();
        assertThat(returnOf(r).status).isEqualTo("CLOSED");
    }

    @Test
    void t1b_exchanged_processThenClose() {
        Req r = created(a, 1, "exchange");
        grade(r.items.get(0));
        status(r, "exchanged");
        sync.sync(a.tenant, r.id);
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "returnClose");
        assertThat(action(r, "close", "return")).isEqualTo("applied");
    }

    @Test
    void t1c_closedNoRefund_itemBackUngraded_realClose_processThenClose() {
        Req r = created(1);
        arrivedUngraded(r.items.get(0));
        a.as(() -> { requests.close(r.id, "no_refund", null, a.user); return null; });
        sync.sync(a.tenant, r.id);
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "returnClose");
        assertThat(calls("returnCancel")).isZero();
    }

    @Test
    void t1d_closedNothingBack_realClose_cancel() {
        Req r = created(1);
        a.as(() -> { requests.close(r.id, "other", "customer kept it", a.user); return null; });
        sync.sync(a.tenant, r.id);
        assertThat(calls("returnCancel")).isEqualTo(1);
        assertThat(calls("returnClose")).isZero();
        assertThat(returnOf(r).status).isEqualTo("CANCELED");
    }

    @Test
    void t1e_restNotComing_nothingBack_realPath_cancel() {
        Req r = created(1);
        a.as(() -> { requests.restNotComing(r.id, a.user); return null; });
        assertThat(jdbc.queryForObject("SELECT status::text FROM return_requests WHERE id = ?", String.class, r.id))
            .isEqualTo("closed");
        sync.sync(a.tenant, r.id);
        assertThat(calls("returnCancel")).isEqualTo(1);
        assertThat(action(r, "cancel", "return")).isEqualTo("applied");
    }

    @Test
    void t1f_exchangeFailed_realClose_cancel() {
        Req r = created(a, 1, "exchange");
        a.as(() -> { requests.close(r.id, "exchange_failed", null, a.user); return null; });
        sync.sync(a.tenant, r.id);
        assertThat(calls("returnCancel")).isEqualTo(1);
        assertThat(calls("returnClose")).isZero();
    }

    @Test
    void t1g_lookupCancelExchange_beforeAnythingCameBack_realPath_cancel() {
        Req r = created(a, 1, "exchange");
        UUID replacement = jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
            "payment_method, placed_at) VALUES (?, ?, ?, ?, 'confirmed', 'cod', now()) RETURNING id", UUID.class,
            a.tenant, a.store, "internal:exchange:rr:" + r.id, "#EXC-" + IDS.incrementAndGet());
        jdbc.update("UPDATE return_requests SET origin = 'lookup', replacement_order_id = ?, booking_status = 'manual' " +
            "WHERE id = ?", replacement, r.id);
        int before = enqueues();
        a.as(() -> { lookupExchanges.cancel(r.id, a.user); return null; });
        assertThat(enqueues()).as("the cancel nudges the sync").isEqualTo(before + 1);
        sync.sync(a.tenant, r.id);
        assertThat(calls("returnCancel")).isEqualTo(1);
    }

    @Test
    void t1h_rejectedAndMerged_neverGetAReturn_endedBeforeCreate_skipped() {
        Req rejected = new Req(a, new Order(a, 1, 1), 1, "refund", "requested", "NULL");
        a.as(() -> { requests.reject(rejected.id, "not ours", a.user); return null; });
        sync.sync(a.tenant, rejected.id);
        assertThat(row(rejected).get("shopify_sync_status")).isNull();

        Req survivor = new Req(a, new Order(a, 1, 1), 1, "exchange", "approved", "now()");
        Req merged = new Req(a, new Order(a, 1, 1), 1, "exchange", "closed", "NULL");
        jdbc.update("UPDATE return_requests SET merged_into_request_id = ?, close_reason = 'merged' WHERE id = ?",
            survivor.id, merged.id);
        sync.sync(a.tenant, merged.id);
        assertThat(row(merged).get("shopify_sync_status")).isNull();

        Req early = new Req(a, new Order(a, 1, 1), 1);
        notComing(early.items.get(0));
        status(early, "closed");
        sync.sync(a.tenant, early.id);
        assertThat(row(early)).containsEntry("shopify_sync_status", "skipped").containsEntry("shopify_sync_reason", "request_ended");
        assertThat(creates()).isZero();
    }

    // ── t2: the end waits ──────────────────────────────────────────────────────────────────────

    @Test
    void t2_endWaitsWhileItemPending_noRead_drawerSays_thenProcessBeforeClose() {
        Req r = created(1);
        arrivedUngraded(r.items.get(0));
        status(r, "refunded");      // out of order on purpose: the end arrives before the grading
        int readsBefore = reads();
        sync.sync(a.tenant, r.id);
        assertThat(reads()).as("no Shopify read while the end is blocked and nothing is to process").isEqualTo(readsBefore);
        assertThat(calls("returnClose")).isZero();
        assertThat(drawer(a, r)).containsEntry("endBlockers", List.of("item_pending")).doesNotContainKey("canRetryEnd");

        grade(r.items.get(0));
        sync.sync(a.tenant, r.id);
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "returnClose");
        assertThat(drawer(a, r)).doesNotContainKey("endBlockers");
    }

    // ── g1: "I checked it" re-arms ─────────────────────────────────────────────────────────────

    @Test
    void g1_checkedReArms_laterGradingAndEndFlow_noReturn_resolved_legacyResolved_sweptAndEnded() {
        Req r = created(1);
        jdbc.update("UPDATE return_requests SET shopify_sync_status = 'needs_review', shopify_sync_reason = 'readback_mismatch', " +
            "shopify_sync_verified_at = NULL WHERE id = ?", r.id);
        sync.markChecked(a.tenant, r.id, a.user);
        assertThat(row(r)).containsEntry("shopify_sync_status", "created").containsEntry("shopify_sync_reason", null);
        assertThat(row(r).get("shopify_sync_verified_at")).as("the person's check stands for the read-back").isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM return_request_events WHERE request_id = ? " +
            "AND event_type = 'shopify_sync_rearmed' AND actor = ?", Integer.class, r.id, a.user)).isEqualTo(1);
        grade(r.items.get(0));
        status(r, "refunded");
        sync.sync(a.tenant, r.id);
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "returnClose");
        assertThat(row(r).get("shopify_sync_status")).isEqualTo("created");

        // No Shopify return (e.g. several found): resolved, as before.
        Req none = new Req(a, new Order(a, 1, 1), 1);
        jdbc.update("UPDATE return_requests SET shopify_sync_status = 'needs_review', shopify_sync_reason = 'several_returns_found' " +
            "WHERE id = ?", none.id);
        sync.markChecked(a.tenant, none.id, a.user);
        assertThat(row(none).get("shopify_sync_status")).isEqualTo("resolved");

        // Legacy 'resolved' with a return (prod before R2): the sweep re-arms it and ends it.
        Req legacy = created(1);
        grade(legacy.items.get(0));
        status(legacy, "refunded");
        jdbc.update("UPDATE return_requests SET shopify_sync_status = 'resolved' WHERE id = ?", legacy.id);
        int closes = calls("returnClose");
        sync.sweepTenant(a.tenant);
        assertThat(row(legacy).get("shopify_sync_status")).isEqualTo("created");
        assertThat(calls("returnClose")).isEqualTo(closes + 1);
        assertThat(returnOf(legacy).status).isEqualTo("CLOSED");
    }

    // ── g2: Try again on a stuck close / cancel ────────────────────────────────────────────────

    @Test
    void g2a_unconfirmedClose_tryAgain_readsShopifyFirst_closesOnce() {
        Req r = created(1);
        grade(r.items.get(0));
        status(r, "refunded");
        shopify.closeAnswers.add(ambiguous());
        sync.sync(a.tenant, r.id);
        assertThat(action(r, "close", "return")).isEqualTo("failed_ambiguous");
        sync.sync(a.tenant, r.id);
        sync.sweepTenant(a.tenant);
        assertThat(calls("returnClose")).as("never re-sent by itself").isEqualTo(1);
        assertThat(drawer(a, r)).containsEntry("canRetryEnd", true);

        int readsBefore = reads();
        Map<String, Object> out = sync.retry(a.tenant, r.id, a.user);
        assertThat(out).containsEntry("status", "queued").containsEntry("fromStatus", "failed_ambiguous");
        assertThat(reads()).as("Shopify read before anything is re-armed").isEqualTo(readsBefore + 1);
        assertThat(calls("returnClose")).as("Try again itself sends nothing").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE tenant_id = ? AND action = " +
            "'shopify_return_sync_end_retry' AND target_id = ?", Integer.class, a.tenant, r.id.toString())).isEqualTo(1);

        sync.sync(a.tenant, r.id);
        assertThat(calls("returnClose")).isEqualTo(2);
        assertThat(action(r, "close", "return")).isEqualTo("applied");
        sync.sync(a.tenant, r.id);
        assertThat(calls("returnClose")).isEqualTo(2);
        assertThat(drawer(a, r)).doesNotContainKey("canRetryEnd");
    }

    @Test
    void g2b_refusedCancel_alreadyCanceledInShopify_onlyRecorded() {
        Req r = created(1);
        notComing(r.items.get(0));
        status(r, "closed");
        shopify.cancelAnswers.add(definite());
        sync.sync(a.tenant, r.id);
        assertThat(action(r, "cancel", "return")).isEqualTo("needs_review:refused_by_shopify");
        returnOf(r).status = "CANCELED";    // the merchant cancelled it in Shopify meanwhile

        Map<String, Object> out = sync.retry(a.tenant, r.id, a.user);
        assertThat(out).containsEntry("status", "already_ended").containsEntry("shopifyStatus", "CANCELED");
        assertThat(action(r, "cancel", "return")).isEqualTo("applied:found_cancelled_in_shopify");
        sync.sync(a.tenant, r.id);
        assertThat(calls("returnCancel")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM return_request_events WHERE request_id = ? " +
            "AND event_type = 'shopify_sync_end_found'", Integer.class, r.id)).isEqualTo(1);
    }

    @Test
    void g2c_closeOutOfAttempts_tryAgain_closes() {
        Req r = created(1);
        grade(r.items.get(0));
        status(r, "refunded");
        for (int i = 0; i < ShopifyReturnSyncRulesView.MAX; i++) {
            shopify.closeAnswers.add(definite());
            sync.sync(a.tenant, r.id);
        }
        assertThat(action(r, "close", "return")).isEqualTo("failed");
        assertThat(calls("returnClose")).isEqualTo(ShopifyReturnSyncRulesView.MAX);
        sync.sync(a.tenant, r.id);
        assertThat(calls("returnClose")).isEqualTo(ShopifyReturnSyncRulesView.MAX);
        assertThat(drawer(a, r)).containsEntry("canRetryEnd", true);

        assertThat(sync.retry(a.tenant, r.id, a.user)).containsEntry("status", "queued");
        sync.sync(a.tenant, r.id);
        assertThat(action(r, "close", "return")).isEqualTo("applied");
    }

    @Test
    void g2d_readFails_409Unreachable_nothingChanged_nothingStuck_alreadyCreated() {
        Req r = created(1);
        grade(r.items.get(0));
        status(r, "refunded");
        shopify.closeAnswers.add(ambiguous());
        sync.sync(a.tenant, r.id);
        String gid = (String) row(r).get("shopify_return_gid");
        when(reads.fetchReturn(anyString(), anyString(), eq(gid))).thenThrow(new RuntimeException("timeout"));
        assertThatThrownBy(() -> sync.retry(a.tenant, r.id, a.user))
            .isInstanceOfSatisfying(com.traceability.ApiException.class,
                e -> assertThat(e.errorCode()).isEqualTo("SHOPIFY_SYNC_UNREACHABLE"));
        assertThat(action(r, "close", "return")).isEqualTo("failed_ambiguous");

        Req fine = created(1);
        assertThatThrownBy(() -> sync.retry(a.tenant, fine.id, a.user))
            .isInstanceOfSatisfying(com.traceability.ApiException.class,
                e -> assertThat(e.errorCode()).isEqualTo("SHOPIFY_SYNC_ALREADY_CREATED"));
    }

    // ── g3: switch off / unlisted ──────────────────────────────────────────────────────────────

    @Test
    void g3a_switchOffAfterCreate_stillProcessedAndClosed_newApprovalCreatesNothing() {
        Req r = created(1);
        jdbc.update("UPDATE tenants SET shopify_returns_sync_enabled = false WHERE id = ?", a.tenant);
        try {
            grade(r.items.get(0));
            status(r, "refunded");
            sync.sync(a.tenant, r.id);
            assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "returnClose");

            Req fresh = new Req(a, new Order(a, 1, 1), 1);
            int before = creates();
            sync.sync(a.tenant, fresh.id);
            sync.sweepTenant(a.tenant);
            assertThat(creates()).isEqualTo(before);
            assertThat(row(fresh).get("shopify_sync_status")).isNull();
        } finally {
            jdbc.update("UPDATE tenants SET shopify_returns_sync_enabled = true WHERE id = ?", a.tenant);
        }
    }

    /** A request on the UNLISTED tenant whose Shopify return Traced created while it was listed (rows + fake return). */
    Req existingReturn(Shop s) {
        Order o = new Order(s, 1, 1);
        Req r = new Req(s, o, 1);
        String gid = "gid://shopify/Return/" + IDS.incrementAndGet();
        FakeReturn fr = new FakeReturn(gid, "#U-R1", o.gid);
        fr.lines.add(new FakeLine("gid://shopify/ReturnLineItem/" + IDS.incrementAndGet(), o.fli, o.lineGid, 1,
            "Traced " + r.reference + " · Wrong size"));
        shopify.returns.put(gid, fr);
        jdbc.update("UPDATE return_requests SET shopify_sync_status = 'created', shopify_return_gid = ?, shopify_return_name = '#U-R1', " +
            "shopify_sync_verified_at = now(), shopify_sync_attempts = 1, shopify_sync_lines = ?::jsonb WHERE id = ?",
            gid, "[{\"lineItemGid\":\"" + o.lineGid + "\",\"fulfillmentLineItemGid\":\"" + o.fli + "\",\"quantity\":1}]", r.id);
        return r;
    }

    @Test
    void g3b_unlistedTenant_existingReturn_followedToItsEnd_bySyncSweepJobAndDrawer_neverCreated_golden() {
        assertThat(rollout.listed(off.tenant)).isFalse();
        Req r = existingReturn(off);
        assertThat(drawer(off, r)).containsEntry("status", "created");
        grade(r.items.get(0));
        status(r, "refunded");
        sync.sync(off.tenant, r.id);
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "returnClose");
        assertThat(returnOf(r).status).isEqualTo("CLOSED");

        // The sweep job (2 min) reaches an unlisted tenant only through its existing returns.
        Req r2 = existingReturn(off);
        notComing(r2.items.get(0));
        status(r2, "closed");
        Req never = new Req(off, new Order(off, 1, 1), 1);     // approved, never created
        // Unlisted AND the owner switch off: only the tenant's existing returns bring the job to it.
        jdbc.update("UPDATE tenants SET shopify_returns_sync_enabled = false WHERE id = ?", off.tenant);
        try {
            new com.traceability.portal.ShopifyReturnSyncSweepJob(sync, dataSource).run();
        } finally {
            jdbc.update("UPDATE tenants SET shopify_returns_sync_enabled = true WHERE id = ?", off.tenant);
        }
        assertThat(returnOf(r2).status).isEqualTo("CANCELED");
        assertThat(row(never).get("shopify_sync_status")).isNull();
        assertThat(creates()).isZero();
        assertThat(off.as(() -> requests.detail(never.id))).doesNotContainKey("shopifySync");
    }

    // ── g4: the sweep can't be starved ─────────────────────────────────────────────────────────

    @Test
    void g4_fiftyStuckEnds_dontStarveANewerRequest() {
        Order o = new Order(b, 1, 1);
        for (int i = 0; i < 50; i++) {
            Req stuck = new Req(b, o, 0, "refund", "refunded", "now() - interval '2 days'");
            jdbc.update("UPDATE return_requests SET shopify_sync_status = 'created', shopify_return_gid = ?, " +
                "shopify_sync_verified_at = now() WHERE id = ?", "gid://shopify/Return/" + IDS.incrementAndGet(), stuck.id);
            jdbc.update("INSERT INTO shopify_return_actions (tenant_id, request_id, action, unit_key, status, attempts) " +
                "VALUES (?, ?, 'close', 'return', 'failed_ambiguous', 1)", b.tenant, stuck.id);
        }
        Req fresh = new Req(b, new Order(b, 1, 1), 1);
        sync.sweepTenant(b.tenant);
        assertThat(row(fresh).get("shopify_sync_status")).isEqualTo("created");
        assertThat(calls("returnClose")).as("stuck ends are never re-sent by the sweep").isZero();
    }

    /** MAX_ATTEMPTS without widening the rules' visibility. */
    static final class ShopifyReturnSyncRulesView {
        static final int MAX = com.traceability.portal.ShopifyReturnSyncRules.MAX_ATTEMPTS;
    }
}
