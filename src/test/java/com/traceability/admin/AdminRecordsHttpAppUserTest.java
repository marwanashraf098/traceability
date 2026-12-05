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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A2b — record detail views end to end: the whole app on app_user (RLS), the admin pool as traced_admin,
 * real passkeys. Every view is read under the record's own tenant.
 *
 *   r1 order view (a normal Shopify order): header from the drawer's derivation, lines, every leg (forward incl. a
 *      superseded one, return), a piece returned and restocked after delivery still listed on its old order, return
 *      requests, the unified timeline (Shopify webhook topic, courier history, piece events, return events), masked
 *      customer; no raw payload, no customer PII in the serialized JSON.
 *   r2 portal pre-connect + Shopify-exchange shadow orders open (OrderDetailService ADMIN_ALL_KINDS — the guard entry),
 *      and their A2a search summaries are filled in now.
 *   r3 cross-tenant: an Alpha order id requested under Beta → 404 (and audited found:false); the same id under Alpha → 200.
 *   r4 why-stuck: deleted waybill re-created after pack → guided_unpack alert; cancelled after pack → guided_unpack;
 *      held Shopify-exchange shadow → ShopifyShadowOrders.pickState:HELD; a plain confirmed order → "Nothing blocking
 *      found" (rule null).
 *   r5 AWB view: a Bosta-deleted leg flagged; the unlinked delivery of the re-created waybill with relink_outcome
 *      refused:packed, through the unlinked id and through the leg.
 *   r6 piece view: full event timeline with worker names / System, orders over time (both orders a piece served).
 *   r7 merchant 360: masked owner email, connections (store, courier + key health, portal), billing, counts, last 10
 *      orders; return_request / user ids open their order / merchant.
 *   r8 audit: each open writes ONE admin_audit_log row action=view (tenant, entity type + id, found) with no PII.
 *   r9 no session → 401; unknown type → 404.
 *   r10 decision 17 — the admin order view is the merchant drawer's own derivation: detail + timeline run in both
 *      scopes on the same order issue the SAME statements, except the twins in OrderDetailService#adminOrderSql, each
 *      equal to its merchant statement with warehouse_orders → orders and nothing else; the results are equal.
 *
 * Revert checks (2026-12-05), each red then restored: AdminRecordReads' scope switched to MERCHANT → r1–r6, r8 red;
 * Masking.name dropped from the order header → r1, r2 red; pieces read from current_order_id only → r1 red; the view
 * loaded under Alpha whatever tenant was asked → r3 red; the view audit row removed → r3, r8 red; the shadow HELD rule
 * removed from WhyStuck → r4 red; the unlinked read narrowed to relink_outcome IS NULL → r5 red; an extra predicate
 * added to the admin header twin → r10 red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminRecordsHttpAppUserTest {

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

    static final UUID ALPHA = UUID.fromString("a1a1a1a1-0000-4000-8000-0000000000a1");
    static final UUID BETA = UUID.fromString("b2b2b2b2-0000-4000-8000-0000000000b2");
    static final String NAME = "Ahmed Mohamed";
    static final String PHONE = "01012345612";
    static final String STREET = "12 Tahrir Street";
    static final String CUSTOMER_EMAIL = "ahmed.customer@example.com";
    static final String OWNER_EMAIL = "sara.owner@example.com";
    static final String RAW_MARKER = "RAWPAYLOADMARKER";

    UUID alphaStore, owner, worker, variant, location;
    UUID normalOrder, secondOrder, portalOrder, shadowOrder, cancelledOrder, deletedOrder, plainOrder, betaOrder;
    UUID fwdOld, fwdLive, returnLeg, deletedLeg, request;
    long unlinkedId;
    static final String RESTOCKED_PIECE = "01HZX8K9Q2M3N4P5R6S7T8V9W0";
    static final String CANCEL_PIECE = "01HZX8K9Q2M3N4P5R6S7T8V9W1";
    static final String DELETED_PIECE = "01HZX8K9Q2M3N4P5R6S7T8V9W2";

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());

        pg.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled) VALUES (?, 'Alpha Co', 'alpha', true), (?, 'Beta Ltd', null, false)",
                ALPHA, BETA);
        alphaStore = UUID.randomUUID();
        UUID betaStore = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain, status) VALUES (?, ?, 'alpha-store.myshopify.com', 'connected'), "
                + "(?, ?, 'beta-store.myshopify.com', 'disconnected')", alphaStore, ALPHA, betaStore, BETA);
        owner = UUID.randomUUID();
        worker = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, role) VALUES (?, ?, 'Sara Owner', ?, 'owner'), "
                + "(?, ?, 'Karim Worker', 'karim.worker@example.com', 'worker')", owner, ALPHA, OWNER_EMAIL, worker, ALPHA);
        location = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Main Warehouse')", location, ALPHA);
        UUID product = UUID.randomUUID();
        variant = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, 'p1', 'Linen Shirt')",
                product, ALPHA, alphaStore);
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, 'v1', 'M / Blue', 'LS-M-B')",
                variant, ALPHA, product);

        // ── normal order: delivered, then returned and restocked ─────────────────────────────────────────────────
        normalOrder = order(ALPHA, alphaStore, "gid://shopify/Order/5551234567890", "#2001", "delivered", "shopify", NAME, PHONE);
        UUID line = line(normalOrder);
        fwdOld = leg(normalOrder, "445040001", "forward", "with_courier", "now() - interval '9 days'");
        pg.update("UPDATE shipments SET internal_state = 'cancelled', superseded_at = now() - interval '8 days', superseded_reason = 'shopify_tracking_edit' WHERE id = ?", fwdOld);
        fwdLive = leg(normalOrder, "445040002", "forward", "delivered", "now() - interval '8 days'");
        history(fwdLive, "with_courier", 21, "now() - interval '7 days'");
        history(fwdLive, "delivered", 45, "now() - interval '6 days'");
        returnLeg = leg(normalOrder, "445040003", "return", "returned", "now() - interval '4 days'");
        piece(RESTOCKED_PIECE, "P000123", "available", null);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status, allocated_at) VALUES (?, ?, ?, 'released', now() - interval '10 days')",
                ALPHA, line, RESTOCKED_PIECE);
        event(RESTOCKED_PIECE, "pack", worker, normalOrder, null, "reserved", "packed", "now() - interval '9 days'");
        event(RESTOCKED_PIECE, "handed_to_courier", worker, normalOrder, fwdLive, "packed", "with_courier", "now() - interval '7 days'");
        event(RESTOCKED_PIECE, "delivered", null, normalOrder, fwdLive, "with_courier", "delivered", "now() - interval '6 days'");
        event(RESTOCKED_PIECE, "return_received", worker, null, fwdLive, "delivered", "return_pending_inspection", "now() - interval '3 days'");
        event(RESTOCKED_PIECE, "restock", worker, null, null, "return_pending_inspection", "available", "now() - interval '2 days'");
        request = UUID.randomUUID();
        pg.update("INSERT INTO return_requests (id, tenant_id, order_id, reference, customer_email, return_shipment_id) "
                + "VALUES (?, ?, ?, 'RR-AB2CD3', ?, ?)", request, ALPHA, normalOrder, CUSTOMER_EMAIL, returnLeg);
        pg.update("INSERT INTO return_request_events (tenant_id, request_id, event_type, actor) VALUES (?, ?, 'approved', ?)",
                ALPHA, request, owner);
        pg.update("INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, processed_at) "
                + "VALUES (?, 'orders/updated', 'alpha-store.myshopify.com', 'wh-1', "
                + "jsonb_build_object('admin_graphql_api_id', 'gid://shopify/Order/5551234567890', 'note', ?), now())",
                ALPHA, RAW_MARKER);
        pg.update("UPDATE shipments SET raw = jsonb_build_object('note', ?) WHERE order_id = ?", RAW_MARKER, normalOrder);

        // the same piece later sold again on a second order
        secondOrder = order(ALPHA, alphaStore, "gid://shopify/Order/5551234567891", "#2002", "confirmed", "shopify", "Mona Ali", "01099990000");
        UUID line2 = line(secondOrder);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status, allocated_at) VALUES (?, ?, ?, 'released', now() - interval '1 day')",
                ALPHA, line2, RESTOCKED_PIECE);
        event(RESTOCKED_PIECE, "unscan", null, secondOrder, null, "reserved", "available", "now() - interval '1 day'");

        // ── portal pre-connect + shadow orders ───────────────────────────────────────────────────────────────────
        portalOrder = UUID.randomUUID();
        pg.update("""
                INSERT INTO orders (id, tenant_id, store_id, external_id, number, origin, shopify_order_gid, customer_name,
                                    customer_phone, status)
                VALUES (?, ?, ?, 'internal:portal:' || ?::text, '#900', 'portal_pre_connect', 'gid://shopify/Order/900', ?, ?, 'delivered')""",
                portalOrder, ALPHA, alphaStore, portalOrder, NAME, PHONE);
        line(portalOrder);
        shadowOrder = order(ALPHA, alphaStore, "internal:shopify-exchange:gid://shopify/Return/77", "#2001-X1", "confirmed",
                "shopify_exchange", NAME, PHONE);
        UUID shadowLine = line(shadowOrder);
        UUID ret = UUID.randomUUID(), xline = UUID.randomUUID(), shadow = UUID.randomUUID();
        pg.update("INSERT INTO shopify_returns (id, tenant_id, store_id, return_gid, order_id, order_gid, status, raw) "
                + "VALUES (?, ?, ?, 'gid://shopify/Return/77', ?, 'gid://shopify/Order/5551234567890', 'OPEN', '{}')",
                ret, ALPHA, alphaStore, normalOrder);
        pg.update("INSERT INTO shopify_exchange_lines (id, tenant_id, return_id, line_gid, variant_id, quantity, order_line_gids, raw) "
                + "VALUES (?, ?, ?, 'gid://shopify/ExchangeLineItem/1', ?, 1, ARRAY['gid://shopify/LineItem/91'], '{}')",
                xline, ALPHA, ret, variant);
        pg.update("INSERT INTO shopify_exchange_shadows (id, tenant_id, store_id, return_id, order_id, original_order_id, x_index, approved_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, 1, now() - interval '1 day')", shadow, ALPHA, alphaStore, ret, shadowOrder, normalOrder);
        pg.update("INSERT INTO shopify_exchange_shadow_lines (tenant_id, shadow_id, exchange_line_id, order_item_id, variant_id, quantity, live_quantity) "
                + "VALUES (?, ?, ?, ?, ?, 1, 1)", ALPHA, shadow, xline, shadowLine, variant);

        // ── cancelled after pack ─────────────────────────────────────────────────────────────────────────────────
        cancelledOrder = order(ALPHA, alphaStore, "gid://shopify/Order/5551234567892", "#2003", "cancelled", "shopify", NAME, PHONE);
        UUID cLine = line(cancelledOrder);
        leg(cancelledOrder, "445040010", "forward", "created", "now() - interval '2 days'");
        piece(CANCEL_PIECE, "P000124", "packed", cancelledOrder);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", ALPHA, cLine, CANCEL_PIECE);

        // ── waybill deleted in Bosta after pack; the merchant re-created it, the new delivery was refused (packed) ─
        deletedOrder = order(ALPHA, alphaStore, "gid://shopify/Order/5551234567893", "#2004", "awaiting_pickup", "shopify", NAME, PHONE);
        UUID dLine = line(deletedOrder);
        deletedLeg = leg(deletedOrder, "445040020", "forward", "created", "now() - interval '2 days'");
        pg.update("UPDATE shipments SET provider_deleted_at = now() - interval '1 day', provider_deleted_reason = 'deleted_in_bosta' WHERE id = ?", deletedLeg);
        piece(DELETED_PIECE, "P000125", "awaiting_pickup", deletedOrder);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", ALPHA, dLine, DELETED_PIECE);
        unlinkedId = pg.queryForObject("""
                INSERT INTO unlinked_bosta_deliveries (tenant_id, tracking_number, bosta_state_code, bosta_order_type,
                                                       business_reference, match_reason, relink_outcome, relink_at, raw)
                VALUES (?, '445040021', 10, 'SEND', '#2004', 'order_has_live_forward', 'refused:packed', now(),
                        jsonb_build_object('note', ?)) RETURNING id""", Long.class, ALPHA, RAW_MARKER);
        pg.update("""
                INSERT INTO unlinked_bosta_deliveries (tenant_id, tracking_number, bosta_state_code, bosta_order_type)
                VALUES (?, '445040020', 10, 'SEND')""", ALPHA);

        // ── nothing blocking ─────────────────────────────────────────────────────────────────────────────────────
        plainOrder = order(ALPHA, alphaStore, "gid://shopify/Order/5551234567894", "#2005", "confirmed", "shopify", NAME, PHONE);
        line(plainOrder);

        betaOrder = order(BETA, betaStore, "gid://shopify/Order/7770000000001", "#3001", "confirmed", "shopify", "Mona Ali", "01099990000");
    }

    // ── fixtures ────────────────────────────────────────────────────────────────────────────────────────────────

    UUID order(UUID tenant, UUID store, String ext, String number, String status, String origin, String name, String phone) {
        UUID id = UUID.randomUUID();
        pg.update("""
                INSERT INTO orders (id, tenant_id, store_id, external_id, number, origin, customer_name, customer_phone,
                                    address, placed_at, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, jsonb_build_object('firstLine', ?), now() - interval '10 days', ?::order_status)""",
                id, tenant, store, ext, number, origin, name, phone, STREET, status);
        return id;
    }

    UUID line(UUID order) {
        UUID id = UUID.randomUUID();
        UUID tenant = pg.queryForObject("SELECT tenant_id FROM orders WHERE id = ?", UUID.class, order);
        pg.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
                id, tenant, order, variant);
        return id;
    }

    UUID leg(UUID order, String tn, String legKind, String state, String createdAt) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO shipments (id, tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state, created_at) "
                + "VALUES (?, ?, ?, 'bosta', ?, ?, ?::shipment_internal_state, " + createdAt + ")",
                id, ALPHA, order, tn, legKind, state);
        return id;
    }

    void history(UUID shipment, String state, int providerState, String at) {
        pg.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, provider_state, occurred_at) "
                + "VALUES (?, ?, ?, ?, " + at + ")", ALPHA, shipment, state, providerState);
    }

    void piece(String id, String shortCode, String status, UUID currentOrder) {
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, current_location_id) "
                + "VALUES (?, ?, ?, ?, ?, ?::piece_status, ?, ?)", id, ALPHA, variant, "PC-" + id, shortCode, status, currentOrder, location);
    }

    void event(String piece, String type, UUID actor, UUID order, UUID shipment, String from, String to, String at) {
        pg.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, actor_user_id, order_id, shipment_id, from_status, "
                + "to_status, metadata, occurred_at) VALUES (?, ?, ?, ?, ?, ?, ?::piece_status, ?::piece_status, "
                + "jsonb_build_object('note', ?), " + at + ")", ALPHA, piece, type, actor, order, shipment, from, to, RAW_MARKER);
    }

    // ── http ────────────────────────────────────────────────────────────────────────────────────────────────────

    record Admin(String email, String cookie, String ip) {}

    Admin admin(String tag) throws Exception {
        String e = tag + "-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        String ip = "198.51.100." + (int) (Math.random() * 250 + 1);
        List<SoftAuthenticator> keys = http.enroll(e, ip);
        return new Admin(e, http.signIn(e, keys.get(0), ip).cookie(), ip);
    }

    AdminHttp.Res open(Admin a, String type, UUID tenant, Object id) throws Exception {
        return http.run(MockMvcRequestBuilders.get("/admin-api/records/" + type + "/" + tenant + "/" + id)
                .header("Host", AdminHttp.HOST).header("User-Agent", "TestBrowser/1.0"), a.cookie(), a.ip());
    }

    static void noPii(AdminHttp.Res r) {
        assertThat(r.raw()).doesNotContain("Ahmed").doesNotContain("Mohamed").doesNotContain(PHONE)
                .doesNotContain("5612").doesNotContain("Tahrir").doesNotContainIgnoringCase("ahmed.customer")
                .doesNotContain(OWNER_EMAIL).doesNotContain("sara.owner").doesNotContain(RAW_MARKER)
                .doesNotContain("Mona").doesNotContain("\"raw\"").doesNotContain("payload");
    }

    List<String> audit(Admin a) {
        return pg.queryForList("SELECT l.details::text FROM admin_audit_log l JOIN admin_users u ON u.id = l.admin_user_id "
                + "WHERE u.email = ? AND l.action = 'view' ORDER BY l.created_at, l.id", String.class, a.email());
    }

    static List<String> texts(JsonNode arr, String field) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(n.path(field).asText()));
        return out;
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r1_orderView_normalOrder() throws Exception {
        Admin a = admin("r1");
        AdminHttp.Res r = open(a, "order", ALPHA, normalOrder);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode v = r.body().get("view");
        assertThat(r.body().get("tenantName").asText()).isEqualTo("Alpha Co");
        JsonNode o = v.get("order");
        assertThat(o.get("number").asText()).isEqualTo("#2001");
        assertThat(o.get("kind").asText()).isEqualTo("shopify");
        assertThat(o.get("customer").asText()).isEqualTo("Ah••• M•••");
        assertThat(o.get("phone").asText()).contains("•").endsWith("12");
        assertThat(o.get("revealable").toString()).contains("customer_name").contains("customer_phone").contains("address");
        assertThat(v.get("lines")).hasSize(1);
        assertThat(v.get("lines").get(0).get("product").asText()).isEqualTo("Linen Shirt");

        JsonNode legs = v.get("shipments");
        assertThat(texts(legs, "trackingNumber")).contains("445040001", "445040002", "445040003");
        JsonNode old = find(legs, "trackingNumber", "445040001");
        assertThat(old.get("supersededReason").asText()).isEqualTo("shopify_tracking_edit");
        assertThat(old.has("supersededAt")).isTrue();
        assertThat(find(legs, "trackingNumber", "445040003").get("leg").asText()).isEqualTo("return");

        // restocked after the return — still on its old order
        JsonNode p = find(v.get("pieces"), "id", RESTOCKED_PIECE);
        assertThat(p.get("status").asText()).isEqualTo("available");
        assertThat(p.get("onOrderNow").asBoolean()).isFalse();
        assertThat(p.get("cameBack").asBoolean()).isTrue();

        assertThat(texts(v.get("returnRequests"), "reference")).containsExactly("RR-AB2CD3");

        JsonNode tl = v.get("timeline");
        List<String> keys = texts(tl, "key"), sources = texts(tl, "source");
        assertThat(sources).contains("shopify", "piece", "return", "shipment", "order");
        assertThat(keys).contains("shopify_webhook", "restock", "return_received", "handed_to_courier", "approved");
        assertThat(texts(tl, "detail")).contains("orders/updated");
        assertThat(texts(tl, "actor")).contains("Karim Worker", "System");
        List<String> at = texts(tl, "at");
        List<String> sorted = new ArrayList<>(at);
        sorted.sort(java.util.Comparator.reverseOrder());
        assertThat(at).as("newest first").isEqualTo(sorted);
        noPii(r);
    }

    @Test
    void r2_portalAndShadowOrdersOpen_andHaveSearchSummaries() throws Exception {
        Admin a = admin("r2");
        AdminHttp.Res portal = open(a, "order", ALPHA, portalOrder);
        assertThat(portal.status()).as(portal.raw()).isEqualTo(200);
        assertThat(portal.body().at("/view/order/kind").asText()).isEqualTo("portal_pre_connect");
        assertThat(portal.body().at("/view/order/number").asText()).isEqualTo("#900");
        noPii(portal);
        AdminHttp.Res shadow = open(a, "order", ALPHA, shadowOrder);
        assertThat(shadow.status()).as(shadow.raw()).isEqualTo(200);
        assertThat(shadow.body().at("/view/order/kind").asText()).isEqualTo("shopify_exchange_shadow");
        noPii(shadow);

        // A2a search: the shadow's number now has a summary (it was "No summary for this record yet").
        AdminHttp.Res s = http.run(MockMvcRequestBuilders.get("/admin-api/search").param("q", PHONE)
                .header("Host", AdminHttp.HOST).header("User-Agent", "TestBrowser/1.0"), a.cookie(), a.ip());
        assertThat(s.status()).as(s.raw()).isEqualTo(200);
        List<String> withSummary = new ArrayList<>();
        for (JsonNode g : s.body().get("groups")) {
            if (!g.get("entityType").asText().equals("order")) continue;
            for (JsonNode m : g.get("matches")) {
                if (m.has("summary") && !m.get("summary").isNull()) withSummary.add(m.at("/summary/number").asText());
            }
        }
        assertThat(withSummary).contains("#900", "#2001-X1", "#2001");
    }

    @Test
    void r3_crossTenant_notFound_positiveControl() throws Exception {
        Admin a = admin("r3");
        AdminHttp.Res wrong = open(a, "order", BETA, normalOrder);
        assertThat(wrong.status()).as(wrong.raw()).isEqualTo(404);
        assertThat(open(a, "order", ALPHA, betaOrder).status()).isEqualTo(404);
        assertThat(open(a, "piece", BETA, RESTOCKED_PIECE).status()).isEqualTo(404);
        assertThat(open(a, "shipment", BETA, fwdLive).status()).isEqualTo(404);
        assertThat(open(a, "order", ALPHA, normalOrder).status()).isEqualTo(200);
        assertThat(open(a, "order", BETA, betaOrder).status()).isEqualTo(200);
        assertThat(audit(a).get(0)).contains("\"found\": false").contains(BETA.toString());
    }

    @Test
    void r4_whyStuck_picksTheRightRule() throws Exception {
        Admin a = admin("r4");
        JsonNode deleted = open(a, "order", ALPHA, deletedOrder).body().at("/view/whyStuck");
        assertThat(deleted.get("rule").asText()).isEqualTo("alert:guided_unpack");
        assertThat(texts(deleted.get("findings"), "rule")).contains("FulfillService.pickRefusal:WAYBILL_DELETED_IN_BOSTA");

        JsonNode cancelled = open(a, "order", ALPHA, cancelledOrder).body().at("/view/whyStuck");
        assertThat(cancelled.get("rule").asText()).isEqualTo("alert:guided_unpack");

        JsonNode held = open(a, "order", ALPHA, shadowOrder).body().at("/view/whyStuck");
        assertThat(held.get("rule").asText()).isEqualTo("ShopifyShadowOrders.pickState:HELD");

        JsonNode plain = open(a, "order", ALPHA, plainOrder).body().at("/view/whyStuck");
        assertThat(plain.get("line").asText()).isEqualTo("Nothing blocking found");
        assertThat(plain.get("rule").isNull()).isTrue();

        // the AWB view asks the same rules about its linked order
        JsonNode awb = open(a, "shipment", ALPHA, deletedLeg).body().at("/view/whyStuck");
        assertThat(awb.get("rule").asText()).isEqualTo("alert:guided_unpack");
    }

    @Test
    void r5_awbView_deletedFlag_andRefusedRelink() throws Exception {
        Admin a = admin("r5");
        AdminHttp.Res byLeg = open(a, "shipment", ALPHA, deletedLeg);
        assertThat(byLeg.status()).as(byLeg.raw()).isEqualTo(200);
        JsonNode v = byLeg.body().get("view");
        assertThat(v.get("trackingNumber").asText()).isEqualTo("445040020");
        assertThat(v.get("legs").get(0).has("deletedInBostaAt")).isTrue();
        assertThat(v.get("legs").get(0).get("orderNumber").asText()).isEqualTo("#2004");
        assertThat(v.get("unlinked")).hasSize(1);
        noPii(byLeg);

        AdminHttp.Res byUnlinked = open(a, "unlinked_delivery", ALPHA, unlinkedId);
        assertThat(byUnlinked.status()).as(byUnlinked.raw()).isEqualTo(200);
        JsonNode u = byUnlinked.body().at("/view/unlinked/0");
        assertThat(u.get("relinkOutcome").asText()).isEqualTo("refused:packed");
        assertThat(u.get("matchReason").asText()).isEqualTo("order_has_live_forward");
        assertThat(byUnlinked.body().at("/view/legs")).isEmpty();
        noPii(byUnlinked);

        JsonNode superseded = open(a, "shipment", ALPHA, fwdOld).body().at("/view/legs/0");
        assertThat(superseded.get("supersededReason").asText()).isEqualTo("shopify_tracking_edit");
    }

    @Test
    void r6_pieceView_timelineAndOrdersOverTime() throws Exception {
        Admin a = admin("r6");
        AdminHttp.Res r = open(a, "piece", ALPHA, RESTOCKED_PIECE);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode v = r.body().get("view");
        assertThat(v.at("/piece/code").asText()).isEqualTo("P000123");
        assertThat(v.at("/piece/product").asText()).isEqualTo("Linen Shirt");
        assertThat(v.at("/piece/location").asText()).isEqualTo("Main Warehouse");
        assertThat(texts(v.get("orders"), "number")).containsExactly("#2001", "#2002");
        assertThat(texts(v.get("timeline"), "key")).containsExactly("unscan", "restock", "return_received", "delivered",
                "handed_to_courier", "pack");
        assertThat(texts(v.get("timeline"), "actor")).contains("Karim Worker", "System");
        assertThat(texts(v.get("timeline"), "trackingNumber")).contains("445040002");
        noPii(r);
    }

    @Test
    void r7_merchant360_andRedirects() throws Exception {
        Admin a = admin("r7");
        AdminHttp.Res r = open(a, "merchant", ALPHA, ALPHA);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode v = r.body().get("view");
        assertThat(v.get("name").asText()).isEqualTo("Alpha Co");
        assertThat(v.at("/owner/email").asText()).isEqualTo("s•••@e•••.com");
        assertThat(texts(v.at("/connections/stores"), "shopDomain")).containsExactly("alpha-store.myshopify.com");
        assertThat(v.at("/connections/returnsPortal/enabled").asBoolean()).isTrue();
        assertThat(v.at("/connections/returnsPortal/slug").asText()).isEqualTo("alpha");
        assertThat(v.at("/billing/state").asText()).isNotBlank();
        assertThat(v.at("/counts/ordersLast30Days").asLong()).isEqualTo(5); // portal + shadow rows are not sales
        assertThat(v.at("/counts/piecesByStatus/available").asLong()).isEqualTo(1);
        assertThat(v.at("/counts/openExceptions/high").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(v.get("recentOrders").size()).isBetween(1, 10);
        noPii(r);

        AdminHttp.Res rr = open(a, "return_request", ALPHA, request);
        assertThat(rr.status()).isEqualTo(200);
        assertThat(rr.body().get("type").asText()).isEqualTo("order");
        assertThat(rr.body().get("id").asText()).isEqualTo(normalOrder.toString());
        AdminHttp.Res u = open(a, "user", ALPHA, owner);
        assertThat(u.body().get("type").asText()).isEqualTo("merchant");
        assertThat(open(a, "merchant", ALPHA, BETA).status()).isEqualTo(404);
    }

    @Test
    void r8_everyOpenAudited_withoutPii() throws Exception {
        Admin a = admin("r8");
        open(a, "order", ALPHA, normalOrder);
        open(a, "piece", ALPHA, RESTOCKED_PIECE);
        open(a, "return_request", ALPHA, request);
        List<String> rows = audit(a);
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0)).contains("\"entityType\": \"order\"").contains(normalOrder.toString())
                .contains(ALPHA.toString()).contains("\"found\": true");
        assertThat(rows.get(1)).contains("\"entityType\": \"piece\"").contains(RESTOCKED_PIECE);
        assertThat(rows.get(2)).contains("\"openedAs\": \"order\"");
        for (String d : rows) {
            assertThat(d).doesNotContain("Ahmed").doesNotContain(PHONE).doesNotContain("Tahrir").doesNotContain("#2001")
                    .doesNotContain("Linen").doesNotContainIgnoringCase("example.com");
        }
    }

    @Test
    void r9_noSession_unknownType() throws Exception {
        AdminHttp.Res none = http.run(MockMvcRequestBuilders.get("/admin-api/records/order/" + ALPHA + "/" + normalOrder)
                .header("Host", AdminHttp.HOST), null, "198.51.100.9");
        assertThat(none.status()).isEqualTo(401);
        Admin a = admin("r9");
        assertThat(open(a, "tenant_secrets", ALPHA, normalOrder).status()).isEqualTo(404);
        assertThat(open(a, "order", ALPHA, "not-a-uuid").status()).isEqualTo(404);
    }

    @Autowired javax.sql.DataSource dataSource;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @Autowired com.traceability.inventory.FulfillService fulfillService;

    /** Records every statement text the service sends (SqlProvider creators; others as "<unprepared>"). */
    static final class RecordingJdbc extends JdbcTemplate {
        final List<String> sql = new ArrayList<>();

        RecordingJdbc(javax.sql.DataSource ds) {
            super(ds);
        }

        // Every parameterised read (queryForList / queryForObject / query with args, unprepared creators too) funnels here.
        @Override
        public <T> T query(org.springframework.jdbc.core.PreparedStatementCreator psc,
                           org.springframework.jdbc.core.PreparedStatementSetter pss,
                           org.springframework.jdbc.core.ResultSetExtractor<T> rse) {
            sql.add(psc instanceof org.springframework.jdbc.core.SqlProvider sp ? sp.getSql() : "<unprepared>");
            return super.query(psc, pss, rse);
        }

        @Override
        public <T> T query(String s, org.springframework.jdbc.core.ResultSetExtractor<T> rse) {
            sql.add(s);
            return super.query(s, rse);
        }
    }

    @Test
    void r10_adminScope_isTheMerchantDerivation_withOnlyTheRelationSwapped() {
        for (UUID id : List.of(normalOrder, deletedOrder, cancelledOrder)) {
            RecordingJdbc merchantJdbc = new RecordingJdbc(dataSource), adminJdbc = new RecordingJdbc(dataSource);
            var merchant = new com.traceability.fulfillment.OrderDetailService(merchantJdbc, mapper, txm, fulfillService);
            var admin = new com.traceability.fulfillment.OrderDetailService(adminJdbc, mapper, txm, fulfillService);
            var tt = new org.springframework.transaction.support.TransactionTemplate(txm);
            tt.setReadOnly(true);
            Object[] m = com.traceability.tenancy.TenantContext.runAs(ALPHA, () -> tt.execute(st ->
                    new Object[]{merchant.detail(id), merchant.timeline(id)}));
            Object[] a = com.traceability.tenancy.TenantContext.runAs(ALPHA, () -> tt.execute(st ->
                    new Object[]{admin.detail(id, com.traceability.fulfillment.OrderDetailService.Scope.ADMIN_ALL_KINDS),
                                 admin.timeline(id, com.traceability.fulfillment.OrderDetailService.Scope.ADMIN_ALL_KINDS)}));
            assertThat(a[0]).as("detail equal").isEqualTo(m[0]);
            assertThat(a[1]).as("timeline equal").isEqualTo(m[1]);
            assertThat(merchantJdbc.sql).as("recorded").isNotEmpty();
            assertThat(adminJdbc.sql).hasSameSizeAs(merchantJdbc.sql);
            int twins = 0;
            for (int i = 0; i < merchantJdbc.sql.size(); i++) {
                String ms = merchantJdbc.sql.get(i), as = adminJdbc.sql.get(i);
                if (ms.equals(as)) continue;
                twins++;
                assertThat(as).as("twin of statement " + i).isEqualTo(ms.replace("warehouse_orders", "orders"));
                assertThat(ms).contains("warehouse_orders");
            }
            assertThat(twins).as("header, cancel-pending, shipping badge, timeline header").isGreaterThanOrEqualTo(3);
        }
    }

    static JsonNode find(JsonNode arr, String field, String value) {
        for (JsonNode n : arr) if (value.equals(n.path(field).asText())) return n;
        throw new AssertionError(field + "=" + value + " not in " + arr);
    }
}
