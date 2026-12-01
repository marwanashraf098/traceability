package com.traceability;

import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.UlidGenerator;
import com.traceability.notifications.EmailGateway;
import com.traceability.security.EncryptionService;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Prod incident 2026-12-01 (main 174e358b): every portal /quote and /requests answered 400 "We couldn't accept this
 * return request" on The Snouts. A prod-shaped tenant, end to end over HTTP with the JSON the portal bundle sends:
 * generic courier switched on AND Bosta connected, other-courier returns on, fees on (refund + exchange rules), free
 * variant swaps, a Bosta-delivered order whose delivery has no district (the area is guessed from the street name),
 * and older closed / rejected requests on the same order.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalBothCouriersSubmitTest {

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
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.portal-fees.settings-enabled", () -> "true");
    }

    static final String CAIRO = "FceDyHXwpSYYF9zGW", SARAYAT = "Sarayat01", NASR = "Nasr0001";
    static final AtomicInteger SEQ = new AtomicInteger();

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired EncryptionService encryption;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyOrderPriceGateway priceGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    record T(UUID id, String slug, UUID store, UUID location, UUID m, UUID l, UUID xl) {}
    record O(UUID id, String number, String phone, List<String> pieces) {}

    T t;

    @BeforeAll
    void setup() {
        jdbc.update("INSERT INTO bosta_districts (district_id, city_id, city_name, city_name_ar, zone_id, zone_name, zone_name_ar, " +
                    "district_name, district_name_ar, pickup_available, dropoff_available) VALUES " +
                    "(?, ?, 'Cairo', 'القاهرة', 'z2', 'Maadi', 'المعادي', 'Sarayat El Maadi', 'سرايات المعادي', true, true), " +
                    "(?, ?, 'Cairo', 'القاهرة', 'z1', 'Nasr City', 'مدينة نصر', 'Nasr City - 7th District', 'مدينة نصر - الحي السابع', true, true) " +
                    "ON CONFLICT (district_id) DO NOTHING", SARAYAT, CAIRO, NASR, CAIRO);
        t = tenant();
    }

    @BeforeEach
    void stubs() {
        when(tokenProvider.getValidToken(any())).thenReturn("shpat-snouts");
    }

    // ── e: end to end, both-couriers tenant ──────────────────────────────────────

    /** Lookup → quote → submit over HTTP, exactly as the deployed portal bundle sends it, for every shape it sends. */
    @Test
    void e1_bothCouriersTenant_bostaOrder_quoteAndSubmit_everyPortalShape_accepted() {
        Map<String, List<String>> refused = new LinkedHashMap<>();
        // Refund, one item.
        run(refused, "refund 1 item", o -> body(null, line(t.m(), null), null));
        // Exchange, one item — the multi-item shape (the line carries its replacement; the bundle uses it whenever the
        // lookup carries exchangeMaxItems).
        run(refused, "exchange 1 item (line replacement)", o -> body("exchange", line(t.m(), t.l()), null));
        // Exchange, one item — the single-item shape (replacement on the request).
        run(refused, "exchange 1 item (request replacement)", o -> body("exchange", line(t.m(), null), t.l()));
        // Exchange, two items.
        run(refused, "exchange 2 items", o -> body("exchange", List.of(line(t.m(), t.l()).get(0), line(t.m(), t.xl()).get(0)), null));
        assertThat(refused).as("every portal shape must be quoted and accepted").isEmpty();

        // Add to the open exchange (POST /requests/{reference}/items) — the same body parser, the line's own replacement.
        O o = order();
        String token = (String) lookup(o).get("token");
        Map<String, Object> first = new LinkedHashMap<>(body("exchange", line(t.m(), t.l()), null));
        first.put("districtId", SARAYAT);
        ResponseEntity<Map> created = post("/api/v1/portal/" + t.slug() + "/requests", first, token);
        assertThat(created.getStatusCode().value()).as(String.valueOf(created.getBody())).isEqualTo(201);
        String reference = (String) created.getBody().get("reference");
        assertThat((Map<String, Object>) lookup(o).get("openExchange")).containsEntry("reference", reference);
        ResponseEntity<Map> added = post("/api/v1/portal/" + t.slug() + "/requests/" + reference + "/items",
            Map.of("mode", "exchange", "lines", line(t.m(), t.xl())), token);
        assertThat(added.getStatusCode().value()).as(String.valueOf(added.getBody())).isEqualTo(200);
        assertThat(added.getBody()).containsEntry("reference", reference).containsEntry("itemsCount", 2);
        assertThat(jdbc.queryForList("SELECT replacement_variant_id FROM return_request_items i JOIN return_requests r " +
            "ON r.id = i.request_id WHERE r.reference = ? AND r.tenant_id = ?", UUID.class, reference, t.id()))
            .containsExactlyInAnyOrder(t.l(), t.xl());
    }

    /**
     * The UNAUTHENTICATED lookup never says why: an unknown order, a wrong phone and an order outside the return
     * window answer the exact same body, with no code (reason codes are only on the token-gated endpoints).
     */
    @Test
    void e3_lookupMisses_oneIdenticalGenericBody_noCode() {
        O ineligible = order();
        jdbc.update("UPDATE shipments SET delivered_at = now() - interval '90 days' WHERE order_id = ?", ineligible.id());
        O known = order();
        List<ResponseEntity<Map>> misses = List.of(
            post("/api/v1/portal/" + t.slug() + "/lookup", Map.of("orderNumber", "999999", "phone", known.phone()), null),
            post("/api/v1/portal/" + t.slug() + "/lookup", Map.of("orderNumber", known.number().substring(1), "phone", "01099999999"), null),
            post("/api/v1/portal/" + t.slug() + "/lookup", Map.of("orderNumber", ineligible.number().substring(1), "phone", ineligible.phone()), null));
        for (ResponseEntity<Map> r : misses) {
            assertThat(r.getStatusCode().value()).isEqualTo(404);
            assertThat(r.getBody()).isEqualTo(Map.of("message",
                "We couldn't find a returnable order with those details."));
        }
        assertThat(misses.get(0).getBody()).isEqualTo(misses.get(1).getBody()).isEqualTo(misses.get(2).getBody());
        assertThat(lookup(known)).as("positive control").containsKey("token");
    }

    /**
     * A refused quote / submission says WHY: the 400 keeps the generic message and adds the reason code the portal
     * shows in the customer's language (positive control: e1 accepts the same order shapes).
     */
    @Test
    @SuppressWarnings("unchecked")
    void e2_refusals_carryTheirReasonCode_besideTheGenericMessage() {
        O o = order();
        String token = (String) lookup(o).get("token");
        String generic = "We couldn't accept this return request. Please start again.";

        // An exchange line with no replacement anywhere.
        Map<String, Object> noReplacement = new LinkedHashMap<>(body("exchange", line(t.m(), null), null));
        noReplacement.put("districtId", SARAYAT);
        for (String path : List.of("/quote", "/requests")) {
            ResponseEntity<Map> r = post("/api/v1/portal/" + t.slug() + path, noReplacement, token);
            assertThat(r.getStatusCode().value()).as(path).isEqualTo(400);
            assertThat(r.getBody()).as(path).isEqualTo(Map.of("message", generic, "code", "REPLACEMENT_MISSING"));
        }

        // A piece that is back in the warehouse (the order's other three stay with the customer): asking for four.
        jdbc.update("UPDATE pieces SET status = 'available' WHERE id = ?", o.pieces().get(0));
        Map<String, Object> four = new LinkedHashMap<>(body(null, List.of(Map.of("variantId", t.m().toString(), "quantity", 4,
            "reasonCode", "wrong_size")), null));
        four.put("districtId", SARAYAT);
        ResponseEntity<Map> r = post("/api/v1/portal/" + t.slug() + "/requests", four, token);
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody()).isEqualTo(Map.of("message", generic, "code", "ITEM_NOT_AVAILABLE"));

        // An unreadable body.
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        r = rest.exchange("http://localhost:" + port + "/api/v1/portal/" + t.slug() + "/requests", HttpMethod.POST,
            new HttpEntity<>("{not json", h), Map.class);
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody()).isEqualTo(Map.of("message", generic, "code", "REQUEST_UNREADABLE"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    interface Shape { Map<String, Object> of(O o); }

    private void run(Map<String, List<String>> refused, String name, Shape shape) {
        O o = order();
        Map<String, Object> look = lookup(o);
        String token = (String) look.get("token");
        Map<String, Object> pickup = (Map<String, Object>) look.get("pickup");
        Map<String, Object> b = new LinkedHashMap<>(shape.of(o));
        if (pickup != null) {
            Object suggested = pickup.get("suggestedDistrictId");
            b.put("districtId", suggested != null ? suggested : SARAYAT);
        }
        List<String> errors = new ArrayList<>();
        ResponseEntity<Map> q = post("/api/v1/portal/" + t.slug() + "/quote", b, token);
        if (q.getStatusCode().value() != 200) errors.add("quote " + q.getStatusCode().value() + " " + q.getBody());
        ResponseEntity<Map> s = post("/api/v1/portal/" + t.slug() + "/requests", b, token);
        if (s.getStatusCode().value() != 201 && s.getStatusCode().value() != 200) errors.add("submit " + s.getStatusCode().value() + " " + s.getBody());
        if (!errors.isEmpty()) refused.put(name, errors);
    }

    private static List<Map<String, Object>> line(UUID variant, UUID replacement) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("variantId", variant.toString());
        l.put("quantity", 1);
        l.put("reasonCode", "wrong_size");
        if (replacement != null) l.put("replacementVariantId", replacement.toString());
        return List.of(l);
    }

    private static Map<String, Object> body(String mode, List<Map<String, Object>> lines, UUID requestReplacement) {
        Map<String, Object> b = new LinkedHashMap<>();
        if (mode != null) b.put("mode", mode);
        b.put("lines", lines);
        if (requestReplacement != null) b.put("replacementVariantId", requestReplacement.toString());
        if (mode != null) b.put("refundFallbackOk", false);
        return b;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lookup(O o) {
        ResponseEntity<Map> r = post("/api/v1/portal/" + t.slug() + "/lookup",
            Map.of("orderNumber", o.number().substring(1), "phone", o.phone()), null);
        assertThat(r.getStatusCode().value()).as(String.valueOf(r.getBody())).isEqualTo(200);
        return r.getBody();
    }

    private ResponseEntity<Map> post(String path, Object body, String bearer) {
        HttpHeaders h = new HttpHeaders();
        if (bearer != null) h.setBearerAuth(bearer);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange("http://localhost:" + port + path, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private T tenant() {
        UUID id = UUID.randomUUID(), store = UUID.randomUUID(), location = UUID.randomUUID();
        String slug = "snouts-" + id.toString().substring(0, 6);
        jdbc.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled, portal_pickup_booking, portal_pickup_booking_since, " +
                    "    portal_exchanges_enabled, portal_exchanges_since, generic_courier_enabled, portal_generic_returns_enabled, " +
                    "    portal_free_variant_swaps) " +
                    "VALUES (?, 'The Snouts T', ?, true, true, now() - interval '30 days', true, now() - interval '30 days', true, true, true)",
            id, slug);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, access_token_scopes) " +
                    "VALUES (?, ?, ?, 'connected', 'idle', 'read_orders,write_inventory,read_products')", store, id, slug + ".myshopify.com");
        jdbc.update("INSERT INTO courier_accounts (id, tenant_id, provider, api_key_encrypted, webhook_secret, status, " +
                    "    return_business_location_id, return_business_location_name) " +
                    "VALUES (gen_random_uuid(), ?, 'bosta', ?, ?, 'active', 'loc-snouts', 'Snouts Warehouse')",
            id, encryption.encrypt("bosta-raw-key-snouts"), "hash-" + slug);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main Warehouse', true)", location, id);
        jdbc.update("INSERT INTO portal_fee_rules (tenant_id, kind, enabled, mode, amount) VALUES (?, 'refund', true, 'fixed', 50), " +
                    "(?, 'exchange', true, 'fixed', 40)", id, id);
        UUID product = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Dog Harness', 'active')",
            product, id, store, "gid://shopify/Product/" + slug);
        UUID m = variant(id, product, "M"), l = variant(id, product, "L"), xl = variant(id, product, "XL");
        for (UUID v : List.of(l, xl)) for (int i = 0; i < 3; i++) piece(id, v, "available", null, location);
        return new T(id, slug, store, location, m, l, xl);
    }

    private UUID variant(UUID tenant, UUID product, String title) {
        UUID v = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, price) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 300)",
            v, tenant, product, "gid://shopify/ProductVariant/" + v, title, "SKU-" + v.toString().substring(0, 6));
        return v;
    }

    private String piece(UUID tenant, UUID variant, String status, UUID order, UUID location) {
        String id = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, current_location_id, last_event_at) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), ?::piece_status, ?, ?, now())",
            id, tenant, variant, "PC-" + id, id, status, order, location);
        return id;
    }

    /**
     * A Bosta-delivered order of 4 × M (the Snouts shape): the delivery carries a city and no district, the Shopify
     * address names "Sarayat El Maadi"; piece 0 is in an older CLOSED request, piece 1 in an older REJECTED one.
     */
    private O order() {
        String number = "#" + (5000 + SEQ.incrementAndGet());
        String phone = "0101234" + String.format("%04d", SEQ.get());
        UUID order = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at, customer_name, " +
            "    customer_phone, pii_source, shopify_address) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, 'cod'::order_payment_method, now() - interval '6 days', 'Mona P', ?, 'bosta', " +
            "    '{\"address1\": \"12 Street 9, Sarayat El Maadi\", \"city\": \"Cairo\"}'::jsonb) RETURNING id",
            UUID.class, t.id(), t.store(), "gid://shopify/Order/" + UUID.randomUUID(), number, phone);
        String raw = "{\"type\":{\"code\":10,\"value\":\"Send\"},\"dropOffAddress\":{\"firstLine\":\"12 Street 9, Sarayat El Maadi\"," +
            "\"city\":{\"_id\":\"" + CAIRO + "\",\"name\":\"Cairo\"}},\"receiver\":{\"firstName\":\"Mona\",\"lastName\":\"P\",\"phone\":\"+2" + phone + "\"}}";
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, delivered_at, raw) " +
                    "VALUES (?, ?, 'bosta', ?, 'delivered'::shipment_internal_state, 'forward', now() - interval '2 days', ?::jsonb)",
            t.id(), order, String.valueOf(1_500_000_000L + SEQ.get()), raw);
        UUID item = jdbc.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, raw) " +
            "VALUES (?, ?, ?, 4, '{\"price\":\"300.00\",\"quantity\":4}'::jsonb) RETURNING id", UUID.class, t.id(), order, t.m());
        List<String> pieces = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String p = piece(t.id(), t.m(), "delivered", order, null);
            jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", t.id(), item, p);
            pieces.add(p);
        }
        oldRequest(order, pieces.get(0), "closed");
        oldRequest(order, pieces.get(1), "rejected");
        return new O(order, number, phone, pieces);
    }

    private static String ref() {
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        StringBuilder sb = new StringBuilder("RR-");
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(java.util.concurrent.ThreadLocalRandom.current().nextInt(alphabet.length())));
        return sb.toString();
    }

    private void oldRequest(UUID order, String piece, String status) {
        UUID rr = jdbc.queryForObject(
            "INSERT INTO return_requests (tenant_id, order_id, type, status, reference, decided_at, closed_at, close_reason, created_at) " +
            "VALUES (?, ?, 'exchange', ?::return_request_status, ?, now() - interval '1 day', " +
            "        CASE WHEN ? = 'closed' THEN now() - interval '1 day' END, CASE WHEN ? = 'closed' THEN 'other' END, " +
            "        now() - interval '3 days') RETURNING id",
            UUID.class, t.id(), order, status, ref(), status, status);
        jdbc.update("INSERT INTO return_request_items (tenant_id, request_id, piece_id, variant_id, reason_code, replacement_variant_id, " +
                    "    item_status, active) VALUES (?, ?, ?, ?, 'wrong_size', ?, 'not_coming', false)", t.id(), rr, piece, t.m(), t.l());
    }
}
