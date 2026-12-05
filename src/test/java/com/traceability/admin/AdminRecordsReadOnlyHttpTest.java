package com.traceability.admin;

import com.traceability.TestPostgres;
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A2b, step 8 — the record views write NOTHING but their admin_audit_log row.
 *
 *   w1 app_user's sessions are READ ONLY at the database ({@code ALTER ROLE app_user SET default_transaction_read_only
 *      = on}, before the app starts): every view type answers 200, so no view touches a tenant table with INSERT /
 *      UPDATE / DELETE; the one write — the {@code view} audit row — lands through the admin pool (traced_admin). The
 *      tenant tables' row counts and the admin tables other than admin_audit_log / admin_sessions (last_seen_at) are
 *      unchanged.
 *   w2 every public method of the read classes is {@code @Transactional(readOnly = true)} (so a write fails in
 *      production too, where app_user is NOT read-only by role).
 *   w3 the admin records package issues no INSERT / UPDATE / DELETE SQL (source scan).
 *
 * (The demo bootstrap's startup write is refused here and logged — it catches its own failure; unrelated to the views.)
 *
 * Revert check (2026-12-05): an {@code INSERT INTO audit_log …} added to AdminRecordReads.piece → w1 red (500: cannot
 * execute INSERT in a read-only transaction), w3 red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminRecordsReadOnlyHttpTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
            st.execute("ALTER ROLE app_user SET default_transaction_read_only = on");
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
        r.add("traced.admin.audit-pepper", () -> "audit-pepper-test-0123456789-abcdefghijklmnop");
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;

    JdbcTemplate pg;
    AdminHttp http;

    static final UUID T = UUID.fromString("c3c3c3c3-0000-4000-8000-0000000000c3");
    static final String PIECE = "01HZX8K9Q2M3N4P5R6S7T8V9X0";
    UUID order, shipment, request, user;
    long unlinked;

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Gamma Co')", T);
        UUID store = UUID.randomUUID(), product = UUID.randomUUID(), variant = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain, status) VALUES (?, ?, 'gamma.myshopify.com', 'connected')", store, T);
        user = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, role) VALUES (?, ?, 'Owner', 'o@example.com', 'owner')", user, T);
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, 'p', 'Shirt')", product, T, store);
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title) VALUES (?, ?, ?, 'v', 'M')", variant, T, product);
        order = UUID.randomUUID();
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, customer_name, customer_phone, status) "
                + "VALUES (?, ?, ?, 'gid://shopify/Order/1', '#1', 'A B', '01011112222', 'packed')", order, T, store);
        UUID line = UUID.randomUUID();
        pg.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)", line, T, order, variant);
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, status, current_order_id) VALUES (?, ?, ?, 'PC-X', 'packed', ?)",
                PIECE, T, variant, order);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", T, line, PIECE);
        pg.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, order_id, from_status, to_status) "
                + "VALUES (?, ?, 'pack', ?, 'reserved', 'packed')", T, PIECE, order);
        shipment = UUID.randomUUID();
        pg.update("INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state) "
                + "VALUES (?, ?, ?, 'bosta', '445000001', 'forward', 'created')", shipment, T, order);
        unlinked = pg.queryForObject("INSERT INTO unlinked_bosta_deliveries (tenant_id, tracking_number, bosta_state_code, "
                + "bosta_order_type) VALUES (?, '445000002', 10, 'SEND') RETURNING id", Long.class, T);
        request = UUID.randomUUID();
        pg.update("INSERT INTO return_requests (id, tenant_id, order_id, reference) VALUES (?, ?, ?, 'RR-AB2CD4')", request, T, order);
    }

    private static final String TENANT_ROWS = """
            SELECT (SELECT COUNT(*) FROM orders) || '/' || (SELECT COUNT(*) FROM order_items) || '/' ||
                   (SELECT COUNT(*) FROM pieces) || '/' || (SELECT COUNT(*) FROM piece_events) || '/' ||
                   (SELECT COUNT(*) FROM allocations) || '/' || (SELECT COUNT(*) FROM shipments) || '/' ||
                   (SELECT COUNT(*) FROM shipment_status_history) || '/' || (SELECT COUNT(*) FROM return_requests) || '/' ||
                   (SELECT COUNT(*) FROM unlinked_bosta_deliveries) || '/' || (SELECT COUNT(*) FROM audit_log) || '/' ||
                   (SELECT COUNT(*) FROM exception_resolutions) || '/' || (SELECT COUNT(*) FROM tenants) || '/' ||
                   (SELECT md5(string_agg(o::text, ',' ORDER BY o.id)) FROM orders o) || '/' ||
                   (SELECT md5(string_agg(p::text, ',' ORDER BY p.id)) FROM pieces p) || '/' ||
                   (SELECT md5(string_agg(s::text, ',' ORDER BY s.id)) FROM shipments s)""";

    private static final String ADMIN_ROWS = """
            SELECT (SELECT COUNT(*) FROM admin_users) || '/' || (SELECT COUNT(*) FROM admin_webauthn_credentials) || '/' ||
                   (SELECT md5(string_agg(u::text, ',' ORDER BY u.id)) FROM admin_users u)""";

    @Test
    void w1_everyViewAnswers_withAppUserReadOnlyAtTheDatabase() throws Exception {
        String email = "w1-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        String ip = "198.51.100.77";
        List<SoftAuthenticator> keys = http.enroll(email, ip);
        String cookie = http.signIn(email, keys.get(0), ip).cookie();

        assertThat(pg.queryForObject("SELECT setting FROM pg_db_role_setting s JOIN pg_roles r ON r.oid = s.setrole "
                + "CROSS JOIN unnest(s.setconfig) setting WHERE r.rolname = 'app_user'", String.class))
                .isEqualTo("default_transaction_read_only=on");

        String tenantBefore = pg.queryForObject(TENANT_ROWS, String.class);
        String adminBefore = pg.queryForObject(ADMIN_ROWS, String.class);
        long auditBefore = pg.queryForObject("SELECT COUNT(*) FROM admin_audit_log WHERE action = 'view'", Long.class);

        List<Map.Entry<String, Object>> opens = List.of(
                Map.entry("order", order), Map.entry("piece", PIECE), Map.entry("shipment", shipment),
                Map.entry("unlinked_delivery", unlinked), Map.entry("merchant", T),
                Map.entry("return_request", request), Map.entry("user", user));
        for (Map.Entry<String, Object> e : opens) {
            AdminHttp.Res r = http.run(MockMvcRequestBuilders.get("/admin-api/records/" + e.getKey() + "/" + T + "/" + e.getValue())
                    .header("Host", AdminHttp.HOST).header("User-Agent", "TestBrowser/1.0"), cookie, ip);
            assertThat(r.status()).as(e.getKey() + " " + r.raw()).isEqualTo(200);
        }

        assertThat(pg.queryForObject(TENANT_ROWS, String.class)).isEqualTo(tenantBefore);
        assertThat(pg.queryForObject(ADMIN_ROWS, String.class)).isEqualTo(adminBefore);
        assertThat(pg.queryForObject("SELECT COUNT(*) FROM admin_audit_log WHERE action = 'view'", Long.class))
                .isEqualTo(auditBefore + opens.size());
    }

    @Test
    void w2_everyReadMethodIsAReadOnlyTransaction() {
        for (Class<?> c : List.of(com.traceability.admin.records.AdminRecordReads.class,
                com.traceability.admin.records.AdminRecordsService.Resolver.class)) {
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isPublic(m.getModifiers()) || m.isSynthetic()) continue;
                var tx = m.getAnnotation(org.springframework.transaction.annotation.Transactional.class);
                assertThat(tx).as(c.getSimpleName() + "." + m.getName() + " is @Transactional").isNotNull();
                assertThat(tx.readOnly()).as(c.getSimpleName() + "." + m.getName() + " readOnly").isTrue();
            }
        }
    }

    @Test
    void w3_recordsPackageHasNoWriteSql() throws IOException {
        try (var files = Files.walk(Path.of("src/main/java/com/traceability/admin/records"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                assertThat(src).as(f.toString()).doesNotContainPattern("(?i)\\b(INSERT\\s+INTO|UPDATE\\s+[a-z_]+\\s+SET|DELETE\\s+FROM|TRUNCATE)\\b");
            }
        }
    }
}
