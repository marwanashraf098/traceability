package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.UlidGenerator;
import com.traceability.portal.*;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * V281 slice 3 — "Block cheaper exchanges" (portal_exchange_block_cheaper, fees only). Every store: Linen Shirt
 * (Sand / M 900 — bought, EGP 900 paid; Sand / L 1100; Sand / S 850), Trousers (S 700, M 1500, XL 1200 out of stock).
 *
 *   k1 — THE rule: whole EGP both sides (HALF_UP), no tolerance, the RAW difference (never the floored one); an unknown
 *        paid price is never cheaper; both exchangeBlock versions (one line, merged per line); a defect replacement
 *        (no difference) is exempt; off = unchanged.
 *   k2 — the catalogue drops cheaper products' variants only while on; lookup carries exchangePricing.blockCheaper
 *        only when on; quote → blocked "cheaper"; submit refused; the pricier product still goes.
 *   k3 — same product: free swaps ON → a cheaper size is exempt; free swaps OFF → blocked, even while same-product
 *        refunds are off (the floored difference is 0 — the raw one decides).
 *   k4 — settings: PUT exchange-pricing blockCheaper saved, absent = kept, one audit row with before / after; another
 *        store's setting and quotes are untouched (positive control); app_user reads only its own row.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalExchangeBlockCheaperTest {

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

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired JdbcTemplate jdbc;
    @Autowired PortalService portal;
    @Autowired ObjectMapper mapper;
    @MockBean  ShopifyGateway shopifyGateway;
    @MockBean  ShopifyOrderPriceGateway priceGateway;
    @MockBean  ShopifyTokenProvider tokenProvider;
    @MockBean  JobScheduler jobScheduler;
    @MockBean  BostaV2Client bostaV2;

    static final AtomicInteger SEQ = new AtomicInteger();

    record T(UUID id, String slug, UUID store, UUID location, UUID worker, UUID owner, String ownerToken,
             UUID shirtM, UUID shirtL, UUID shirtS, UUID trousersS, UUID trousersM, UUID trousersXL, UUID hat) {}
    record O(UUID id, String number, String phone) {}

    JdbcTemplate appJdbc;
    TransactionTemplate appTx;

    @BeforeAll
    void setup() {
        DataSource appDs = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        appJdbc = new JdbcTemplate(appDs);
        appTx = new TransactionTemplate(new DataSourceTransactionManager(appDs));
    }

    @BeforeEach
    void stubs() {
        reset(shopifyGateway, priceGateway, tokenProvider, bostaV2);
        when(tokenProvider.getValidToken(any())).thenReturn("shpat-f3");
    }

    @AfterEach void clear() { TenantContext.clear(); }

    // ── k1: the rule ─────────────────────────────────────────────────────────────

    @Test
    void k1_wholeEgp_raw_unknownNever_bothVersions() {
        assertThat(diff("900", "899.50").cheaper()).as("899.50 rounds to 900").isFalse();
        assertThat(diff("900", "899.49").cheaper()).as("899.49 rounds to 899").isTrue();
        assertThat(diff("899.50", "899.49").cheaper()).as("900 vs 899").isTrue();
        assertThat(diff("900.40", "900").cheaper()).as("900 vs 900").isFalse();
        assertThat(diff("900", "1100").cheaper()).isFalse();
        assertThat(new PortalAmounts.Difference(null, new BigDecimal("10")).cheaper()).as("unknown paid price").isFalse();
        assertThat(new PortalAmounts.Difference(new BigDecimal("900"), new BigDecimal("850"), true).cheaper())
            .as("floored (amount 0) — still cheaper on the raw prices").isTrue();

        PortalAmounts.ExchangePricing on = new PortalAmounts.ExchangePricing(true, false, null, false, false, true);
        PortalAmounts.ExchangePricing off = new PortalAmounts.ExchangePricing(true, false, null, false, false, false);
        List<PortalAmounts.Item> stored = List.of(new PortalAmounts.Item("0", UUID.randomUUID(), null, new BigDecimal("900"), "stored", "wrong_size"));
        PortalAmounts.Quote cheaper = PortalAmounts.calculate("exchange", null, Set.of(), stored, diff("900", "700"));
        assertThat(PortalAmounts.exchangeBlock(on, false, cheaper)).isEqualTo("cheaper");
        assertThat(PortalAmounts.exchangeBlock(off, false, cheaper)).isNull();
        PortalAmounts.Quote floored = PortalAmounts.calculate("exchange", null, Set.of(), stored,
            new PortalAmounts.Difference(new BigDecimal("900"), new BigDecimal("850"), true));
        assertThat(floored.priceDifference()).isEqualByComparingTo("0");
        assertThat(PortalAmounts.exchangeBlock(on, true, floored)).isEqualTo("cheaper");
        PortalAmounts.Quote unknown = PortalAmounts.calculate("exchange", null, Set.of(), stored,
            new PortalAmounts.Difference(null, new BigDecimal("700")));
        assertThat(PortalAmounts.exchangeBlock(on, true, unknown)).as("unknown never blocked").isNull();
        PortalAmounts.Quote replacement = PortalAmounts.calculate("exchange", null, Set.of(), stored, null);
        assertThat(PortalAmounts.exchangeBlock(on, true, replacement)).as("a replacement has no difference").isNull();

        // Merged (2 lines): one cheaper line blocks the request even when the sum is positive.
        List<PortalAmounts.Item> two = List.of(stored.get(0),
            new PortalAmounts.Item("1", UUID.randomUUID(), null, new BigDecimal("500"), "stored", "wrong_size"));
        List<PortalAmounts.Difference> lines = List.of(diff("900", "1500"), diff("500", "400"));
        PortalAmounts.Quote merged = PortalAmounts.calculate("exchange", null, Set.of(), two, PortalAmounts.Difference.combine(lines));
        assertThat(merged.priceDifference()).isEqualByComparingTo("500");
        assertThat(PortalAmounts.exchangeBlock(on, List.of(false, false), merged, lines)).isEqualTo("cheaper");
        assertThat(PortalAmounts.exchangeBlock(off, List.of(false, false), merged, lines)).isNull();
        List<PortalAmounts.Difference> fine = List.of(diff("900", "1500"), diff("500", "500.40"));
        assertThat(PortalAmounts.exchangeBlock(on, List.of(false, false),
            PortalAmounts.calculate("exchange", null, Set.of(), two, PortalAmounts.Difference.combine(fine)), fine)).isNull();
        List<PortalAmounts.Difference> withReplacement = Arrays.asList(diff("900", "1500"), null);
        assertThat(PortalAmounts.exchangeBlock(on, List.of(false, true),
            PortalAmounts.calculate("exchange", null, Set.of(), two, PortalAmounts.Difference.combine(withReplacement)),
            withReplacement)).as("a null (no difference) line is exempt").isNull();
    }

    // ── k2: another product ──────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void k2_catalogueLookupQuoteSubmit() {
        T t = tenant(true, true, false, null);
        T control = tenant(true, true, false, null);
        block(t, true);
        jdbc.update("UPDATE tenants SET portal_refund_methods = ARRAY['cash']::text[] WHERE id IN (?, ?)", t.id(), control.id());
        O o = delivered(t, "#4101", true);
        Map<String, Object> lookup = lookup(t, o);
        assertThat(lookup.get("exchangePricing")).isEqualTo(Map.of("anyProduct", true, "freeVariantSwaps", true, "blockCheaper", true));
        List<Map<String, Object>> products = (List<Map<String, Object>>) catalogue(t, lookup, t.shirtM()).get("products");
        assertThat((List<Map<String, Object>>) products.get(0).get("variants")).extracting(v -> v.get("title")).containsExactly("M");
        assertThat(quote(t, lookup, t.trousersS())).containsEntry("blocked", "cheaper");
        assertThat(submitExchange(t, o, lookup, t.trousersS(), "cash")).isEmpty();
        assertThat(submitExchange(t, o, lookup, t.trousersM(), null)).isPresent();

        // The other store (off): unchanged.
        O oc = delivered(control, "#4102", true);
        Map<String, Object> lc = lookup(control, oc);
        assertThat(lc.get("exchangePricing")).isEqualTo(Map.of("anyProduct", true, "freeVariantSwaps", true));
        assertThat((List<Map<String, Object>>) ((List<Map<String, Object>>) catalogue(control, lc, control.shirtM()).get("products"))
            .get(0).get("variants")).extracting(v -> v.get("title")).containsExactly("M", "S");
        assertThat(quote(control, lc, control.trousersS())).doesNotContainKey("blocked");
        assertThat(submitExchange(control, oc, lc, control.trousersS(), "cash")).isPresent();
    }

    // ── k3: same product ─────────────────────────────────────────────────────────

    @Test
    void k3_sameProduct_freeSwapsExempt_otherwiseBlocked() {
        T free = tenant(false, true, false, null);
        block(free, true);
        O o = delivered(free, "#4201", true);
        Map<String, Object> lookup = lookup(free, o);
        assertThat(submitExchange(free, o, lookup, free.shirtS(), null)).as("free swaps: exempt").isPresent();

        T paid = tenant(false, false, false, null);
        block(paid, true);
        O o2 = delivered(paid, "#4202", true);
        Map<String, Object> lookup2 = lookup(paid, o2);
        assertThat(quote(paid, lookup2, paid.shirtS())).containsEntry("blocked", "cheaper");
        assertThat(submitExchange(paid, o2, lookup2, paid.shirtS(), null)).isEmpty();
        assertThat(submitExchange(paid, o2, lookup2, paid.shirtL(), null)).as("pricier size still fine").isPresent();
    }

    // ── k4: settings ─────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void k4_settings_savedKeptAudited_tenantScoped() {
        T t = tenant(true, true, false, null);
        T other = tenant(true, true, false, null);
        String base = "/api/v1/tenant/portal-settings/customer-fees/exchange-pricing";
        Map<String, Object> body = new HashMap<>(Map.of("anyProduct", true, "sameOrLowerOnly", false, "blockCheaper", true));
        body.put("maxDifference", null);
        ResponseEntity<Map<String, Object>> r = http(t.ownerToken(), base, HttpMethod.PUT, body);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat((Map<String, Object>) r.getBody().get("exchangePricing")).containsEntry("blockCheaper", true);
        body.remove("blockCheaper");
        assertThat((Map<String, Object>) http(t.ownerToken(), base, HttpMethod.PUT, body).getBody().get("exchangePricing"))
            .as("absent = kept").containsEntry("blockCheaper", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'portal_exchange_pricing_update'",
            Integer.class, t.id())).isEqualTo(1);
        String meta = jdbc.queryForObject("SELECT metadata::text FROM audit_log WHERE tenant_id = ? " +
            "AND action = 'portal_exchange_pricing_update'", String.class, t.id());
        assertThat(meta).contains("\"blockCheaper\": false").contains("\"blockCheaper\": true");
        assertThat((Map<String, Object>) http(other.ownerToken(), "/api/v1/tenant/portal-settings/customer-fees", HttpMethod.GET, null)
            .getBody().get("exchangePricing")).containsEntry("blockCheaper", false);

        // app_user: each tenant reads only its own row (B positive control).
        for (T x : List.of(t, other)) {
            List<Boolean> seen = TenantContext.runAs(x.id(), () -> appTx.execute(s ->
                appJdbc.queryForList("SELECT portal_exchange_block_cheaper FROM tenants WHERE id IN (?, ?)", Boolean.class, t.id(), other.id())));
            assertThat(seen).containsExactly(x == t);
        }
    }

    private void block(T t, boolean on) {
        jdbc.update("UPDATE tenants SET portal_exchange_block_cheaper = ? WHERE id = ?", on, t.id());
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────

    private static PortalAmounts.Difference diff(String paid, String replacement) {
        return new PortalAmounts.Difference(new BigDecimal(paid), new BigDecimal(replacement));
    }

    private T tenant(boolean anyProduct, boolean freeSwaps, boolean lowerOnly, BigDecimal maxDifference) {
        int n = SEQ.incrementAndGet();
        UUID id = UUID.randomUUID(), store = UUID.randomUUID(), location = UUID.randomUUID();
        String slug = "bcx-" + n + "-" + id.toString().substring(0, 6);
        jdbc.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled, generic_courier_enabled, portal_generic_returns_enabled, " +
            "portal_exchanges_enabled, portal_exchange_any_product, portal_free_variant_swaps, portal_exchange_same_or_lower_only, " +
            "portal_exchange_max_difference) VALUES (?, ?, ?, true, true, true, true, ?, ?, ?, ?)",
            id, "F3 " + n, slug, anyProduct, freeSwaps, lowerOnly, maxDifference);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes) " +
            "VALUES (?, ?, 'shopify', ?, 'disconnected', 'idle', 'read_orders')", store, id, slug + ".myshopify.com");
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", location, id);
        UUID owner = jdbc.queryForObject("INSERT INTO users (tenant_id, name, email, password_hash, role, active) " +
            "VALUES (?, 'Owner', ?, 'x', 'owner'::user_role, true) RETURNING id", UUID.class, id, "o-" + UUID.randomUUID() + "@t.com");
        UUID worker = jdbc.queryForObject("INSERT INTO users (tenant_id, name, email, password_hash, role, active) " +
            "VALUES (?, 'Worker', ?, 'x', 'worker'::user_role, true) RETURNING id", UUID.class, id, "w-" + UUID.randomUUID() + "@t.com");
        UUID shirt = product(id, store, slug + "-shirt", "Linen Shirt", "active");
        UUID trousers = product(id, store, slug + "-trousers", "Trousers", "active");
        UUID hat = product(id, store, slug + "-hat", "Hat", "draft");
        UUID shirtM = variant(id, shirt, slug + "-sm", "Sand / M", "900");
        UUID shirtL = variant(id, shirt, slug + "-sl", "Sand / L", "1100");
        UUID shirtS = variant(id, shirt, slug + "-ss", "Sand / S", "850");
        UUID tS = variant(id, trousers, slug + "-ts", "S", "700");
        UUID tM = variant(id, trousers, slug + "-tm", "M", "1500");
        UUID tXL = variant(id, trousers, slug + "-txl", "XL", "1200");
        UUID hatV = variant(id, hat, slug + "-h", "One size", "300");
        T t = new T(id, slug, store, location, worker, owner, jwt.issueAccessToken(owner, id, "owner"), shirtM, shirtL, shirtS, tS, tM, tXL, hatV);
        for (UUID v : List.of(shirtL, shirtL, shirtS, tS, tS, tS, tM, tM, hatV)) piece(t, v, "available", null);
        return t;
    }

    private UUID product(UUID tenant, UUID store, String ext, String title, String status) {
        return jdbc.queryForObject("INSERT INTO products (tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, ?) RETURNING id",
            UUID.class, tenant, store, "gid://shopify/Product/" + ext, title, status);
    }

    private UUID variant(UUID tenant, UUID product, String ext, String title, String price) {
        return jdbc.queryForObject("INSERT INTO variants (tenant_id, product_id, external_id, sku, title, price) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
            UUID.class, tenant, product, "gid://shopify/ProductVariant/" + ext, ext, title, new BigDecimal(price));
    }

    private String piece(T t, UUID variant, String status, UUID order) {
        String id = UlidGenerator.generate();
        String code = "X" + String.format("%06d", Math.floorMod(id.hashCode(), 999_999) + 1);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, current_location_id, " +
            "    last_event_at, last_user_id) VALUES (?, ?, ?, ?, ?, ?::piece_status, ?, ?, now(), ?)",
            id, t.id(), variant, "PC-" + id, code, status, order, order == null ? t.location() : null, t.worker());
        jdbc.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, actor_user_id, from_status, to_status) " +
            "VALUES (?, ?, 'received', ?, NULL, 'available'::piece_status)", t.id(), id, t.worker());
        return id;
    }

    /** One Sand / M (EGP 900 paid when {@code priced}; else no price stored), shipped with another courier, delivered. */
    private O delivered(T t, String number, boolean priced) {
        String phone = "0105558" + number.substring(1);
        UUID order = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, customer_name, customer_phone, cod_amount, " +
            "    payment_method, placed_at, shopify_address) " +
            "VALUES (?, ?, ?, ?, 'with_courier'::order_status, 'Youssef Adel', ?, 900, 'cod', now() - interval '8 days', " +
            "    '{\"address1\": \"5 Tahrir St\", \"city\": \"Cairo\"}'::jsonb) RETURNING id",
            UUID.class, t.id(), t.store(), "gid://shopify/Order/" + t.id() + number, number, phone);
        UUID item = jdbc.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, raw) " +
            "VALUES (?, ?, ?, 1, ?::jsonb) RETURNING id", UUID.class, t.id(), order, t.shirtM(),
            priced ? "{\"price\":\"900.00\",\"quantity\":1}" : "{\"quantity\":1}");
        String piece = piece(t, t.shirtM(), "with_courier", order);
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed'::allocation_status)",
            t.id(), item, piece);
        String tracking = "AR-" + SEQ.incrementAndGet() + number.substring(1);
        UUID leg = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, tracking_key, carrier_name, internal_state, " +
            "    shipment_leg, source, handed_over_at, created_at) " +
            "VALUES (?, ?, 'generic', ?, ?, 'Aramex', 'with_courier', 'forward', 'shopify_fulfillment', now() - interval '6 days', " +
            "    now() - interval '7 days') RETURNING id",
            UUID.class, t.id(), order, tracking, tracking.replace("-", ""));
        jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, occurred_at, source) " +
            "VALUES (?, ?, 'with_courier', now() - interval '6 days', 'pickup_scan')", t.id(), leg);
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t.ownerToken());
        h.setContentType(MediaType.APPLICATION_JSON);
        assertThat(rest.exchange("http://localhost:" + port + "/api/v1/generic-shipments/mark-delivered", HttpMethod.POST,
            new HttpEntity<>(Map.of("orderIds", List.of(order)), h), Object.class).getStatusCode().is2xxSuccessful()).isTrue();
        return new O(order, number, phone);
    }

    private Map<String, Object> lookup(T t, O o) {
        PortalService.LookupResult r = portal.lookup(t.slug(), o.number().substring(1), o.phone()).orElseThrow();
        assertThat(r.outcome()).isEqualTo(PortalService.Outcome.SUCCESS);
        return r.body();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> catalogue(T t, Map<String, Object> lookup, UUID lineVariant) {
        ResponseEntity<Map<String, Object>> r = http(null, "/api/v1/portal/" + t.slug() + "/catalogue?variantId=" + lineVariant,
            HttpMethod.GET, null, (String) lookup.get("token"));
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getBody();
    }

    private Map<String, Object> quote(T t, Map<String, Object> lookup, UUID replacement) {
        PortalService.QuoteResult r = portal.quote(t.slug(), (String) lookup.get("token"), exchangeRequest(t, replacement, null)).orElseThrow();
        assertThat(r.outcome()).isEqualTo(PortalService.QuoteOutcome.OK);
        return r.body();
    }

    private PortalService.SubmitRequest exchangeRequest(T t, UUID replacement, String refundMethod) {
        return new PortalService.SubmitRequest(List.of(new PortalService.SubmitLine(t.shirtM(), 1, "wrong_size")), null, null, null,
            "exchange", replacement, false, null, null, refundMethod, null);
    }

    /** The request id, or empty when the submission was refused (400). */
    private Optional<UUID> submitExchange(T t, O o, Map<String, Object> lookup, UUID replacement, String refundMethod) {
        PortalService.SubmitResult r = portal.submit(t.slug(), (String) lookup.get("token"), exchangeRequest(t, replacement, refundMethod))
            .orElseThrow();
        if (r.outcome() == PortalService.SubmitOutcome.INVALID) return Optional.empty();
        assertThat(r.outcome()).as(String.valueOf(r.body())).isEqualTo(PortalService.SubmitOutcome.CREATED);
        return Optional.of(requestId(t, r.body()));
    }

    private UUID requestId(T t, Map<String, Object> body) {
        return jdbc.queryForObject("SELECT id FROM return_requests WHERE tenant_id = ? AND reference = ?", UUID.class, t.id(), body.get("reference"));
    }

    private ResponseEntity<Map<String, Object>> http(String token, String path, HttpMethod method, Object body) {
        return http(token, path, method, body, null);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ResponseEntity<Map<String, Object>> http(String token, String path, HttpMethod method, Object body, String bearer) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(bearer != null ? bearer : token);
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity r = rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, h), Map.class);
        return (ResponseEntity<Map<String, Object>>) r;
    }
}
