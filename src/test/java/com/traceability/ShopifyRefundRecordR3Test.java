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
 * Returns → Shopify R3 (2026-12-07) — a refund recorded in Traced is recorded in Shopify too (a RECORD: a manual-gateway
 * REFUND transaction, no lines, no restock, notify false). Fake Shopify copied from ShopifyReturnEndR2Test, plus the
 * order's payments and refunds.
 *
 * <pre>
 *   r1  COD refunded: process → refundCreate (parent = the manual SALE, its gateway, the row's amount, note with the
 *       reference + marker, key traced-refund-&lt;id&gt;) → close, in that order; applied + refund gid + event
 *   r2  card-paid / mixed (manual + card, manual + gift card) / not paid: no refundCreate, skipped with the reason;
 *       the end goes ahead; the drawer says "record it yourself"
 *   r3  more than is left to refund: skipped over_refundable; two rows on one payment: the second over what's left
 *   r4  unclear answer, not in Shopify: failed_ambiguous, NEVER re-sent (sync, sweep), the close waits
 *       (refund_not_recorded); "I recorded it in Shopify" → resolved → closed
 *   r5  unclear answer that landed: confirmed by the marker read-back (same run, and a later run), never re-sent
 *   r6  definite refusal: retried up to 5 times with the SAME key, then the end goes ahead
 *   r7  Shopify already closed the return before the refund was recorded: the refund still goes (sync and sweep)
 *   r8  no write_orders: skipped no_permission, no payment read; Shopify answers ACCESS_DENIED → same
 *   r9  a voided row is never sent; voided after it was recorded → LOW alert (refund_voided), no Shopify call;
 *       "I checked it in Shopify" clears it
 *   r10 owed exchange: nothing before 'exchanged', recorded at 'exchanged'
 *   r11 payment rule (pure): refundPlan cases
 * </pre>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyRefundRecordR3Test {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    static final UUID TENANT_A = UUID.fromString("5a300000-0000-4000-8000-0000000000a1");
    static final UUID TENANT_B = UUID.fromString("5a300000-0000-4000-8000-0000000000b2");
    static final UUID TENANT_OFF = UUID.fromString("5a300000-0000-4000-8000-0000000000c3");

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

    static final AtomicLong IDS = new AtomicLong(61_000_000_000L);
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
        pay = new FakePayments();
        pay.wire();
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
            this.domain = "r3r-" + tag + ".myshopify.com";
            jdbc.update("INSERT INTO tenants (id, name, shopify_returns_sync_enabled, shopify_returns_sync_since) " +
                "VALUES (?, ?, true, now() - interval '1 day')", tenant, "S5a " + tag);
            jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
                user, tenant, "r3r-" + tag + "@test.local");
            jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, connection_type, returns_access, " +
                "access_token_scopes, import_status, last_sync_at) VALUES (?, ?, 'shopify', ?, 'connected', 'oauth', 'granted', " +
                "'read_orders,write_orders,write_inventory,read_products,write_returns,read_merchant_managed_fulfillment_orders', 'completed', now())",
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


    // ── R3: fake payments ──────────────────────────────────────────────────────────────────────

    FakePayments pay;

    /** Per order GID: its transactions and refunds; refundCreate adds a REFUND transaction + a refund with its note. */
    class FakePayments {
        final Map<String, List<ShopifyReturnsWriteGateway.PaymentTx>> txs = new HashMap<>();
        final Map<String, List<ShopifyReturnsWriteGateway.OrderRefund>> refunds = new HashMap<>();
        final Deque<ReturnsWriteResponse> answers = new ArrayDeque<>();
        boolean applyOnAmbiguous = false;
        boolean readFails = false;
        boolean readDenied = false;

        void wire() {
            when(writes.orderPaymentState(anyString(), anyString(), anyString())).thenAnswer(i -> {
                if (readDenied) throw new com.traceability.integrations.shopify.ShopifyReturnsAccessDeniedException("ACCESS_DENIED");
                if (readFails) throw new com.traceability.integrations.shopify.ShopifyException("HTTP 502");
                String g = i.getArgument(2);
                return new ShopifyReturnsWriteGateway.PaymentState(List.copyOf(txs.getOrDefault(g, List.of())),
                    List.copyOf(refunds.getOrDefault(g, List.of())));
            });
            when(writes.refundCreateRecord(anyString(), anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                    anyString())).thenAnswer(i -> {
                ReturnsWriteResponse ans = answers.isEmpty() ? null : answers.poll();
                String g = i.getArgument(2);
                boolean apply = ans == null || ans.ok() || (ans.ambiguous() && applyOnAmbiguous);
                String id = "gid://shopify/Refund/" + IDS.incrementAndGet();
                if (apply) {
                    txs.computeIfAbsent(g, k -> new ArrayList<>()).add(new ShopifyReturnsWriteGateway.PaymentTx(
                        "gid://shopify/OrderTransaction/" + IDS.incrementAndGet(), "REFUND", "SUCCESS", i.getArgument(4),
                        true, i.getArgument(5), i.getArgument(3)));
                    refunds.computeIfAbsent(g, k -> new ArrayList<>()).add(new ShopifyReturnsWriteGateway.OrderRefund(id,
                        i.getArgument(6)));
                }
                if (ans != null && !ans.ok()) return ans;
                ObjectNode p = mapper.createObjectNode();
                p.putObject("refund").put("id", id);
                p.putArray("userErrors");
                return ok(p);
            });
        }

        String sale(String orderGid, String kind, String gateway, boolean manual, String amount, String status) {
            String id = "gid://shopify/OrderTransaction/" + IDS.incrementAndGet();
            txs.computeIfAbsent(orderGid, k -> new ArrayList<>()).add(new ShopifyReturnsWriteGateway.PaymentTx(id, kind,
                status, gateway, manual, new java.math.BigDecimal(amount), null));
            return id;
        }

        String cod(String orderGid, String amount) {
            return sale(orderGid, "SALE", "Cash on Delivery (COD)", true, amount, "SUCCESS");
        }
    }

    static final String COD = "Cash on Delivery (COD)";

    String orderGid(Req r) {
        return jdbc.queryForObject("SELECT o.external_id FROM return_requests rr JOIN orders o ON o.id = rr.order_id " +
            "WHERE rr.id = ?", String.class, r.id);
    }

    UUID refundRow(Shop s, Req r, String amount) {
        return jdbc.queryForObject("INSERT INTO return_refunds (tenant_id, request_id, kind, method, amount, refunded_on, " +
            "recorded_by) VALUES (?, ?, 'refund', 'cash', ?, current_date, ?) RETURNING id", UUID.class,
            s.tenant, r.id, new java.math.BigDecimal(amount), s.user);
    }

    void voidRow(Shop s, Req r, UUID refund) {
        jdbc.update("INSERT INTO return_refunds (tenant_id, request_id, kind, voids_refund_id, recorded_by) " +
            "VALUES (?, ?, 'void', ?, ?)", s.tenant, r.id, refund, s.user);
    }

    /** An exchange whose frozen amounts leave the customer owed money (a cheaper replacement). */
    void owed(Shop s, Req r, String amount) {
        jdbc.update("INSERT INTO return_request_amounts (request_id, tenant_id, item_value, customer_owed) VALUES (?, ?, ?, ?)",
            r.id, s.tenant, new java.math.BigDecimal("900"), new java.math.BigDecimal(amount));
    }

    String refundAction(Req r, UUID refund) { return action(r, "refund", refund.toString()); }

    /** A created refund request of 1 unit, graded, 'refunded', paid COD 900 in Shopify. */
    Req refunded(Shop s) {
        Req r = created(s, 1, "refund");
        pay.cod(orderGid(r), "900.00");
        grade(r.items.get(0));
        status(r, "refunded");
        return r;
    }

    // ── r1 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r1_cod_processThenRecordThenClose_exactCall() {
        Req r = refunded(a);
        String parent = pay.txs.get(orderGid(r)).get(0).id();
        UUID f = refundRow(a, r, "900.00");
        sync.sync(a.tenant, r.id);
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "orderPaymentState",
            "refundCreateRecord", "returnClose");
        Invocation call = callsOf("refundCreateRecord").get(0);
        assertThat((String) call.getArgument(2)).isEqualTo(orderGid(r));
        assertThat((String) call.getArgument(3)).isEqualTo(parent);
        assertThat((String) call.getArgument(4)).isEqualTo(COD);
        assertThat((java.math.BigDecimal) call.getArgument(5)).isEqualByComparingTo("900");
        assertThat((String) call.getArgument(6)).isEqualTo("Refunded outside Shopify via Traced " + r.reference + " · ref "
            + f.toString().substring(0, 8));
        assertThat((String) call.getArgument(7)).isEqualTo("traced-refund-" + f);
        assertThat(refundAction(r, f)).isEqualTo("applied");
        assertThat(jdbc.queryForObject("SELECT shopify_refund_gid FROM shopify_return_actions WHERE request_id = ? AND " +
            "action = 'refund'", String.class, r.id)).startsWith("gid://shopify/Refund/");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM return_request_events WHERE request_id = ? AND " +
            "event_type = 'shopify_refund_recorded'", Integer.class, r.id)).isEqualTo(1);
        assertThat(returnOf(r).status).isEqualTo("CLOSED");
        @SuppressWarnings("unchecked") List<Map<String, Object>> rows = (List<Map<String, Object>>) drawer(a, r).get("refunds");
        assertThat(rows).singleElement().satisfies(x -> assertThat(x).containsEntry("state", "recorded").containsEntry("amount", "900.00"));
        assertThat(drawer(a, r)).doesNotContainKey("canMarkRefundRecorded");
        // Nothing more to do: a second run sends nothing.
        sync.sync(a.tenant, r.id);
        assertThat(calls("refundCreateRecord")).isEqualTo(1);
    }

    // ── r2 ─────────────────────────────────────────────────────────────────────────────────────

    void skippedNoCall(String payment, String reason) {
        Req r = created(a, 1, "refund");
        String g = orderGid(r);
        switch (payment) {
            case "card" -> pay.sale(g, "SALE", "shopify_payments", false, "900.00", "SUCCESS");
            case "mixed_card" -> { pay.cod(g, "500.00"); pay.sale(g, "SALE", "shopify_payments", false, "400.00", "SUCCESS"); }
            case "mixed_gift" -> { pay.cod(g, "500.00"); pay.sale(g, "SALE", "gift_card", true, "400.00", "SUCCESS"); }
            case "card_auth" -> { pay.cod(g, "500.00"); pay.sale(g, "AUTHORIZATION", "shopify_payments", false, "400.00", "SUCCESS"); }
            case "pending" -> pay.sale(g, "SALE", COD, true, "900.00", "PENDING");
            default -> { }
        }
        grade(r.items.get(0));
        status(r, "refunded");
        UUID f = refundRow(a, r, "100.00");
        sync.sync(a.tenant, r.id);
        assertThat(calls("refundCreateRecord")).as(payment).isZero();
        assertThat(refundAction(r, f)).as(payment).isEqualTo("skipped:" + reason);
        assertThat(returnOf(r).status).as("the end goes ahead").isEqualTo("CLOSED");
        @SuppressWarnings("unchecked") List<Map<String, Object>> rows = (List<Map<String, Object>>) drawer(a, r).get("refunds");
        assertThat(rows).singleElement().satisfies(x -> assertThat(x).containsEntry("state", "record_yourself_payment"));
        assertThat(drawer(a, r)).containsEntry("canMarkRefundRecorded", true).doesNotContainKey("endBlockers");
    }

    @Test void r2a_cardPaid_neverRecorded() { skippedNoCall("card", "not_manual_payment"); }
    @Test void r2b_mixedCard_skipped() { skippedNoCall("mixed_card", "not_manual_payment"); }
    @Test void r2c_mixedGiftCard_skipped() { skippedNoCall("mixed_gift", "not_manual_payment"); }
    @Test void r2d_cardAuthorization_skipped() { skippedNoCall("card_auth", "not_manual_payment"); }
    @Test void r2e_notMarkedPaid_skipped() { skippedNoCall("pending", "not_paid"); }
    @Test void r2f_noTransactions_skipped() { skippedNoCall("none", "not_paid"); }

    // ── r3 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r3_overRefundable_skipped_andTwoRowsOnOnePayment() {
        Req r = refunded(a);
        UUID f = refundRow(a, r, "950.00");
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isEqualTo("skipped:over_refundable");
        assertThat(calls("refundCreateRecord")).isZero();

        Req r2 = refunded(a);
        UUID x = refundRow(a, r2, "600.00");
        UUID y = refundRow(a, r2, "600.00");
        sync.sync(a.tenant, r2.id);
        assertThat(refundAction(r2, x)).isEqualTo("applied");
        assertThat(refundAction(r2, y)).isEqualTo("skipped:over_refundable");
        assertThat(calls("refundCreateRecord")).isEqualTo(1);

        // An earlier Shopify refund on the payment counts against what's left.
        Req r3 = created(a, 1, "refund");
        String g = orderGid(r3);
        String sale = pay.cod(g, "900.00");
        pay.txs.get(g).add(new ShopifyReturnsWriteGateway.PaymentTx("gid://shopify/OrderTransaction/" + IDS.incrementAndGet(),
            "REFUND", "SUCCESS", COD, true, new java.math.BigDecimal("400.00"), sale));
        grade(r3.items.get(0));
        status(r3, "refunded");
        UUID z = refundRow(a, r3, "600.00");
        sync.sync(a.tenant, r3.id);
        assertThat(refundAction(r3, z)).isEqualTo("skipped:over_refundable");
    }

    // ── r4 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r4_ambiguous_notInShopify_neverResent_closeWaits_personResolves() {
        Req r = refunded(a);
        UUID f = refundRow(a, r, "900.00");
        pay.answers.add(ambiguous());
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isEqualTo("failed_ambiguous");
        assertThat(calls("returnClose")).as("the close waits").isZero();
        assertThat(drawer(a, r)).containsEntry("endBlockers", List.of("refund_not_recorded"))
            .containsEntry("canMarkRefundRecorded", true);
        @SuppressWarnings("unchecked") List<Map<String, Object>> rows = (List<Map<String, Object>>) drawer(a, r).get("refunds");
        assertThat(rows).singleElement().satisfies(x -> assertThat(x).containsEntry("state", "unconfirmed"));

        sync.sync(a.tenant, r.id);
        sync.sweepTenant(a.tenant);
        assertThat(calls("refundCreateRecord")).as("never re-sent").isEqualTo(1);
        assertThat(refundAction(r, f)).isEqualTo("failed_ambiguous");

        sync.markRefundRecorded(a.tenant, r.id, a.user);
        assertThat(refundAction(r, f)).isEqualTo("resolved:recorded_by_person");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE tenant_id = ? AND action = " +
            "'shopify_refund_recorded_by_person' AND target_id = ?", Integer.class, a.tenant, r.id.toString())).isEqualTo(1);
        sync.sync(a.tenant, r.id);
        assertThat(returnOf(r).status).isEqualTo("CLOSED");
        assertThat(calls("refundCreateRecord")).isEqualTo(1);
        assertThat(drawer(a, r)).doesNotContainKey("refunds");
        assertThatThrownBy(() -> sync.markRefundRecorded(a.tenant, r.id, a.user)).isInstanceOf(ResponseStatusException.class);
    }

    // ── r5 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r5_ambiguous_landed_confirmedByMarker_sameRun_andLaterRun() {
        Req r = refunded(a);
        UUID f = refundRow(a, r, "900.00");
        pay.applyOnAmbiguous = true;
        pay.answers.add(ambiguous());
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isEqualTo("applied:confirmed_by_readback");
        assertThat(returnOf(r).status).isEqualTo("CLOSED");

        // Later run: the answer was lost, the read-back right after it still missed it; the next run finds it.
        pay.applyOnAmbiguous = false;
        Req r2 = refunded(a);
        UUID f2 = refundRow(a, r2, "900.00");
        pay.answers.add(ambiguous());
        sync.sync(a.tenant, r2.id);
        assertThat(refundAction(r2, f2)).isEqualTo("failed_ambiguous");
        pay.refunds.computeIfAbsent(orderGid(r2), k -> new ArrayList<>()).add(new ShopifyReturnsWriteGateway.OrderRefund(
            "gid://shopify/Refund/77", com.traceability.portal.ShopifyReturnSyncRules.refundNote(r2.reference, f2)));
        sync.sweepTenant(a.tenant);
        assertThat(refundAction(r2, f2)).isEqualTo("applied:confirmed_by_readback");
        assertThat(calls("refundCreateRecord")).isEqualTo(2);
        assertThat(returnOf(r2).status).isEqualTo("CLOSED");
    }

    // ── r6 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r6_definite_retriedUpToFive_sameKey_thenEndGoes() {
        Req r = refunded(a);
        UUID f = refundRow(a, r, "900.00");
        for (int i = 0; i < 7; i++) pay.answers.add(definite());
        for (int i = 0; i < 7; i++) sync.sync(a.tenant, r.id);
        assertThat(calls("refundCreateRecord")).isEqualTo(5);
        assertThat(callsOf("refundCreateRecord")).allSatisfy(c -> assertThat((String) c.getArgument(7)).isEqualTo("traced-refund-" + f));
        assertThat(refundAction(r, f)).isEqualTo("failed");
        assertThat(returnOf(r).status).isEqualTo("CLOSED");
        assertThat(alerts(a)).anySatisfy(x -> assertThat(x.get("request_id")).isEqualTo(r.id));
    }

    @Test
    void r6b_paymentReadFails_noAttemptSpent() {
        Req r = refunded(a);
        UUID f = refundRow(a, r, "900.00");
        pay.readFails = true;
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isNull();
        assertThat(calls("refundCreateRecord")).isZero();
        assertThat(calls("returnClose")).isZero();
        pay.readFails = false;
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isEqualTo("applied");
    }

    // ── r7 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r7_alreadyClosedInShopify_refundStillSent_bySyncAndBySweep() {
        Req r = refunded(a);
        sync.sync(a.tenant, r.id);                         // no refund row yet: processed + closed
        assertThat(action(r, "close", "return")).isEqualTo("applied");
        UUID f = refundRow(a, r, "900.00");
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isEqualTo("applied");

        Req r2 = refunded(a);
        sync.sync(a.tenant, r2.id);
        UUID f2 = refundRow(a, r2, "900.00");
        sync.sweepTenant(a.tenant);
        assertThat(refundAction(r2, f2)).isEqualTo("applied");
        assertThat(calls("refundCreateRecord")).isEqualTo(2);
    }

    // ── r8 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r8_noWriteOrders_skipped_noRead_andAccessDenied() {
        Req r = refunded(b);
        jdbc.update("UPDATE stores SET access_token_scopes = 'read_orders,write_returns' WHERE id = ?", b.store);
        try {
            UUID f = refundRow(b, r, "900.00");
            sync.sync(b.tenant, r.id);
            assertThat(refundAction(r, f)).isEqualTo("skipped:no_permission");
            assertThat(calls("orderPaymentState")).isZero();
            @SuppressWarnings("unchecked") List<Map<String, Object>> rows = (List<Map<String, Object>>) drawer(b, r).get("refunds");
            assertThat(rows).singleElement().satisfies(x -> assertThat(x).containsEntry("state", "record_yourself_permission"));
        } finally {
            jdbc.update("UPDATE stores SET access_token_scopes = " +
                "'read_orders,write_orders,write_inventory,read_products,write_returns,read_merchant_managed_fulfillment_orders' " +
                "WHERE id = ?", b.store);
        }
        Req r2 = refunded(b);
        UUID f2 = refundRow(b, r2, "900.00");
        pay.readDenied = true;
        sync.sync(b.tenant, r2.id);
        assertThat(refundAction(r2, f2)).isEqualTo("skipped:no_permission");
        pay.readDenied = false;
        Req r3 = refunded(b);
        UUID f3 = refundRow(b, r3, "900.00");
        pay.answers.add(denied());
        sync.sync(b.tenant, r3.id);
        assertThat(refundAction(r3, f3)).isEqualTo("skipped:no_permission");
        assertThat(calls("refundCreateRecord")).isEqualTo(1);
    }

    // ── r9 ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r9_voided_neverSent_voidAfterRecorded_lowAlert_noCall_checkedClears() {
        Req r = refunded(a);
        UUID f = refundRow(a, r, "900.00");
        voidRow(a, r, f);
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isNull();
        assertThat(calls("refundCreateRecord")).isZero();
        assertThat(returnOf(r).status).isEqualTo("CLOSED");

        Req e = created(a, 1, "exchange");
        pay.cod(orderGid(e), "900.00");
        grade(e.items.get(0));
        status(e, "exchanged");
        owed(a, e, "150.00");
        UUID g = refundRow(a, e, "150.00");
        sync.sync(a.tenant, e.id);
        assertThat(refundAction(e, g)).isEqualTo("applied");
        int writesBefore = writeOrder().size();
        a.as(() -> { requests.voidRefund(e.id, g, "wrong amount", a.user); return null; });
        sync.sync(a.tenant, e.id);
        assertThat(writeOrder().size()).as("Traced never reverses a refund in Shopify").isEqualTo(writesBefore);
        assertThat(alerts(a)).anySatisfy(x -> {
            assertThat(x.get("request_id")).isEqualTo(e.id);
            assertThat(x).containsEntry("severity", "LOW").containsEntry("check_reason", "refund_voided");
            assertThat((String) x.get("descriptionEn")).contains("voided in Traced but is still recorded in Shopify");
        });
        assertThat(drawer(a, e)).containsEntry("refundVoidedAfterRecorded", true).containsEntry("canMarkChecked", true);
        sync.markChecked(a.tenant, e.id, a.user);
        assertThat(alerts(a)).noneSatisfy(x -> assertThat(x.get("request_id")).isEqualTo(e.id));
    }

    // ── r10 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r10_owedExchange_notBeforeExchanged_recordedAtExchanged() {
        Req e = created(a, 1, "exchange");
        pay.cod(orderGid(e), "900.00");
        grade(e.items.get(0));
        status(e, "received");
        UUID g = refundRow(a, e, "150.00");
        sync.sync(a.tenant, e.id);
        assertThat(refundAction(e, g)).isNull();
        assertThat(calls("refundCreateRecord")).isZero();
        status(e, "exchanged");
        sync.sync(a.tenant, e.id);
        assertThat(refundAction(e, g)).isEqualTo("applied");
        assertThat(writeOrder()).containsSubsequence("returnProcessNotRestocked", "refundCreateRecord", "returnClose");
    }

    @Test
    void r10b_refundRequestNotYetRefunded_nothingSent() {
        Req r = created(a, 1, "refund");
        pay.cod(orderGid(r), "900.00");
        grade(r.items.get(0));
        status(r, "refund_pending");
        UUID f = refundRow(a, r, "900.00");
        sync.sync(a.tenant, r.id);
        assertThat(refundAction(r, f)).isNull();
        assertThat(drawer(a, r)).doesNotContainKey("refunds");
    }

    // ── r11: the payment rule ──────────────────────────────────────────────────────────────────

    @Test
    void r11_refundPlan() {
        java.util.function.BiFunction<String, String, ShopifyReturnsWriteGateway.PaymentTx> cod = (id, amt) ->
            new ShopifyReturnsWriteGateway.PaymentTx(id, "SALE", "SUCCESS", COD, true, new java.math.BigDecimal(amt), null);
        var rules = com.traceability.portal.ShopifyReturnSyncRules.class;
        var two = List.of(cod.apply("p1", "100.00"), cod.apply("p2", "500.00"));
        var plan = com.traceability.portal.ShopifyReturnSyncRules.refundPlan(two, Map.of(), new java.math.BigDecimal("300"));
        assertThat(plan.send()).isTrue();
        assertThat(plan.parentGid()).isEqualTo("p2");
        assertThat(plan.gateway()).isEqualTo(COD);
        assertThat(com.traceability.portal.ShopifyReturnSyncRules.refundPlan(two,
            Map.of("p2", new java.math.BigDecimal("300")), new java.math.BigDecimal("300")).skipReason()).isEqualTo("over_refundable");
        var failedSale = List.of(new ShopifyReturnsWriteGateway.PaymentTx("x", "SALE", "FAILURE", "shopify_payments", false,
            new java.math.BigDecimal("900"), null), cod.apply("p1", "900.00"));
        assertThat(com.traceability.portal.ShopifyReturnSyncRules.refundPlan(failedSale, Map.of(),
            new java.math.BigDecimal("900")).send()).as("a failed card attempt doesn't count").isTrue();
        var storeCredit = List.of(cod.apply("p1", "500.00"), new ShopifyReturnsWriteGateway.PaymentTx("s", "SALE", "SUCCESS",
            "shopify_store_credit", true, new java.math.BigDecimal("100"), null));
        assertThat(com.traceability.portal.ShopifyReturnSyncRules.refundPlan(storeCredit, Map.of(),
            new java.math.BigDecimal("100")).skipReason()).isEqualTo("not_manual_payment");
        assertThat(rules).isNotNull();
    }
}
