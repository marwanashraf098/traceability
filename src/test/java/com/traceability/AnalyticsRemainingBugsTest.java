package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.ShipmentSettlement;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Analytics remaining bugs (2026-11-28, branch analytics/remaining-bugs), one section per slice:
 * 1 COD not-fulfilled orders are netted of Bosta's fee; 3 multi-item dashboard exchanges count their items;
 * 4 a line with no price is "price unknown" (never the catalog price) and V249 repairs lines from the order's REST raw;
 * 5 cleanup (native exchanges, shadow legs in Money, server-side best / losing / dead stock, deleted legs, cost by pieces,
 * approved exchange requests only); 6 a store with no Bosta account that ships with its own courier is measured from its
 * own legs (a store with Bosta keeps today's behaviour). Realistic fixtures: bare 10-digit tracking
 * numbers, settlement columns written by the real writer, two tenants + a same-tenant positive control.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class AnalyticsRemainingBugsTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
    }

    static final ZoneId CAIRO = ZoneId.of("Africa/Cairo");
    static final AtomicLong SEQ = new AtomicLong(7_200_000_000L + System.nanoTime() % 100_000_000L);

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired EncryptionService encryption;

    @AfterEach
    void clearContext() {
        TenantContext.clear();
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    static Instant cairo(int y, int m, int d, int h) {
        return LocalDateTime.of(y, m, d, h, 0).atZone(CAIRO).toInstant();
    }

    static Instant ago(Duration d) {
        return Instant.now().minus(d);
    }

    /** A bare 10-digit Bosta tracking number, as Bosta prints it. */
    static String tracking() {
        return String.valueOf(SEQ.incrementAndGet());
    }

    final class T {
        final UUID id = UUID.randomUUID();
        final UUID owner = UUID.randomUUID();
        final UUID store = UUID.randomUUID();
        final UUID product = UUID.randomUUID();
        final UUID main = UUID.randomUUID();
        final String ownerToken;

        T(String name) {
            jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, name);
            jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                        "VALUES (?, ?, 'Owner', ?, 'x', 'owner')", owner, id, "owner+" + owner + "@remaining.test");
            jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, orders_ingest_from) " +
                        "VALUES (?, ?, 'shopify', ?, 'connected', ?)",
                        store, id, "remaining-" + id + ".myshopify.com", Timestamp.from(cairo(2026, 1, 1, 0)));
            jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
                        product, id, store, "P-" + product);
            jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", main, id);
            ownerToken = jwt.issueAccessToken(owner, id, "owner");
        }

        /** A piece of the order line (allocation packed), or an available piece at Main when orderItem is null. */
        String piece(UUID variant, UUID orderItem) {
            String p = "RB" + SEQ.incrementAndGet();
            jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?::piece_status, ?)", p, id, variant, "PC-" + p, p,
                        orderItem == null ? "available" : "return_pending_inspection", orderItem == null ? main : null);
            if (orderItem != null) {
                jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')",
                            id, orderItem, p);
            }
            return p;
        }

        void returnReceived(String piece, UUID order, String metadata) {
            jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, order_id, from_status, to_status, metadata) " +
                        "VALUES (?, ?, 'return_received', ?, 'delivered', 'return_pending_inspection', ?::jsonb)",
                        id, piece, order, metadata);
        }

        /** A dashboard exchange (no request) matched to the order; inboundVariant null for a multi-item one. */
        UUID dashboardExchange(UUID order, UUID inboundVariant) {
            return jdbc.queryForObject(
                "INSERT INTO exchanges (tenant_id, tracking_number, status, inbound_variant_id, matched_order_id, raw) " +
                "VALUES (?, ?, 'matched', ?, ?, '{}'::jsonb) RETURNING id", UUID.class,
                id, tracking(), inboundVariant, order);
        }

        /** An exchange_items row, as ExchangeService.mapItems writes it. */
        void exchangeItem(UUID exchange, String direction, UUID variant, int qty) {
            jdbc.update("INSERT INTO exchange_items (tenant_id, exchange_id, direction, variant_id, quantity, mapped_by) " +
                        "VALUES (?, ?, ?, ?, ?, ?)", id, exchange, direction, variant, qty, owner);
        }

        /** A delivered Bosta Send for the order, delivered {@code daysAgo} days ago. */
        void delivered(UUID order, int daysAgo) {
            Leg l = leg(order, "forward", "delivered", quoted(10, 500, 50, "Cairo"));
            set(l, "delivered_at = ?", ts(ago(Duration.ofDays(daysAgo))));
        }

        void bostaAccount() {
            jdbc.update("INSERT INTO courier_accounts (tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
                        "VALUES (?, 'bosta', ?, ?, 'active')", id, encryption.encrypt("k-" + id), "h-" + id);
        }

        UUID variant(String sku) {
            UUID v = UUID.randomUUID();
            jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, sku, title, price) " +
                        "VALUES (?, ?, ?, ?, ?, ?, 100)", v, id, product, "gid://shopify/ProductVariant/" + SEQ.incrementAndGet(),
                        sku, sku);
            return v;
        }

        UUID order(Instant placedAt) {
            return orderRaw(placedAt, "new", "{}");
        }

        UUID orderRaw(Instant placedAt, String status, String raw) {
            UUID o = UUID.randomUUID();
            jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, raw) " +
                        "VALUES (?, ?, ?, ?, ?, ?::order_status, ?, ?::jsonb)",
                        o, id, store, "gid://shopify/Order/" + SEQ.incrementAndGet(), "#" + (SEQ.get() % 100000),
                        status, Timestamp.from(placedAt), raw);
            return o;
        }

        /** A REST-shaped Shopify line (V149 reads price / quantity / current_quantity / discounts). */
        UUID line(UUID order, UUID variant, int qty, String price) {
            UUID li = UUID.randomUUID();
            long lineId = SEQ.incrementAndGet();
            jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, external_id, raw) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)", li, id, order, variant, qty, "gid://shopify/LineItem/" + lineId,
                        "{\"id\":" + lineId + ",\"price\":\"" + price + "\",\"quantity\":" + qty +
                        ",\"current_quantity\":" + qty + ",\"discount_allocations\":[]}");
            return li;
        }

        /** A Bosta leg; its settlement columns are written by the real writer from {@code raw}. */
        Leg leg(UUID order, String leg, String state, String raw) {
            UUID s = UUID.randomUUID();
            String tn = tracking();
            jdbc.update("INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state, shipment_leg, raw, " +
                        "provider_state) VALUES (?, ?, ?, ?, ?::shipment_internal_state, ?, ?::jsonb, " +
                        "(?::jsonb #>> '{state,code}')::int)", s, id, order, tn, state, leg, raw, raw);
            ShipmentSettlement.apply(jdbc, s, ShipmentSettlementTest.json(raw));
            return new Leg(s, tn);
        }

        Leg forward(Instant placedAt, String state, String raw) {
            return leg(order(placedAt), "forward", state, raw);
        }
    }

    record Leg(UUID id, String tn) {}

    void set(Leg l, String assignments, Object... args) {
        Object[] all = Arrays.copyOf(args, args.length + 1);
        all[args.length] = l.id();
        jdbc.update("UPDATE shipments SET " + assignments + " WHERE id = ?", all);
    }

    static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    private String base() { return "http://localhost:" + port; }

    Map<String, Object> ok(T t, String pathAndQuery) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t.ownerToken);
        ResponseEntity<Map> r = rest.exchange(base() + pathAndQuery, HttpMethod.GET, new HttpEntity<>(h), Map.class);
        assertThat(r.getStatusCode()).as("body: %s", r.getBody()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked") Map<String, Object> body = r.getBody();
        return body;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> m(Map<String, Object> body, String key) {
        return (Map<String, Object>) body.get(key);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Map<String, Object> body, String key) {
        return (List<Map<String, Object>>) body.get(key);
    }

    static long n(Map<String, Object> m, String key) {
        return ((Number) m.get(key)).longValue();
    }

    static BigDecimal dec(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? null : new BigDecimal(v.toString());
    }

    /** An unsettled Bosta leg: type, COD, quoted shipmentFees (fee estimate = quote × 1.14), drop-off city. */
    static String quoted(int type, int cod, int quote, String city) {
        return "{\"type\":{\"code\":" + type + "},\"cod\":" + cod + ",\"shipmentFees\":" + quote +
               ",\"dropOffAddress\":{\"city\":{\"_id\":\"id-" + city + "\",\"name\":\"" + city + "\"}}," +
               "\"wallet\":{\"cashCycle\":null,\"cashout\":{\"next_cashout_date\":null}}}";
    }

    static final String CAIRO_COD = "{\"payment_gateway_names\":[\"Cash on Delivery (COD)\"],\"shipping_address\":{\"province_code\":\"C\"}}";
    static final String CAIRO_CARD = "{\"payment_gateway_names\":[\"Paymob\"],\"shipping_address\":{\"province_code\":\"C\"}}";

    /**
     * Cairo's success rate 3 / 5 = 0.6 (3 delivered, 1 refused RTO, 1 lost); typical Send fee = quote × 1.14.
     */
    void cairoRate(T t, int quote) {
        Instant recent = ago(Duration.ofDays(3));
        for (int i = 0; i < 3; i++) {
            Leg d = t.forward(recent, "delivered", quoted(10, 500, quote, "Cairo"));
            set(d, "delivered_at = ?", ts(ago(Duration.ofDays(2))));
        }
        t.forward(recent, "returned", quoted(20, 0, quote, "Cairo"));
        t.forward(recent, "lost", quoted(10, 500, quote, "Cairo"));
    }

    // ── slice 1: COD not-fulfilled orders are netted of Bosta's fee ──────────

    @Test
    void s1_codNotFulfilled_subtractsLegFeeElseTypicalFee_perTenant() {
        T a = new T("COD-Fee-A");
        a.bostaAccount();
        cairoRate(a, 50);                                         // rate 0.6, typical fee 57.00
        UUID va = a.variant("COD-A");
        Instant recent = ago(Duration.ofDays(1));
        UUID noLeg = a.orderRaw(recent, "new", CAIRO_COD);        // 200 × 0.6 − 57.00 (typical)
        a.line(noLeg, va, 1, "200.00");
        UUID booked = a.orderRaw(recent, "new", CAIRO_COD);       // 500 × 0.6 − 68.40 (its leg's quote 60)
        a.line(booked, va, 1, "500.00");
        a.leg(booked, "forward", "created", quoted(10, 500, 60, "Cairo"));
        // Same-tenant positive control: a prepaid order still counts −fee only, as before.
        UUID card = a.orderRaw(recent, "new", CAIRO_CARD);        // −57.00
        a.line(card, va, 1, "300.00");

        T b = new T("COD-Fee-B");
        b.bostaAccount();
        cairoRate(b, 80);                                         // rate 0.6, typical fee 91.20
        UUID vb = b.variant("COD-B");
        UUID bCod = b.orderRaw(recent, "new", CAIRO_COD);         // 200 × 0.6 − 91.20 (B's own typical fee)
        b.line(bCod, vb, 1, "200.00");

        Map<String, Object> nfa = m(ok(a, "/api/v1/analytics/money/pipeline?period=7d"), "notFulfilled");
        assertThat(n(nfa, "count")).isEqualTo(3);
        assertThat(dec(nfa, "value")).isEqualByComparingTo("1000.00");
        assertThat(dec(nfa, "expected")).isEqualByComparingTo("237.60");   // 63.00 + 231.60 − 57.00
        assertThat(dec(nfa, "fees")).isEqualByComparingTo("182.40");       // 57.00 + 68.40 + 57.00
        assertThat(n(nfa, "feesEstimated")).isEqualTo(3);
        assertThat(n(nfa, "prepaid")).isEqualTo(1);

        Map<String, Object> nfb = m(ok(b, "/api/v1/analytics/money/pipeline?period=7d"), "notFulfilled");
        assertThat(n(nfb, "count")).isEqualTo(1);
        assertThat(dec(nfb, "expected")).isEqualByComparingTo("28.80");
        assertThat(dec(nfb, "fees")).isEqualByComparingTo("91.20");
        assertThat(n(nfb, "prepaid")).isZero();
    }

    // ── slice 3: multi-item dashboard exchanges count their items ────────────

    static final String EXCHANGE_MATCH = "{\"return_kind\":\"exchange_match\"}";

    String last30() {
        LocalDate today = LocalDate.now(CAIRO);
        return "from=" + today.minusDays(29) + "&to=" + today;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> byVariant(Map<String, Object> body, String key) {
        Map<String, Map<String, Object>> out = new HashMap<>();
        for (Map<String, Object> r : (List<Map<String, Object>>) body.get(key)) out.put((String) r.get("variantId"), r);
        return out;
    }

    /** One delivered order of 2 × a, 1 × b, 1 × c; a multi-item exchange takes back 2 × a + 1 × b; c is a real return. */
    record Multi(UUID a, UUID b, UUID c) {}

    Multi multiExchange(T t) {
        UUID a = t.variant("MX-A"), b = t.variant("MX-B"), c = t.variant("MX-C"), out = t.variant("MX-OUT");
        UUID o = t.order(ago(Duration.ofDays(10)));
        UUID la = t.line(o, a, 2, "400.00"), lb = t.line(o, b, 1, "350.00"), lc = t.line(o, c, 1, "300.00");
        t.delivered(o, 8);
        UUID x = t.dashboardExchange(o, null);            // multi-item: inbound_variant_id stays NULL
        t.exchangeItem(x, "out", out, 3);
        t.exchangeItem(x, "in", a, 2);
        t.exchangeItem(x, "in", b, 1);
        // The return scan labels every delivered piece of the order 'exchange_match' (order-scoped).
        t.returnReceived(t.piece(a, la), o, EXCHANGE_MATCH);
        t.returnReceived(t.piece(a, la), o, EXCHANGE_MATCH);
        t.returnReceived(t.piece(b, lb), o, EXCHANGE_MATCH);
        t.returnReceived(t.piece(c, lc), o, EXCHANGE_MATCH);
        for (UUID v : List.of(a, b, c)) t.piece(v, null);  // in stock, so Stock lists the variant
        return new Multi(a, b, c);
    }

    @Test
    void s3_multiItemDashboardExchange_countsItsItemsAsExchanged_notAsReturns() {
        T t = new T("Multi-Exchange-A");
        t.bostaAccount();
        Multi mx = multiExchange(t);

        // Same-tenant controls, unchanged: a single dashboard exchange (1 unit of its inbound variant), and a
        // single exchange mapped through mapItems (one 'in' row of 1, inbound_variant_id filled too).
        UUID single = t.variant("SX-1"), mapped = t.variant("SX-MAP");
        UUID os = t.order(ago(Duration.ofDays(10)));
        UUID ls = t.line(os, single, 1, "250.00");
        t.delivered(os, 8);
        t.dashboardExchange(os, single);
        t.returnReceived(t.piece(single, ls), os, EXCHANGE_MATCH);
        UUID om = t.order(ago(Duration.ofDays(10)));
        UUID lm = t.line(om, mapped, 1, "250.00");
        t.delivered(om, 8);
        UUID xm = t.dashboardExchange(om, mapped);
        t.exchangeItem(xm, "in", mapped, 1);
        t.returnReceived(t.piece(mapped, lm), om, EXCHANGE_MATCH);
        t.piece(single, null);
        t.piece(mapped, null);

        // Another tenant's multi-item exchange never reaches this one.
        T other = new T("Multi-Exchange-B");
        other.bostaAccount();
        Multi bx = multiExchange(other);

        Map<String, Map<String, Object>> sales = byVariant(ok(t, "/api/v1/analytics/sales/variants?" + last30()), "variants");
        assertThat(n(sales.get(mx.a().toString()), "returnedUnits")).as("exchanged, not returned").isZero();
        assertThat(n(sales.get(mx.b().toString()), "returnedUnits")).isZero();
        assertThat(n(sales.get(mx.c().toString()), "returnedUnits")).as("the real return").isEqualTo(1);
        assertThat(n(sales.get(single.toString()), "returnedUnits")).isZero();
        assertThat(n(sales.get(mapped.toString()), "returnedUnits")).isZero();

        Map<String, Map<String, Object>> stock = byVariant(ok(t, "/api/v1/analytics/stock/variants"), "variants");
        assertThat(n(stock.get(mx.a().toString()), "exchangedUnits90")).isEqualTo(2);
        assertThat(n(stock.get(mx.b().toString()), "exchangedUnits90")).isEqualTo(1);
        assertThat(n(stock.get(mx.c().toString()), "exchangedUnits90")).isZero();
        assertThat(n(stock.get(single.toString()), "exchangedUnits90")).isEqualTo(1);
        assertThat(n(stock.get(mapped.toString()), "exchangedUnits90")).isEqualTo(1);
        assertThat(stock).doesNotContainKey(bx.a().toString());

        Map<String, Map<String, Object>> stockB = byVariant(ok(other, "/api/v1/analytics/stock/variants"), "variants");
        assertThat(n(stockB.get(bx.a().toString()), "exchangedUnits90")).isEqualTo(2);
    }

    // ── slice 4: line prices — repaired from the order's REST raw (V249), never the catalog price ─────

    /** A line as the pre-V156 GraphQL re-import left it: {gid, quantity, variantGid} — no price. */
    UUID graphqlLine(T t, UUID order, UUID variant, long lineId, int qty, String extraJson) {
        UUID li = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, external_id, raw) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)", li, t.id, order, variant, qty, "gid://shopify/LineItem/" + lineId,
                    "{\"gid\":\"gid://shopify/LineItem/" + lineId + "\",\"quantity\":" + qty +
                    ",\"variantGid\":\"gid://shopify/ProductVariant/" + lineId + "\"" + extraJson + "}");
        return li;
    }

    /** The order's REST payload (orders/* webhook): its line_items, shipping 90, COD. */
    static String restOrder(long[] lineIds, String[] prices) {
        StringBuilder sb = new StringBuilder("{\"payment_gateway_names\":[\"Cash on Delivery (COD)\"],")
            .append("\"current_shipping_price_set\":{\"shop_money\":{\"amount\":\"90.00\"}},\"line_items\":[");
        for (int i = 0; i < lineIds.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(lineIds[i]).append(",\"admin_graphql_api_id\":\"gid://shopify/LineItem/")
              .append(lineIds[i]).append("\",\"price\":\"").append(prices[i])
              .append("\",\"quantity\":1,\"current_quantity\":1,\"discount_allocations\":[]}");
        }
        return sb.append("]}").toString();
    }

    int runV249() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("db/migration/V249__order_item_rest_line_raw.sql")) {
            return jdbc.update(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    Map<String, Object> orderRow(T t, UUID order) {
        String number = jdbc.queryForObject("SELECT number FROM orders WHERE id = ?", String.class, order);
        return list(ok(t, "/api/v1/analytics/orders?" + last30() + "&size=200"), "orders").stream()
            .filter(r -> number.equals(r.get("name"))).findFirst().orElseThrow();
    }

    @Test
    void s4_unpricedLine_isPriceUnknownNotCatalog_thenV249RepairsItFromTheOrdersRestRaw() throws Exception {
        T t = new T("Prices-A");
        t.bostaAccount();
        UUID a = t.variant("SN-A"), b = t.variant("SN-B");
        jdbc.update("UPDATE variants SET price = 550 WHERE id = ?", a);       // today's catalog prices — never used
        jdbc.update("UPDATE variants SET price = 500 WHERE id = ?", b);
        long la = SEQ.incrementAndGet(), lb = SEQ.incrementAndGet();
        // #2212125474's shape: Shopify charged 392.86 + 357.14 + 90 shipping = 840.
        UUID o = t.orderRaw(ago(Duration.ofDays(5)), "new", restOrder(new long[]{la, lb}, new String[]{"392.86", "357.14"}));
        graphqlLine(t, o, a, la, 1, "");
        graphqlLine(t, o, b, lb, 1, "");
        // A GraphQL line carrying Shopify's paid price (the import's paid_unit_price key) is priced, not unknown.
        UUID paid = t.variant("AS-PAID");
        jdbc.update("UPDATE variants SET price = 999 WHERE id = ?", paid);
        UUID op = t.orderRaw(ago(Duration.ofDays(5)), "new", "{\"lineItems\":{\"edges\":[]}}");
        graphqlLine(t, op, paid, SEQ.incrementAndGet(), 1, ",\"paid_unit_price\":\"1700.0\"");
        // No price anywhere (order raw is GraphQL-shaped too): unknown, 0 — the Little Toes case.
        UUID none = t.variant("LT-NONE");
        UUID on = t.orderRaw(ago(Duration.ofDays(5)), "new", "{\"lineItems\":{\"edges\":[]}}");
        graphqlLine(t, on, none, SEQ.incrementAndGet(), 1, "");
        // Same-tenant control: a normal REST line keeps its price.
        UUID rest = t.variant("REST-OK");
        UUID orr = t.orderRaw(ago(Duration.ofDays(5)), "new", "{}");
        t.line(orr, rest, 1, "280.00");
        // A GDPR-redacted order is never touched by the repair.
        UUID red = t.variant("RED");
        long lr = SEQ.incrementAndGet();
        UUID ored = t.orderRaw(ago(Duration.ofDays(5)), "new", restOrder(new long[]{lr}, new String[]{"410.00"}));
        UUID redLine = graphqlLine(t, ored, red, lr, 1, "");
        jdbc.update("UPDATE orders SET pii_redacted_at = now() WHERE id = ?", ored);
        // Another tenant's unpriced line.
        T other = new T("Prices-B");
        UUID ob = other.variant("B-1");
        long lob = SEQ.incrementAndGet();
        UUID oo = other.orderRaw(ago(Duration.ofDays(5)), "new", restOrder(new long[]{lob}, new String[]{"120.00"}));
        graphqlLine(other, oo, ob, lob, 1, "");

        // Before the repair: never the catalog price — unknown lines count 0 and are flagged.
        Map<String, Map<String, Object>> sales = byVariant(ok(t, "/api/v1/analytics/sales/variants?" + last30()), "variants");
        assertThat(dec(sales.get(a.toString()), "grossRevenue")).isEqualByComparingTo("0");
        assertThat(n(sales.get(a.toString()), "approximateLines")).isEqualTo(1);
        assertThat(dec(sales.get(paid.toString()), "grossRevenue")).isEqualByComparingTo("1700.00");
        assertThat(n(sales.get(paid.toString()), "approximateLines")).isZero();
        assertThat(dec(sales.get(none.toString()), "grossRevenue")).isEqualByComparingTo("0");
        assertThat(n(sales.get(none.toString()), "approximateLines")).isEqualTo(1);
        assertThat(dec(sales.get(rest.toString()), "grossRevenue")).isEqualByComparingTo("280.00");
        assertThat(dec(orderRow(t, o), "total")).isEqualByComparingTo("90.00");      // lines unknown + shipping

        // V249: every unpriced line its order's REST raw holds is filled, in every tenant; idempotent.
        assertThat(runV249()).isEqualTo(3);                                            // A's two + B's one
        assertThat(runV249()).isZero();
        assertThat(jdbc.queryForObject("SELECT unit_price FROM order_items WHERE id = ?", BigDecimal.class, redLine)).isNull();

        sales = byVariant(ok(t, "/api/v1/analytics/sales/variants?" + last30()), "variants");
        assertThat(dec(sales.get(a.toString()), "grossRevenue")).isEqualByComparingTo("392.86");
        assertThat(dec(sales.get(b.toString()), "grossRevenue")).isEqualByComparingTo("357.14");
        assertThat(n(sales.get(a.toString()), "approximateLines")).isZero();
        assertThat(n(sales.get(none.toString()), "approximateLines")).isEqualTo(1);    // still unknown
        Map<String, Object> fin = orderRow(t, o);
        assertThat(dec(fin, "lines")).isEqualByComparingTo("750.00");
        assertThat(dec(fin, "total")).isEqualByComparingTo("840.00");
        Map<String, Map<String, Object>> salesB = byVariant(ok(other, "/api/v1/analytics/sales/variants?" + last30()), "variants");
        assertThat(dec(salesB.get(ob.toString()), "grossRevenue")).isEqualByComparingTo("120.00");
        assertThat(salesB).doesNotContainKey(a.toString());
    }

    // ── slice 5: cleanup ─────────────────────────────────────────────────────

    /** A settled, paid Bosta payload (prod shape). */
    static String paid(int type, String cod, String fees) {
        BigDecimal dep = new BigDecimal(cod).subtract(new BigDecimal(fees));
        return "{\"type\":{\"code\":" + type + "},\"state\":{\"code\":45},\"cod\":" + cod +
               ",\"dropOffAddress\":{\"city\":{\"_id\":\"id-Cairo\",\"name\":\"Cairo\"}}" +
               ",\"wallet\":{\"cashCycle\":{\"_id\":" + SEQ.incrementAndGet() +
               ",\"deposited_at\":\"" + Instant.now().minus(Duration.ofDays(2)) + "\",\"deposited_amt\":" + dep.toPlainString() +
               ",\"cod\":\"" + cod + "\",\"bosta_fees\":\"" + fees + "\"}," +
               "\"cashout\":{\"transaction_id\":\"WEDCOD" + SEQ.get() + "\"}}}";
    }

    /** A REST order raw: one fulfillment of the line, one refund of it (restock 'return') after it. */
    static String fulfilledAndReturned(long lineId) {
        Instant f = Instant.now().minus(Duration.ofDays(8)), r = Instant.now().minus(Duration.ofDays(3));
        return "{\"fulfillments\":[{\"created_at\":\"" + f + "\",\"status\":\"success\",\"line_items\":[{\"id\":" + lineId + "}]}]," +
               "\"refunds\":[{\"created_at\":\"" + r + "\",\"refund_line_items\":[{\"line_item_id\":" + lineId +
               ",\"quantity\":1,\"restock_type\":\"return\"}]}]}";
    }

    /** A REST line with current_quantity (Shopify lowers it on a refund). */
    UUID restLine(T t, UUID order, UUID variant, long lineId, int qty, int current, String price, String exchangeLineGid) {
        UUID li = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, external_id, raw, shopify_exchange_line_gid) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)", li, t.id, order, variant, qty, "gid://shopify/LineItem/" + lineId,
                    "{\"id\":" + lineId + ",\"price\":\"" + price + "\",\"quantity\":" + qty + ",\"current_quantity\":" + current +
                    ",\"discount_allocations\":[]}", exchangeLineGid);
        return li;
    }

    /** A mirrored Shopify Return on the order, one return line of the original line; exchange lines if exchangeQty > 0. */
    UUID shopifyReturn(T t, UUID order, long originalLineId, int qty, String status, int exchangeQty) {
        UUID r = UUID.randomUUID();
        String gid = "gid://shopify/Return/" + SEQ.incrementAndGet();
        String orderGid = jdbc.queryForObject("SELECT external_id FROM orders WHERE id = ?", String.class, order);
        jdbc.update("INSERT INTO shopify_returns (id, tenant_id, store_id, return_gid, order_id, order_gid, name, status, raw) " +
                    "VALUES (?, ?, ?, ?, ?, ?, '#R1', ?, '{}'::jsonb)", r, t.id, t.store, gid, order, orderGid, status);
        jdbc.update("INSERT INTO shopify_return_lines (tenant_id, return_id, line_gid, order_line_gid, quantity, raw) " +
                    "VALUES (?, ?, ?, ?, ?, '{}'::jsonb)", t.id, r, "gid://shopify/ReturnLineItem/" + SEQ.incrementAndGet(),
                    "gid://shopify/LineItem/" + originalLineId, qty);
        if (exchangeQty > 0) {
            jdbc.update("INSERT INTO shopify_exchange_lines (tenant_id, return_id, line_gid, quantity, raw) " +
                        "VALUES (?, ?, ?, ?, '{}'::jsonb)", t.id, r, "gid://shopify/ExchangeLineItem/" + SEQ.incrementAndGet(), exchangeQty);
        }
        return r;
    }

    @Test
    void s5_nativeShopifyExchange_replacementIsNotASale_theItemBackIsExchangedNotReturned() {
        T t = new T("Native-Exchange-A");
        t.bostaAccount();
        UUID orig = t.variant("NX-ORIG"), repl = t.variant("NX-REPL"), refunded = t.variant("NX-REFUND");
        // Exchanged in Shopify: the original line refunded as a 'return', the replacement added as an exchange line.
        long lo = SEQ.incrementAndGet(), lx = SEQ.incrementAndGet();
        UUID o = t.orderRaw(ago(Duration.ofDays(10)), "new", fulfilledAndReturned(lo));
        restLine(t, o, orig, lo, 1, 0, "2000.00", null);
        restLine(t, o, repl, lx, 1, 1, "2000.00", "gid://shopify/ExchangeLineItem/" + SEQ.incrementAndGet());
        t.delivered(o, 8);
        shopifyReturn(t, o, lo, 1, "OPEN", 1);
        // Same-tenant control: a Shopify return with NO exchange line is still a customer return.
        long lr = SEQ.incrementAndGet();
        UUID or = t.orderRaw(ago(Duration.ofDays(10)), "new", fulfilledAndReturned(lr));
        restLine(t, or, refunded, lr, 1, 0, "900.00", null);
        t.delivered(or, 8);
        shopifyReturn(t, or, lr, 1, "OPEN", 0);
        // A DECLINED exchange return exchanges nothing.
        UUID declined = t.variant("NX-DECLINED");
        long ld = SEQ.incrementAndGet();
        UUID od = t.orderRaw(ago(Duration.ofDays(10)), "new", fulfilledAndReturned(ld));
        restLine(t, od, declined, ld, 1, 0, "700.00", null);
        t.delivered(od, 8);
        shopifyReturn(t, od, ld, 1, "DECLINED", 1);
        for (UUID v : List.of(orig, repl, refunded, declined)) t.piece(v, null);
        // Another tenant's native exchange.
        T other = new T("Native-Exchange-B");
        UUID ob = other.variant("NXB");
        long lob = SEQ.incrementAndGet();
        UUID oob = other.orderRaw(ago(Duration.ofDays(10)), "new", fulfilledAndReturned(lob));
        restLine(other, oob, ob, lob, 1, 0, "500.00", null);
        shopifyReturn(other, oob, lob, 1, "OPEN", 1);

        Map<String, Map<String, Object>> sales = byVariant(ok(t, "/api/v1/analytics/sales/variants?" + last30()), "variants");
        assertThat(n(sales.get(orig.toString()), "soldUnits")).isEqualTo(1);
        assertThat(n(sales.get(orig.toString()), "returnedUnits")).as("exchanged, not returned").isZero();
        assertThat(sales).as("the replacement line is not a sale").doesNotContainKey(repl.toString());
        assertThat(n(sales.get(refunded.toString()), "returnedUnits")).isEqualTo(1);
        assertThat(n(sales.get(declined.toString()), "returnedUnits")).isEqualTo(1);

        Map<String, Map<String, Object>> stock = byVariant(ok(t, "/api/v1/analytics/stock/variants"), "variants");
        assertThat(n(stock.get(orig.toString()), "exchangedUnits90")).isEqualTo(1);
        assertThat(n(stock.get(refunded.toString()), "exchangedUnits90")).isZero();
        assertThat(n(stock.get(declined.toString()), "exchangedUnits90")).isZero();
        assertThat(n(stock.get(repl.toString()), "soldUnits30")).isZero();
    }

    /** A Shopify-native exchange's shadow order (internal:shopify-exchange:) of {@code original}. */
    UUID shadowOrder(T t, UUID original) {
        UUID ret = shopifyReturn(t, original, SEQ.incrementAndGet(), 1, "OPEN", 1);
        UUID o = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, raw, origin) " +
                    "VALUES (?, ?, ?, ?, ?, 'confirmed', ?, '{}'::jsonb, 'shopify_exchange')", o, t.id, t.store,
                    "internal:shopify-exchange:" + SEQ.incrementAndGet(), "#SX-X1", Timestamp.from(ago(Duration.ofDays(6))));
        jdbc.update("INSERT INTO shopify_exchange_shadows (tenant_id, store_id, return_id, order_id, original_order_id, x_index, approved_at) " +
                    "VALUES (?, ?, ?, ?, ?, (SELECT COUNT(*) + 1 FROM shopify_exchange_shadows WHERE original_order_id = ?), now())",
                    t.id, t.store, ret, o, original, original);
        return o;
    }

    @Test
    void s5_bostaLegOnAShadowOrder_isInMoneyOnItsOriginal_portalPreConnectStaysOut() {
        T t = new T("Shadow-Money-A");
        t.bostaAccount();
        UUID v = t.variant("SM-1");
        UUID original = t.orderRaw(ago(Duration.ofDays(10)), "new", "{}");
        t.line(original, v, 1, "1500.00");
        Leg send = t.leg(original, "forward", "delivered", paid(10, "1500.00", "104.88"));
        set(send, "delivered_at = ?", ts(ago(Duration.ofDays(8))));
        // S3d: the exchange's Bosta Send is linked to the shadow order.
        UUID shadow = shadowOrder(t, original);
        Leg shadowSend = t.leg(shadow, "forward", "delivered", paid(10, "0.00", "91.20"));
        set(shadowSend, "delivered_at = ?", ts(ago(Duration.ofDays(2))));
        // A returns-portal pre-connect row's leg never enters Money.
        UUID portal = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, raw, origin, shopify_order_gid) " +
                    "VALUES (?, ?, ?, ?, '#PRE', 'delivered', ?, '{}'::jsonb, 'portal_pre_connect', ?)", portal, t.id, t.store,
                    "internal:portal:" + UUID.randomUUID(), Timestamp.from(ago(Duration.ofDays(9))), "gid://shopify/Order/" + SEQ.incrementAndGet());
        Leg pre = t.leg(portal, "forward", "delivered", paid(10, "800.00", "77.52"));
        set(pre, "delivered_at = ?", ts(ago(Duration.ofDays(3))));
        // ...and a pre-connect row's leg with the courier never enters In transit either; the shadow's does.
        UUID portal2 = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, raw, origin, shopify_order_gid) " +
                    "VALUES (?, ?, ?, ?, '#PRE2', 'new', ?, '{}'::jsonb, 'portal_pre_connect', ?)", portal2, t.id, t.store,
                    "internal:portal:" + UUID.randomUUID(), Timestamp.from(ago(Duration.ofDays(4))), "gid://shopify/Order/" + SEQ.incrementAndGet());
        t.leg(portal2, "forward", "with_courier", quoted(10, 650, 50, "Cairo"));
        t.leg(shadowOrder(t, original), "forward", "with_courier", quoted(10, 0, 40, "Cairo"));
        // Another tenant's shadow leg.
        T other = new T("Shadow-Money-B");
        other.bostaAccount();
        UUID ob = other.orderRaw(ago(Duration.ofDays(10)), "new", "{}");
        Leg otherLeg = other.leg(shadowOrder(other, ob), "forward", "delivered", paid(10, "0.00", "60.00"));
        set(otherLeg, "delivered_at = ?", ts(ago(Duration.ofDays(2))));

        Map<String, Object> fees = ok(t, "/api/v1/analytics/money/fees?" + last30());
        assertThat(dec(m(fees, "total"), "amount")).as("the original's Send + the shadow's Send, never the portal row")
            .isEqualByComparingTo("196.08");
        assertThat(n(m(fees, "shipping"), "legs")).isEqualTo(2);
        Map<String, Object> pipe = ok(t, "/api/v1/analytics/money/pipeline?period=7d");
        assertThat(n(m(pipe, "inTransit"), "count")).as("the shadow's leg, never the portal row's").isEqualTo(1);
        assertThat(dec(m(pipe, "inTransit"), "value")).isEqualByComparingTo("0.00");
        assertThat(dec(m(ok(other, "/api/v1/analytics/money/fees?" + last30()), "total"), "amount")).isEqualByComparingTo("60.00");
        // Order finances: the shadow's Bosta fee is on the ORIGINAL order (SettlementSql.shadowOriginal), apart from its
        // own Send's fee — like an exchange trip (exchangeFees, never in bostaFees / total / net).
        Map<String, Object> fin = orderRow(t, original);
        assertThat(dec(fin, "bostaFees")).isEqualByComparingTo("104.88");
        assertThat(dec(fin, "exchangeFees")).isEqualByComparingTo("136.80");    // both shadows' Sends: 91.20 + 45.60 (quote 40)
    }

    @Test
    void s5_bestAndLosingAndDeadStock_overEveryRow_notJustTheReturnedOnes() {
        T t = new T("Caps-A");
        t.bostaAccount();
        UUID best = t.variant("CAP-BEST"), mid = t.variant("CAP-MID"), losing = t.variant("CAP-LOSE");
        jdbc.update("UPDATE variants SET unit_cost = 100 WHERE id IN (?, ?)", best, mid);
        jdbc.update("UPDATE variants SET unit_cost = 900 WHERE id = ?", losing);
        for (Object[] x : new Object[][]{{best, "1000.00"}, {mid, "400.00"}, {losing, "300.00"}}) {
            UUID o = t.orderRaw(ago(Duration.ofDays(10)), "new", CAIRO_COD);
            t.line(o, (UUID) x[0], 1, (String) x[1]);
            t.delivered(o, 8);
        }
        // Worst first, one row: the page used to pick "best" from these rows only.
        Map<String, Object> skus = ok(t, "/api/v1/analytics/profit/skus?" + last30() + "&sort=trueNet&limit=1");
        assertThat(list(skus, "skus")).extracting(r -> r.get("variantId")).containsExactly(losing.toString());
        assertThat(m(skus, "best").get("variantId")).isEqualTo(best.toString());
        assertThat(n(skus, "losingCount")).isEqualTo(1);

        // Dead stock: 3 variants in stock never sold; one row returned, the count covers all.
        for (int i = 0; i < 3; i++) t.piece(t.variant("CAP-DEAD-" + i), null);
        Map<String, Object> st = ok(t, "/api/v1/analytics/stock/variants?limit=1");
        assertThat(list(st, "variants")).hasSize(1);
        assertThat(n(st, "deadStockCount")).isEqualTo(3);

        T empty = new T("Caps-Empty");
        Map<String, Object> e = ok(empty, "/api/v1/analytics/profit/skus?" + last30());
        assertThat(e).doesNotContainKey("best");
        assertThat(n(e, "losingCount")).isZero();
    }

    @Test
    void s5_shipmentGoneFromBosta_leavesNeverPickedUpOnly_staysInTransitWithTheCourier() {
        T t = new T("Deleted-A");
        t.bostaAccount();
        Instant old = ago(Duration.ofDays(12));
        Leg kept = t.forward(old, "created", quoted(10, 600, 50, "Cairo"));
        Leg suspected = t.forward(old, "created", quoted(10, 700, 50, "Cairo"));
        Leg confirmed = t.forward(old, "created", quoted(10, 800, 50, "Cairo"));
        Leg moving = t.forward(old, "with_courier", quoted(10, 900, 50, "Cairo"));
        for (Leg l : List.of(kept, suspected, confirmed, moving)) set(l, "created_at = ?", ts(old));
        set(suspected, "provider_not_found_at = ?", ts(ago(Duration.ofDays(2))));
        set(confirmed, "provider_not_found_at = ?, provider_deleted_at = ?, provider_deleted_reason = 'deleted_in_bosta'",
            ts(ago(Duration.ofDays(3))), ts(ago(Duration.ofDays(2))));
        set(moving, "provider_not_found_at = ?", ts(ago(Duration.ofDays(2))));

        Map<String, Object> stuck = ok(t, "/api/v1/analytics/money/stuck");
        assertThat(list(stuck, "neverPickedUp")).extracting(r -> r.get("trackingNumber")).containsExactly(kept.tn());
        assertThat(n(m(ok(t, "/api/v1/analytics/money/pipeline?period=7d"), "inTransit"), "count")).isEqualTo(1);
    }

    @Test
    void s5_stockValueAtCost_coverageByPieces() {
        T t = new T("Cost-Pieces-A");
        UUID costed = t.variant("CP-COST"), uncosted = t.variant("CP-NONE");
        jdbc.update("UPDATE variants SET unit_cost = 80 WHERE id = ?", costed);
        t.piece(costed, null);
        t.piece(costed, null);
        for (int i = 0; i < 3; i++) t.piece(uncosted, null);
        Map<String, Object> s = ok(t, "/api/v1/analytics/stock/summary");
        assertThat(n(s, "inWarehouse")).isEqualTo(5);
        assertThat(n(s, "costedPieces")).as("by pieces, not variants").isEqualTo(2);
        assertThat(dec(s, "valueAtCost")).isEqualByComparingTo("160.00");
        assertThat(n(s, "costedVariants")).isEqualTo(1);
    }

    static String reference() {
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        long n = SEQ.incrementAndGet();
        StringBuilder sb = new StringBuilder("RR-");
        for (int i = 0; i < 6; i++) { sb.append(alphabet.charAt((int) (n % alphabet.length()))); n /= alphabet.length(); }
        return sb.toString();
    }

    @Test
    void s5_sizeCurveAndExchangeCounts_onlyApprovedExchangeRequests() {
        T t = new T("Req-Status-A");
        t.bostaAccount();
        UUID v = t.variant("RS-1");
        for (String status : List.of("requested", "approved", "rejected", "closed", "exchanged")) {
            UUID o = t.orderRaw(ago(Duration.ofDays(10)), "new", CAIRO_COD);
            UUID li = t.line(o, v, 1, "500.00");
            t.delivered(o, 8);
            UUID r = UUID.randomUUID();
            jdbc.update("INSERT INTO return_requests (id, tenant_id, order_id, type, status, reference, exchange_kind) " +
                        "VALUES (?, ?, ?, 'exchange', ?::return_request_status, ?, 'swap')", r, t.id, o, status, reference());
            jdbc.update("INSERT INTO return_request_items (tenant_id, request_id, order_item_id, unit_no, variant_id, reason_code, active, item_status) " +
                        "VALUES (?, ?, ?, 1, ?, 'wrong_size', false, 'done')", t.id, r, li, v);
        }
        t.piece(v, null);
        Map<String, Map<String, Object>> stock = byVariant(ok(t, "/api/v1/analytics/stock/variants"), "variants");
        assertThat(n(stock.get(v.toString()), "exchangedUnits90")).as("approved + exchanged only").isEqualTo(2);
        assertThat(n(stock.get(v.toString()), "deliveredUnits90")).isEqualTo(5);
    }

    // ── slice 6: stores that ship with their own courier ─────────────────────

    /** A generic (own-courier) forward leg; {@code deliveredDaysAgo} null = never delivered. */
    UUID genericLeg(T t, UUID order, String state, Integer deliveredDaysAgo) {
        String tn = tracking();
        return jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, tracking_key, internal_state, shipment_leg, " +
            "    carrier_name, delivered_at) VALUES (?, ?, 'generic', ?, ?, ?::shipment_internal_state, 'forward', 'Mylerz', ?) RETURNING id",
            UUID.class, t.id, order, tn, "MY" + tn, state,
            deliveredDaysAgo == null ? null : Timestamp.from(ago(Duration.ofDays(deliveredDaysAgo))));
    }

    record Own(UUID delivered, UUID backAfterDelivery, UUID refused, UUID moving, UUID labelled) {}

    /** Five own-courier orders, one variant each: delivered, returned after delivery, returned undelivered, with the courier, labelled. */
    Own ownCourierOrders(T t) {
        UUID[] v = new UUID[5];
        String[][] legs = {{"delivered", "4"}, {"returned", "6"}, {"returned", null}, {"with_courier", null}, {"created", null}};
        for (int i = 0; i < 5; i++) {
            v[i] = t.variant("OWN-" + i);
            UUID o = t.orderRaw(ago(Duration.ofDays(9)), "new", CAIRO_COD);
            UUID li = t.line(o, v[i], 1, "500.00");
            genericLeg(t, o, legs[i][0], legs[i][1] == null ? null : Integer.valueOf(legs[i][1]));
            String p = t.piece(v[i], null);                 // in stock, and packed through Traced (allocation)
            jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'released')", t.id, li, p);
        }
        return new Own(v[0], v[1], v[2], v[3], v[4]);
    }

    @Test
    void s6_ownCourierStore_itsLegsDecideDeliveredRefusedInTransit_andStockTrustCountsThem() {
        T own = new T("Own-Courier");
        jdbc.update("UPDATE tenants SET generic_courier_enabled = true WHERE id = ?", own.id);
        Own o = ownCourierOrders(own);

        Map<String, Map<String, Object>> v = byVariant(ok(own, "/api/v1/analytics/sales/variants?" + last30()), "variants");
        assertThat(n(v.get(o.delivered().toString()), "deliveredUnits")).isEqualTo(1);
        assertThat(n(v.get(o.backAfterDelivery().toString()), "deliveredUnits")).as("returned after delivery = a delivery").isEqualTo(1);
        assertThat(n(v.get(o.refused().toString()), "refusedUnits")).isEqualTo(1);
        assertThat(n(v.get(o.moving().toString()), "inTransitUnits")).isEqualTo(1);
        assertThat(n(v.get(o.labelled().toString()), "notShippedUnits")).isEqualTo(1);
        for (Map<String, Object> r : v.values()) assertThat(n(r, "wijhaUnits")).as("never 'other carrier'").isZero();

        Map<String, Object> d = m(ok(own, "/api/v1/analytics/delivery/summary?" + last30()), "current");
        assertThat(n(d, "delivered")).isEqualTo(2);
        assertThat(n(d, "failed")).isEqualTo(1);
        assertThat(dec(d, "successRate")).isEqualByComparingTo("0.6667");
        assertThat(dec(m(ok(own, "/api/v1/analytics/revenue/summary?" + last30()), "current"), "realized")).isEqualByComparingTo("1000.00");

        Map<String, Object> trust = m(ok(own, "/api/v1/analytics/stock/summary"), "trust");
        // Legs delivered (still 'delivered') in 30 days — the same rule as for Bosta; the one returned after delivery isn't.
        assertThat(n(trust, "bostaDeliveredOrders30")).as("its own courier's deliveries in 30 days").isEqualTo(1);
        assertThat(trust.get("packedThroughTracedPct")).isNotNull();
    }

    @Test
    void s6_storeWithBostaAndItsOwnCourier_keepsTodaysBehaviour_ownCourierLegsStayOtherCarrier() {
        T mixed = new T("Bosta-And-Own");
        mixed.bostaAccount();
        jdbc.update("UPDATE tenants SET generic_courier_enabled = true WHERE id = ?", mixed.id);
        Own o = ownCourierOrders(mixed);
        // Same-tenant control: a Bosta delivery is measured as always.
        UUID bv = mixed.variant("MIX-BOSTA");
        UUID bo = mixed.orderRaw(ago(Duration.ofDays(9)), "new", CAIRO_COD);
        mixed.line(bo, bv, 1, "500.00");
        mixed.delivered(bo, 4);

        Map<String, Map<String, Object>> v = byVariant(ok(mixed, "/api/v1/analytics/sales/variants?" + last30()), "variants");
        for (UUID id : List.of(o.delivered(), o.backAfterDelivery(), o.refused(), o.moving(), o.labelled())) {
            assertThat(n(v.get(id.toString()), "wijhaUnits")).as("%s stays other carrier", id).isEqualTo(1);
            assertThat(n(v.get(id.toString()), "deliveredUnits")).isZero();
        }
        assertThat(n(v.get(bv.toString()), "deliveredUnits")).isEqualTo(1);
        Map<String, Object> d = m(ok(mixed, "/api/v1/analytics/delivery/summary?" + last30()), "current");
        assertThat(n(d, "delivered")).isEqualTo(1);
        assertThat(n(d, "failed")).isZero();
        assertThat(n(m(ok(mixed, "/api/v1/analytics/stock/summary"), "trust"), "bostaDeliveredOrders30")).isEqualTo(1);
    }
}
