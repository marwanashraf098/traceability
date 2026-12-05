package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.identity.JwtService;
import com.traceability.inventory.UlidGenerator;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Allow returns (refunds)" off — exchange-only portal (V281, ClickUp 123ru7v3z61, slice 2). The WHOLE app runs as
 * app_user (RLS on, the real HTTP path); tenant A has returns off, tenant B (on) is the positive control throughout.
 * <pre>
 *   o1  settings: refundsEnabled false saves (exchanges on) and GET reads it; config carries refundsEnabled:false for A
 *       only — B's config has no such key
 *   o2  at least one stays on, on the FINAL state: refunds + exchanges both off → 409 RETURNS_NEEDS_EXCHANGES (field
 *       refundsEnabled), nothing saved; refunds already off + booking off (the cascade switches exchanges off) → the
 *       same 409, booking and exchanges unchanged; with other couriers on (no cascade) booking off saves
 *   o3  submit: a refund → 400 REFUNDS_NOT_OFFERED, no request; an exchange → 201, refund_fallback_ok stored FALSE even
 *       when sent true; B: refund 201 and its exchange keeps the fallback
 *   o4  fees: lookup's fees.refund false (exchange fee still offered), a refund quote → 400 REFUNDS_NOT_OFFERED; B's
 *       lookup offers the refund fee and its refund quote answers
 *   o5  open requests untouched: an exchange made with the fallback before returns went off still switches to a refund
 *   o6  A's owner turning returns off never changes B's row
 * </pre>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalRefundsOffHttpAppUserTest {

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
        r.add("traced.portal-fees.settings-enabled", () -> "true");
    }

    static final AtomicLong IDS = new AtomicLong(8_100_000_000L);

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper mapper;
    @MockBean JobScheduler jobScheduler;

    JdbcTemplate pg;
    Shop a, b;

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        a = new Shop("refoff-a");
        b = new Shop("refoff-b");
    }

    @BeforeEach
    void reset() {
        for (Shop s : List.of(a, b)) {
            pg.update("UPDATE tenants SET portal_refunds_enabled = true, portal_exchanges_enabled = true, " +
                "portal_pickup_booking = true, portal_generic_returns_enabled = false WHERE id = ?", s.tenant);
        }
        pg.update("UPDATE tenants SET portal_refunds_enabled = false WHERE id = ?", a.tenant);
    }

    // ── o1 ───────────────────────────────────────────────────────────────────

    @Test
    void o1_saveAndRead_configKeyOnlyWhenOff() {
        pg.update("UPDATE tenants SET portal_refunds_enabled = true WHERE id = ?", a.tenant);
        ResponseEntity<String> put = a.put(settings(a, Map.of("refundsEnabled", false)));
        assertThat(put.getStatusCode()).as(put.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(read(put).path("refundsEnabled").asBoolean(true)).isFalse();
        assertThat(read(a.get("/api/v1/tenant/portal-settings")).path("refundsEnabled").asBoolean(true)).isFalse();
        // absent = keep
        assertThat(read(a.put(settings(a, Map.of()))).path("refundsEnabled").asBoolean(true)).isFalse();

        assertThat(read(rest.getForEntity(base() + "/api/v1/portal/" + a.slug + "/config", String.class))
            .path("refundsEnabled").isBoolean()).isTrue();
        assertThat(read(rest.getForEntity(base() + "/api/v1/portal/" + a.slug + "/config", String.class))
            .path("refundsEnabled").asBoolean(true)).isFalse();
        assertThat(read(rest.getForEntity(base() + "/api/v1/portal/" + b.slug + "/config", String.class))
            .has("refundsEnabled")).isFalse();
        // B (on): the settings GET carries no refundsEnabled key — on is the default (golden).
        assertThat(read(b.get("/api/v1/tenant/portal-settings")).has("refundsEnabled")).isFalse();
    }

    // ── o2 ───────────────────────────────────────────────────────────────────

    @Test
    void o2_atLeastOneStaysOn_finalStateAfterTheCascade() {
        pg.update("UPDATE tenants SET portal_refunds_enabled = true WHERE id = ?", a.tenant);
        String before = row(a);
        ResponseEntity<String> both = a.put(settings(a, Map.of("refundsEnabled", false, "exchangesEnabled", false)));
        assertThat(both.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(read(both).path("field").asText()).isEqualTo("refundsEnabled");
        assertThat(read(both).path("error").asText()).isEqualTo("RETURNS_NEEDS_EXCHANGES");
        assertThat(row(a)).isEqualTo(before);

        // Returns already off; turning booking off would switch exchanges off with it (no other couriers) → refused.
        pg.update("UPDATE tenants SET portal_refunds_enabled = false WHERE id = ?", a.tenant);
        before = row(a);
        ResponseEntity<String> cascade = a.put(settings(a, Map.of("pickupBooking", false)));
        assertThat(cascade.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(read(cascade).path("error").asText()).isEqualTo("RETURNS_NEEDS_EXCHANGES");
        assertThat(row(a)).isEqualTo(before);

        // Other couriers on: booking off leaves exchanges on → saved.
        pg.update("UPDATE tenants SET portal_generic_returns_enabled = true WHERE id = ?", a.tenant);
        ResponseEntity<String> ok = a.put(settings(a, Map.of("pickupBooking", false)));
        assertThat(ok.getStatusCode()).as(ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT portal_exchanges_enabled AND NOT portal_pickup_booking FROM tenants WHERE id = ?",
            Boolean.class, a.tenant)).isTrue();
    }

    // ── o3 ───────────────────────────────────────────────────────────────────

    @Test
    void o3_submit_refundRefused_exchangeStoresNoFallback_bControl() {
        for (Shop s : List.of(a, b)) {
            s.stock(s.whiteL, 2);
            Order refund = s.order("01011110001", s.whiteM);
            ResponseEntity<String> r = s.submit(refund, Map.of("lines", List.of(line(s.whiteM, "changed_mind"))));
            Order ex = s.order("01011110002", s.whiteM);
            ResponseEntity<String> e = s.submit(ex, Map.of("lines", List.of(line(s.whiteM, "wrong_size")),
                "mode", "exchange", "replacementVariantId", s.whiteL.toString(), "refundFallbackOk", true));
            assertThat(e.getStatusCode()).as(e.getBody()).isEqualTo(HttpStatus.CREATED);
            Boolean fallback = pg.queryForObject("SELECT refund_fallback_ok FROM return_requests WHERE order_id = ?",
                Boolean.class, ex.id);
            if (s == a) {
                assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(read(r).path("code").asText()).isEqualTo("REFUNDS_NOT_OFFERED");
                assertThat(pg.queryForObject("SELECT COUNT(*) FROM return_requests WHERE order_id = ?", Integer.class, refund.id)).isZero();
                assertThat(fallback).isFalse();
            } else {
                assertThat(r.getStatusCode()).as(r.getBody()).isEqualTo(HttpStatus.CREATED);
                assertThat(fallback).isTrue();
            }
        }
    }

    // ── o4 ───────────────────────────────────────────────────────────────────

    @Test
    void o4_fees_noRefundFeeOrQuote_bControl() {
        for (Shop s : List.of(a, b)) {
            pg.update("DELETE FROM portal_fee_rules WHERE tenant_id = ?", s.tenant);
            pg.update("INSERT INTO portal_fee_rules (tenant_id, kind, enabled, mode, amount) VALUES (?, 'refund', true, 'fixed', 50), " +
                "(?, 'exchange', true, 'fixed', 40)", s.tenant, s.tenant);
            Order o = s.order("01011110003", s.whiteM);
            JsonNode look = read(s.lookup(o));
            ResponseEntity<String> q = s.quote(o, Map.of("lines", List.of(line(s.whiteM, "changed_mind"))));
            if (s == a) {
                assertThat(look.path("fees").path("refund").asBoolean(true)).isFalse();
                assertThat(look.path("fees").path("exchange").asBoolean(false)).isTrue();
                assertThat(q.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(read(q).path("code").asText()).isEqualTo("REFUNDS_NOT_OFFERED");
            } else {
                assertThat(look.path("fees").path("refund").asBoolean(false)).isTrue();
                assertThat(q.getStatusCode()).as(q.getBody()).isEqualTo(HttpStatus.OK);
            }
        }
    }

    // ── o5 ───────────────────────────────────────────────────────────────────

    @Test
    void o5_openRequestWithFallback_stillSwitchesToRefund() {
        Order o = a.order("01011110004", a.whiteM);
        UUID r = pg.queryForObject("INSERT INTO return_requests (tenant_id, order_id, type, status, reference, refund_fallback_ok) " +
            "VALUES (?, ?, 'exchange', 'requested', ?, true) RETURNING id", UUID.class, a.tenant, o.id, "RR-" + ref());
        pg.update("INSERT INTO return_request_items (tenant_id, request_id, piece_id, variant_id, reason_code, replacement_variant_id) " +
            "VALUES (?, ?, ?, ?, 'wrong_size', ?)", a.tenant, r, o.piece, a.whiteM, a.whiteS);
        ResponseEntity<String> sw = a.post("/api/v1/return-requests/" + r + "/switch-to-refund", Map.of());
        assertThat(sw.getStatusCode().is2xxSuccessful()).as(sw.getBody()).isTrue();
        assertThat(pg.queryForObject("SELECT type || ':' || status FROM return_requests WHERE id = ?", String.class, r))
            .isEqualTo("refund:approved");
    }

    // ── o6 ───────────────────────────────────────────────────────────────────

    @Test
    void o6_otherTenantRowUntouched() {
        pg.update("UPDATE tenants SET portal_refunds_enabled = true WHERE id = ?", a.tenant);
        String bBefore = row(b);
        assertThat(a.put(settings(a, Map.of("refundsEnabled", false))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(row(b)).isEqualTo(bBefore);
        assertThat(b.put(settings(b, Map.of("refundsEnabled", false))).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT portal_refunds_enabled FROM tenants WHERE id = ?", Boolean.class, b.tenant)).isFalse();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    record Order(UUID id, String number, String phone, String piece) {}

    private String base() { return "http://localhost:" + port; }

    private JsonNode read(ResponseEntity<String> r) {
        try { return mapper.readTree(r.getBody() == null ? "{}" : r.getBody()); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private String row(Shop s) {
        return pg.queryForObject("SELECT (to_jsonb(t) - 'updated_at')::text FROM tenants t WHERE id = ?", String.class, s.tenant);
    }

    private static Map<String, Object> settings(Shop s, Map<String, Object> extra) {
        Map<String, Object> m = new HashMap<>();
        m.put("slug", s.slug);
        m.put("enabled", true);
        m.put("autoApprove", false);
        m.put("returnWindowDays", 30);
        m.putAll(extra);
        return m;
    }

    private static Map<String, Object> line(UUID variant, String reason) {
        return Map.of("variantId", variant.toString(), "quantity", 1, "reasonCode", reason);
    }

    private static String ref() {
        String al = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) sb.append(al.charAt(new Random().nextInt(al.length())));
        return sb.toString();
    }

    final class Shop {
        final UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), location = UUID.randomUUID();
        final String slug, owner;
        final UUID whiteM, whiteL, whiteS;

        Shop(String slug) {
            this.slug = slug;
            pg.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled) VALUES (?, ?, ?, true)", tenant, slug, slug);
            pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) VALUES (?, ?, 'shopify', ?, 'disconnected')",
                store, tenant, slug + ".myshopify.com");
            pg.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", location, tenant);
            UUID product = UUID.randomUUID();
            pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Linen Shirt', 'active')",
                product, tenant, store, "gid://shopify/Product/" + IDS.incrementAndGet());
            whiteM = variant(product, "White / M");
            whiteL = variant(product, "White / L");
            whiteS = variant(product, "White / S");
            UUID user = pg.queryForObject("INSERT INTO users (tenant_id, name, email, password_hash, role) " +
                "VALUES (?, 'Owner', ?, 'x', 'owner'::user_role) RETURNING id", UUID.class, tenant, "o-" + UUID.randomUUID() + "@test.com");
            owner = jwt.issueAccessToken(user, tenant, "owner");
        }

        private UUID variant(UUID product, String title) {
            UUID v = UUID.randomUUID();
            pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, price) VALUES (?, ?, ?, ?, ?, ?, 500)",
                v, tenant, product, "gid://shopify/ProductVariant/" + IDS.incrementAndGet(), title, "SKU-" + v.toString().substring(0, 6));
            return v;
        }

        void stock(UUID variant, int n) {
            for (int i = 0; i < n; i++) {
                String id = UlidGenerator.generate();
                pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'available'::piece_status, ?)",
                    id, tenant, variant, "PC-" + id, id, location);
            }
        }

        Order order(String phone, UUID variant) {
            String number = "#" + IDS.incrementAndGet();
            UUID order = pg.queryForObject(
                "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at, customer_name, customer_phone, pii_source) " +
                "VALUES (?, ?, ?, ?, 'delivered'::order_status, 'cod'::order_payment_method, now(), 'Mona', ?, 'bosta') RETURNING id",
                UUID.class, tenant, store, "gid://shopify/Order/" + IDS.incrementAndGet(), number, phone);
            pg.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, delivered_at) " +
                "VALUES (?, ?, 'bosta', ?, 'delivered'::shipment_internal_state, 'forward', now() - interval '1 day')",
                tenant, order, String.valueOf(IDS.incrementAndGet()));
            String piece = UlidGenerator.generate();
            pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, last_event_at) " +
                "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'delivered'::piece_status, ?, now())",
                piece, tenant, variant, "PC-" + piece, piece, order);
            UUID item = UUID.randomUUID();
            pg.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) VALUES (?, ?, ?, ?, 1, " +
                "'{\"paid_unit_price\":\"500.00\"}'::jsonb)", item, tenant, order, variant);
            pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", tenant, item, piece);
            return new Order(order, number, phone, piece);
        }

        ResponseEntity<String> lookup(Order o) {
            ResponseEntity<String> r = rest.postForEntity(base() + "/api/v1/portal/" + slug + "/lookup",
                json(Map.of("orderNumber", o.number, "phone", o.phone), null), String.class);
            assertThat(r.getStatusCode()).as(r.getBody()).isEqualTo(HttpStatus.OK);
            return r;
        }

        ResponseEntity<String> submit(Order o, Map<String, Object> body) {
            String token = read(lookup(o)).path("token").asText();
            return rest.postForEntity(base() + "/api/v1/portal/" + slug + "/requests", json(body, token), String.class);
        }

        ResponseEntity<String> quote(Order o, Map<String, Object> body) {
            String token = read(lookup(o)).path("token").asText();
            return rest.postForEntity(base() + "/api/v1/portal/" + slug + "/quote", json(body, token), String.class);
        }

        ResponseEntity<String> get(String path) {
            HttpHeaders h = new HttpHeaders();
            h.setBearerAuth(owner);
            return rest.exchange(base() + path, HttpMethod.GET, new HttpEntity<>(h), String.class);
        }

        ResponseEntity<String> put(Object body) {
            return rest.exchange(base() + "/api/v1/tenant/portal-settings", HttpMethod.PUT, json(body, owner), String.class);
        }

        ResponseEntity<String> post(String path, Object body) {
            return rest.exchange(base() + path, HttpMethod.POST, json(body, owner), String.class);
        }

        private HttpEntity<Object> json(Object body, String bearer) {
            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_JSON);
            if (bearer != null) h.setBearerAuth(bearer);
            return new HttpEntity<>(body, h);
        }
    }
}
