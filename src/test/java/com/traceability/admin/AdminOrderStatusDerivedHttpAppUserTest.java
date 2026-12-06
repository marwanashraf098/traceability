package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin order view and the merchant 360's "Last orders" show the status the merchant sees (OrderStatusDeriver,
 * PR #17 "order status follows the waybill") — never the stored orders.status, which stays 'awaiting_pickup' / 'new'
 * after the courier delivered. Whole app on app_user (RLS), admin pool as traced_admin, real passkeys.
 *
 *   d1 order view header: stored 'awaiting_pickup', newest live forward leg delivered → status.delivered (+ a tone);
 *      the why-stuck line still answers ("Nothing blocking found", rule null).
 *   d2 merchant 360 "Last orders": the same order's row carries status.delivered + statusTone; a stored-'new' order
 *      whose leg is with the courier doesn't read "status.new".
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminOrderStatusDerivedHttpAppUserTest {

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
        r.add("traced.admin.audit-pepper", () -> "audit-pepper-test-0123456789-abcdefghijklmnop");
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;

    JdbcTemplate pg;
    AdminHttp http;

    static final UUID TENANT = UUID.fromString("d1d1d1d1-0000-4000-8000-0000000000d1");
    UUID store, variant, deliveredOrder, withCourierOrder;

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());

        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Delta Co')", TENANT);
        store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain, status) VALUES (?, ?, 'delta-store.myshopify.com', 'connected')",
                store, TENANT);
        UUID product = UUID.randomUUID();
        variant = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, 'p1', 'Linen Shirt')",
                product, TENANT, store);
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, 'v1', 'M', 'LS-M')",
                variant, TENANT, product);

        // stored status never followed the courier: still 'awaiting_pickup' after delivery
        deliveredOrder = order("gid://shopify/Order/8800000000001", "#4001", "awaiting_pickup", "now() - interval '3 days'");
        UUID leg = leg(deliveredOrder, "445050001", "delivered");
        history(leg, "with_courier", 21, "now() - interval '2 days'");
        history(leg, "delivered", 45, "now() - interval '1 day'");

        // stored 'new' (packed outside Traced), the waybill is with the courier
        withCourierOrder = order("gid://shopify/Order/8800000000002", "#4002", "new", "now() - interval '2 days'");
        UUID leg2 = leg(withCourierOrder, "445050002", "with_courier");
        history(leg2, "with_courier", 21, "now() - interval '1 day'");
    }

    UUID order(String ext, String number, String status, String placedAt) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, origin, placed_at, status) "
                + "VALUES (?, ?, ?, ?, ?, 'shopify', " + placedAt + ", ?::order_status)",
                id, TENANT, store, ext, number, status);
        pg.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
                UUID.randomUUID(), TENANT, id, variant);
        return id;
    }

    UUID leg(UUID order, String tn, String state) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state, created_at) "
                + "VALUES (?, ?, ?, 'bosta', ?, 'forward', ?::shipment_internal_state, now() - interval '3 days')",
                id, TENANT, order, tn, state);
        return id;
    }

    void history(UUID shipment, String state, int providerState, String at) {
        pg.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, provider_state, occurred_at) "
                + "VALUES (?, ?, ?, ?, " + at + ")", TENANT, shipment, state, providerState);
    }

    record Admin(String cookie, String ip) {}

    Admin admin(String tag) throws Exception {
        String e = tag + "-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        String ip = "198.51.100." + (int) (Math.random() * 250 + 1);
        List<SoftAuthenticator> keys = http.enroll(e, ip);
        return new Admin(http.signIn(e, keys.get(0), ip).cookie(), ip);
    }

    AdminHttp.Res open(Admin a, String type, Object id) throws Exception {
        return http.run(MockMvcRequestBuilders.get("/admin-api/records/" + type + "/" + TENANT + "/" + id)
                .header("Host", AdminHttp.HOST).header("User-Agent", "TestBrowser/1.0"), a.cookie(), a.ip());
    }

    static JsonNode row(JsonNode rows, String number) {
        for (JsonNode r : rows) if (number.equals(r.path("number").asText())) return r;
        throw new AssertionError("no row " + number + " in " + rows);
    }

    @Test
    void d1_orderView_headerFollowsTheWaybill_andWhyStuckStillAnswers() throws Exception {
        AdminHttp.Res r = open(admin("d1"), "order", deliveredOrder);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode o = r.body().at("/view/order");
        assertThat(o.get("status").asText()).isEqualTo("status.delivered");
        assertThat(o.get("statusTone").asText()).isNotBlank();
        JsonNode why = r.body().at("/view/whyStuck");
        assertThat(why.get("line").asText()).isEqualTo("Nothing blocking found");
        assertThat(why.get("rule").isNull()).isTrue();
    }

    @Test
    void d2_merchantLastOrders_showTheDerivedStatus_notTheStoredColumn() throws Exception {
        AdminHttp.Res r = open(admin("d2"), "merchant", TENANT);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode rows = r.body().at("/view/recentOrders");
        JsonNode delivered = row(rows, "#4001");
        assertThat(delivered.get("status").asText()).isEqualTo("status.delivered");
        assertThat(delivered.get("statusTone").asText()).isNotBlank();
        JsonNode withCourier = row(rows, "#4002");
        assertThat(withCourier.get("status").asText()).isNotEqualTo("new").isNotEqualTo("status.new");
        assertThat(withCourier.get("statusTone").asText()).isNotBlank();
    }
}
