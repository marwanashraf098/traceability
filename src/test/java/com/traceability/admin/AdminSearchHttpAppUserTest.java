package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.admin.search.AdminSearchService;
import com.traceability.admin.search.SearchTermHasher;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Super admin A2a — global search end to end: the whole app on app_user (RLS), the admin pool as traced_admin, real
 * passkeys (SoftAuthenticator through the real relying party).
 *
 *   a1 a phone typed with Arabic-Indic digits finds the order across tenants; the answer carries only masked forms
 *      (no raw phone, name, address); the order summary comes from OrderDetailService (Scope.ADMIN_ALL_KINDS, every order kind) under RLS.
 *   a2 the search audit row for a phone / an email holds the peppered hash (HMAC-SHA256(ADMIN_AUDIT_PEPPER, kind:value))
 *      and a masked form — never the typed value; an AWB / order number / piece code / merchant name is stored as typed.
 *   a3 the same AWB in two tenants: both merchants' records, each summary read under its own tenant.
 *   a4 summaries: piece (code, product, variant, status), return request (reference, masked email), team member
 *      (masked name / email), merchant.
 *   a5 reveal: needs a passkey step-up within 5 minutes (6 minutes old → 403 STEP_UP_REQUIRED; after a step-up → 200
 *      and the value); audited (tenant, entity, field) without the value; a field off the whitelist → 400; the record
 *      under another tenant → 404 (RLS).
 *   a6 rate limit: the (per-minute + 1)th search in a minute → 429 SEARCH_RATE_LIMITED, not run, not audited; another
 *      admin is unaffected.
 *   a7 no ADMIN_AUDIT_PEPPER → 503 ADMIN_SEARCH_NOT_CONFIGURED before anything runs.
 *   a8 empty / over-long query → 400; no session → 401.
 *
 * Revert checks (2026-12-04), each red then restored: Masking.phone returning the raw value → a1 red; the audit
 * "term" written for a phone (personal branch removed) → a2 red; the steppedUp check removed from reveal → a5 red;
 * limiter.tryAcquire skipped → a6 red; summaries loaded with runAs(first tenant) for every tenant → a3 red (Beta's
 * unlinked delivery has no summary under Alpha's RLS).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminSearchHttpAppUserTest {

    static final String AUDIT_PEPPER = "audit-pepper-test-0123456789-abcdefghijklmnop";
    static final int PER_MINUTE = 6;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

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
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add(AdminSettings.HOST, () -> AdminHttp.HOST);
        r.add(AdminSettings.ORIGIN, () -> AdminHttp.ORIGIN);
        r.add(AdminSettings.RP_ID, () -> AdminHttp.HOST);
        r.add(AdminSettings.PEPPER, () -> AdminHttp.PEPPER);
        r.add(AdminSettings.DB_URL, POSTGRES::getJdbcUrl);
        r.add(AdminSettings.DB_PASSWORD, () -> AdminHttp.DB_PASSWORD);
        r.add("traced.admin.audit-pepper", () -> AUDIT_PEPPER);
        r.add("traced.admin.search.per-minute", () -> String.valueOf(PER_MINUTE));
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;

    JdbcTemplate pg;
    AdminHttp http;

    static final UUID ALPHA = UUID.fromString("a1a1a1a1-0000-4000-8000-0000000000a1");
    static final UUID BETA = UUID.fromString("b2b2b2b2-0000-4000-8000-0000000000b2");
    static final String PHONE_TYPED = "+20 101 234 5612";
    static final String PHONE_CANONICAL = "01012345612";
    static final String NAME = "Ahmed Mohamed";
    static final String CUSTOMER_EMAIL = "ahmed.customer@example.com";
    static final String USER_EMAIL = "sara.owner@example.com";
    UUID alphaOrder, betaOrder, alphaShipment, alphaRequest, alphaUser;

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());

        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Alpha Co'), (?, 'Beta Ltd')", ALPHA, BETA);
        UUID alphaStore = UUID.randomUUID(), betaStore = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain) VALUES (?, ?, 'alpha-store.myshopify.com'), "
                + "(?, ?, 'beta-store.myshopify.com')", alphaStore, ALPHA, betaStore, BETA);
        alphaUser = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, phone, role) VALUES (?, ?, 'Sara Owner', ?, '01099998888', 'owner')",
                alphaUser, ALPHA, USER_EMAIL);
        alphaOrder = UUID.randomUUID();
        betaOrder = UUID.randomUUID();
        pg.update("""
                INSERT INTO orders (id, tenant_id, store_id, external_id, number, customer_name, customer_phone, address,
                                    placed_at, status)
                VALUES (?, ?, ?, 'gid://shopify/Order/5551234567890', '#1043', ?, ?,
                        jsonb_build_object('firstLine', '12 Tahrir Street'), now() - interval '2 days', 'with_courier')""",
                alphaOrder, ALPHA, alphaStore, NAME, PHONE_TYPED);
        pg.update("""
                INSERT INTO orders (id, tenant_id, store_id, external_id, number, customer_name, customer_phone)
                VALUES (?, ?, ?, 'gid://shopify/Order/7770000000001', '1043', 'Mona Ali', '01012345612')""",
                betaOrder, BETA, betaStore);
        alphaShipment = UUID.randomUUID();
        pg.update("""
                INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state)
                VALUES (?, ?, ?, 'bosta', '445040939', 'forward', 'with_courier')""", alphaShipment, ALPHA, alphaOrder);
        pg.update("""
                INSERT INTO unlinked_bosta_deliveries (tenant_id, tracking_number, bosta_state_code, bosta_order_type)
                VALUES (?, '445040939', 24, 'SEND')""", BETA);
        alphaRequest = UUID.randomUUID();
        pg.update("INSERT INTO return_requests (id, tenant_id, order_id, reference, customer_email) VALUES (?, ?, ?, 'RR-AB2CD3', ?)",
                alphaRequest, ALPHA, alphaOrder, CUSTOMER_EMAIL);
        UUID product = UUID.randomUUID(), variant = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, 'p1', 'Linen Shirt')",
                product, ALPHA, alphaStore);
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title) VALUES (?, ?, ?, 'v1', 'M / Blue')",
                variant, ALPHA, product);
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code) VALUES "
                + "('01HZX8K9Q2M3N4P5R6S7T8V9W0', ?, ?, 'PC-01HZX8K9Q2M3N4P5R6S7T8V9W0', 'P000123')", ALPHA, variant);
    }

    private static String ip() {
        return "198.51.100." + (int) (Math.random() * 250 + 1) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    record Admin(String email, String cookie, List<SoftAuthenticator> keys, String ip) {}

    Admin admin(String tag) throws Exception {
        String e = tag + "-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        String ip = ip();
        List<SoftAuthenticator> keys = http.enroll(e, ip);
        return new Admin(e, http.signIn(e, keys.get(0), ip).cookie(), keys, ip);
    }

    AdminHttp.Res search(Admin a, String q) throws Exception {
        return http.run(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/admin-api/search")
                .param("q", q).header("Host", AdminHttp.HOST).header("User-Agent", "TestBrowser/1.0"), a.cookie(), a.ip());
    }

    UUID adminId(Admin a) {
        return pg.queryForObject("SELECT id FROM admin_users WHERE email = ?", UUID.class, a.email());
    }

    List<Map<String, Object>> audit(Admin a, String action) {
        return pg.queryForList("SELECT details::text AS details FROM admin_audit_log WHERE admin_user_id = ? "
                + "AND action = ? ORDER BY created_at", adminId(a), action);
    }

    static List<JsonNode> matches(JsonNode body, String type) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode g : body.get("groups")) {
            if (g.get("entityType").asText().equals(type)) g.get("matches").forEach(out::add);
        }
        return out;
    }

    static String hmac(String kind, String value) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(AUDIT_PEPPER.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(mac.doFinal((kind + ":" + value).getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void a1_phoneWithArabicDigits_maskedOnly() throws Exception {
        Admin a = admin("a1");
        AdminHttp.Res r = search(a, "+٢٠ ١٠١ ٢٣٤ ٥٦١٢");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        List<JsonNode> orders = matches(r.body(), "order");
        assertThat(orders).extracting(o -> o.get("tenantName").asText()).containsExactlyInAnyOrder("Alpha Co", "Beta Ltd");
        JsonNode alpha = orders.stream().filter(o -> o.get("entityId").asText().equals(alphaOrder.toString())).findFirst().orElseThrow();
        assertThat(alpha.get("matchedAs").toString()).contains("phone");
        JsonNode s = alpha.get("summary");
        assertThat(s.get("number").asText()).isEqualTo("#1043");
        assertThat(s.get("customer").asText()).isEqualTo("Ah••• M•••");
        assertThat(s.get("phone").asText()).isEqualTo("+20 10• ••• ••12");
        assertThat(s.get("awb").asText()).isEqualTo("445040939");
        assertThat(s.get("status").asText()).isNotBlank();
        assertThat(r.body().get("query").asText()).isEqualTo("+20 10• ••• ••12");
        assertThat(r.raw()).doesNotContain("Ahmed").doesNotContain("Mohamed").doesNotContain("Mona")
                .doesNotContain(PHONE_CANONICAL).doesNotContain("5612").doesNotContain("Tahrir")
                .doesNotContain("٥٦١٢").doesNotContain("+20 101");
    }

    @Test
    void a2_auditHashesPhoneAndEmail_storesOthersAsTyped() throws Exception {
        Admin a = admin("a2");
        assertThat(search(a, PHONE_TYPED).status()).isEqualTo(200);
        assertThat(search(a, "Ahmed.Customer@Example.com").status()).isEqualTo(200);
        assertThat(search(a, "D-07-445040939").status()).isEqualTo(200);
        assertThat(search(a, "Alpha Co").status()).isEqualTo(200);
        List<Map<String, Object>> rows = audit(a, "search");
        assertThat(rows).hasSize(4);
        String phone = (String) rows.get(0).get("details");
        assertThat(phone).contains(hmac("phone", PHONE_CANONICAL)).contains("+20 10• ••• ••12").contains("\"phone\"")
                .contains("\"matches\": 2")
                .doesNotContain(PHONE_CANONICAL).doesNotContain("5612").doesNotContain("\"term\"");
        String email = (String) rows.get(1).get("details");
        assertThat(email).contains(hmac("email", CUSTOMER_EMAIL)).contains("a•••@e•••.com")
                .doesNotContainIgnoringCase("ahmed.customer").doesNotContainIgnoringCase("example.com\"")
                .doesNotContain("\"term\"");
        assertThat((String) rows.get(2).get("details")).contains("\"term\": \"D-07-445040939\"").doesNotContain("termHash");
        assertThat((String) rows.get(3).get("details")).contains("\"term\": \"Alpha Co\"").contains("tenant_name");
    }

    @Test
    void a3_sameAwbTwoTenants_eachSummaryUnderItsOwnTenant() throws Exception {
        Admin a = admin("a3");
        AdminHttp.Res r = search(a, "445040939");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        List<JsonNode> ships = matches(r.body(), "shipment");
        assertThat(ships).hasSize(1);
        assertThat(ships.get(0).get("tenantName").asText()).isEqualTo("Alpha Co");
        assertThat(ships.get(0).get("summary").get("leg").asText()).isEqualTo("forward");
        assertThat(ships.get(0).get("summary").get("state").asText()).isEqualTo("with_courier");
        assertThat(ships.get(0).get("summary").get("orderNumber").asText()).isEqualTo("#1043");
        List<JsonNode> unlinked = matches(r.body(), "unlinked_delivery");
        assertThat(unlinked).hasSize(1);
        assertThat(unlinked.get(0).get("tenantName").asText()).isEqualTo("Beta Ltd");
        assertThat(unlinked.get(0).get("summary").get("awb").asText()).isEqualTo("445040939");
        assertThat(r.body().get("detected").toString()).contains("bosta_awb");
    }

    @Test
    void a4_pieceRequestUserMerchantSummaries() throws Exception {
        Admin a = admin("a4");
        JsonNode piece = matches(search(a, "p000123").body(), "piece").get(0).get("summary");
        assertThat(piece.get("code").asText()).isEqualTo("P000123");
        assertThat(piece.get("product").asText()).isEqualTo("Linen Shirt");
        assertThat(piece.get("variant").asText()).isEqualTo("M / Blue");
        assertThat(piece.get("status").asText()).isNotBlank();
        AdminHttp.Res rr = search(a, "rr-ab2cd3");
        JsonNode req = matches(rr.body(), "return_request").get(0).get("summary");
        assertThat(req.get("reference").asText()).isEqualTo("RR-AB2CD3");
        assertThat(req.get("email").asText()).isEqualTo("a•••@e•••.com");
        assertThat(rr.raw()).doesNotContain("ahmed.customer");
        AdminHttp.Res ur = search(a, USER_EMAIL);
        JsonNode user = matches(ur.body(), "user").get(0).get("summary");
        assertThat(user.get("role").asText()).isEqualTo("owner");
        assertThat(user.get("name").asText()).isEqualTo("Sa••• O•••");
        assertThat(ur.raw()).doesNotContain("sara.owner").doesNotContain("Sara").doesNotContain("99998888");
        JsonNode merchant = matches(search(a, "alpha-store.myshopify.com").body(), "tenant").get(0);
        assertThat(merchant.get("tenantName").asText()).isEqualTo("Alpha Co");
        assertThat(merchant.get("summary").get("shops").toString()).contains("alpha-store.myshopify.com");
    }

    @Test
    void a5_revealNeedsStepUp_auditedWithoutValue() throws Exception {
        Admin a = admin("a5");
        Map<String, Object> body = Map.of("tenantId", ALPHA, "entityType", "order", "entityId", alphaOrder.toString(),
                "field", "customer_phone");
        AdminHttp.Res fresh = http.post("/admin-api/reveal", body, a.cookie(), a.ip());
        assertThat(fresh.status()).as(fresh.raw()).isEqualTo(200);
        assertThat(fresh.body().get("value").asText()).isEqualTo(PHONE_TYPED);

        pg.update("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE admin_user_id = ? "
                + "AND revoked_at IS NULL", adminId(a));
        AdminHttp.Res stale = http.post("/admin-api/reveal", body, a.cookie(), a.ip());
        assertThat(stale.status()).isEqualTo(403);
        assertThat(stale.body().get("code").asText()).isEqualTo("STEP_UP_REQUIRED");
        assertThat(stale.raw()).doesNotContain("5612");

        assertThat(http.stepUp(a.cookie(), a.keys().get(1), a.ip()).status()).isEqualTo(200);
        AdminHttp.Res again = http.post("/admin-api/reveal", Map.of("tenantId", ALPHA, "entityType", "order",
                "entityId", alphaOrder.toString(), "field", "customer_name"), a.cookie(), a.ip());
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().get("value").asText()).isEqualTo(NAME);

        List<Map<String, Object>> rows = audit(a, "reveal");
        assertThat(rows).hasSize(2);
        assertThat((String) rows.get(0).get("details")).contains("customer_phone").contains(alphaOrder.toString())
                .contains(ALPHA.toString()).doesNotContain("5612").doesNotContain(PHONE_CANONICAL);
        assertThat((String) rows.get(1).get("details")).contains("customer_name").doesNotContain("Ahmed");

        AdminHttp.Res offList = http.post("/admin-api/reveal", Map.of("tenantId", ALPHA, "entityType", "order",
                "entityId", alphaOrder.toString(), "field", "raw"), a.cookie(), a.ip());
        assertThat(offList.status()).isEqualTo(400);
        AdminHttp.Res wrongTenant = http.post("/admin-api/reveal", Map.of("tenantId", BETA, "entityType", "order",
                "entityId", alphaOrder.toString(), "field", "customer_phone"), a.cookie(), a.ip());
        assertThat(wrongTenant.status()).isEqualTo(404);
        assertThat(wrongTenant.raw()).doesNotContain("5612");
        assertThat(audit(a, "reveal")).hasSize(2);
    }

    @Test
    void a6_rateLimitPerAdmin() throws Exception {
        Admin a = admin("a6");
        for (int i = 0; i < PER_MINUTE; i++) assertThat(search(a, "1043").status()).isEqualTo(200);
        AdminHttp.Res limited = search(a, "1043");
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.body().get("code").asText()).isEqualTo("SEARCH_RATE_LIMITED");
        assertThat(limited.body().get("message_en").asText()).contains(PER_MINUTE + " searches in the last minute");
        assertThat(audit(a, "search")).hasSize(PER_MINUTE);
        Admin b = admin("a6b");
        assertThat(search(b, "1043").status()).isEqualTo(200);
    }

    @Test
    void a7_noAuditPepper_503() {
        AdminSearchService unconfigured = new AdminSearchService(null, null, null, new SearchTermHasher(""), null);
        AdminPrincipal p = new AdminPrincipal(UUID.randomUUID(), UUID.randomUUID(), "x@founders.test",
                AdminPrincipal.Stage.FULL, null);
        assertThatThrownBy(() -> unconfigured.search(p, "1043", new AdminLoginService.Client("1.2.3.4", "UA")))
                .isInstanceOf(AdminException.class)
                .satisfies(e -> assertThat(((AdminException) e).errorCode()).isEqualTo("ADMIN_SEARCH_NOT_CONFIGURED"));
        assertThat(new SearchTermHasher("short").configured()).isFalse();
        assertThat(new SearchTermHasher(AUDIT_PEPPER).configured()).isTrue();
    }

    @Test
    void a8_badQueriesAndNoSession() throws Exception {
        Admin a = admin("a8");
        assertThat(search(a, "   ").status()).isEqualTo(400);
        assertThat(search(a, "x".repeat(201)).status()).isEqualTo(400);
        assertThat(http.get("/admin-api/search?q=1043", null, ip()).status()).isEqualTo(401);
        assertThat(http.post("/admin-api/reveal", Map.of(), null, ip()).status()).isEqualTo(401);
    }
}
