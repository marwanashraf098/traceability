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
 * 1 COD not-fulfilled orders are netted of Bosta's fee. Realistic fixtures: bare 10-digit tracking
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
            ownerToken = jwt.issueAccessToken(owner, id, "owner");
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
}
