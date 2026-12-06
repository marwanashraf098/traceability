package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.admin.merchants.MerchantFacts;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Super admin A3a — the Merchants page end to end: the whole app on app_user (RLS), the admin pool as traced_admin,
 * real passkeys. Each tenant's facts are read under that tenant.
 *
 *   m1 one row per tenant with the documented status (Active / Shopify disconnected + disconnected_at + reason /
 *      Receiving / Went quiet / Integrated only / Signed up only / Test for a simulated-courier tenant), couriers,
 *      pieces, % barcoded and % packed in Traced (last 30 d) and open portal requests — each tenant's counts are its own.
 *   m2 masking + hints: no owner email or phone in any response; signups newest first with the masked owner email /
 *      phone and the owner's user id (for the existing reveal); duplicate hints on both tenants sharing an owner email,
 *      test-like name and "no activity after 14 days" hints.
 *   m3 flags: a PUT without X-Admin-CSRF → 403; with it → saved, the next list (cached facts) shows the tenant as Test
 *      at once; ONE tenant_flags_changed audit row with before / after and "note changed" — never the note text;
 *      note > 500 → 400; unknown tenant → 404; GET flags.
 *   m4 demo leads masked, newest first; reveal with a 6-minute-old step-up → 403 STEP_UP_REQUIRED, after a step-up → the value,
 *      audited reveal (demo_lead, field) without the value.
 *   m5 every list load writes ONE merchants_list audit row (view, rows) with no PII.
 *   m6 one tenant's read failing → that row says unavailable, the page still answers 200.
 *   m7 the facts are cached: a second load within 60 s reads no tenant again.
 *   m8 the grants: app_user can't read admin_tenant_flags (42501); traced_admin may read demo_leads' email but not ip.
 *
 * Revert checks (2026-12-05), each red then restored: Masking.email dropped from the signups owner email → m2 red;
 * the flags read from the cache instead of fresh per load → m3 red; the note text copied into the audit → m3 red;
 * the per-tenant try/catch removed from AdminTenantLoop → m6 red (500); the step-up check removed from
 * revealDemoLead → m4 red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminMerchantsHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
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
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;
    @SpyBean MerchantFacts facts;
    @Autowired TenantSnapshots snapshots;

    @Autowired MockMvc mvc;

    JdbcTemplate pg;
    AdminHttp http;

    static final String SHARED_EMAIL = "founder.nile@example.com";
    static final String OWNER_PHONE = "01055512399";
    static final String LEAD_EMAIL = "lead.person@example.com";
    static final String NOTE = "Churned in November — keep for reference";

    final Map<String, UUID> t = new HashMap<>();
    UUID variant;

    @BeforeAll
    void setUp() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());

        tenant("active", "Nile Threads", 40, SHARED_EMAIL, OWNER_PHONE);
        tenant("disconnected", "Little Steps", 60, "steps@example.com", null);
        tenant("receiving", "Golden Thread", 5, "golden@example.com", null);
        tenant("quiet", "Delta Denim", 90, "delta@example.com", null);
        tenant("integrated", "Sandy Paws", 3, "paws@example.com", null);
        tenant("signedup", "Razed", 20, SHARED_EMAIL.toUpperCase(), null);
        tenant("testy", "test shop", 1, "t@example.com", null);
        tenant("simulated", "Review Store", 2, "reviewer@example.com", null);
        tenant("broken", "Broken Co", 4, "broken@example.com", null);

        for (String k : List.of("active", "receiving", "quiet", "integrated", "simulated")) store(k, "connected", null);
        store("disconnected", "disconnected", "app_uninstalled");
        pg.update("INSERT INTO tenant_courier_simulation (tenant_id) VALUES (?)", t.get("simulated"));
        pg.update("INSERT INTO courier_accounts (tenant_id, provider, status, api_key_encrypted) VALUES (?, 'bosta', 'active', 'v2:x')",
                t.get("active"));
        pg.update("UPDATE tenants SET generic_courier_enabled = true WHERE id = ?", t.get("receiving"));

        // Active: 2 orders shipped in the last 30 days, one packed in Traced; 2 lines, one barcoded; 2 open requests.
        UUID a = t.get("active");
        UUID store = pg.queryForObject("SELECT id FROM stores WHERE tenant_id = ?", UUID.class, a);
        UUID loc = location(a);
        variant = variant(a, store);
        UUID o1 = order(a, store, "#1001"), o2 = order(a, store, "#1002");
        UUID l1 = line(a, o1), l2 = line(a, o2);
        leg(a, o1, "445000001", "delivered");
        leg(a, o2, "445000002", "with_courier");
        piece(a, "01HZA3MERCH0000000000000A1", loc);
        piece(a, "01HZA3MERCH0000000000000A2", loc);
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')",
                a, l1, "01HZA3MERCH0000000000000A1");
        event(a, "01HZA3MERCH0000000000000A1", "received", null, "now() - interval '20 days'");
        event(a, "01HZA3MERCH0000000000000A1", "pack", o1, "now() - interval '1 day'");
        pg.update("INSERT INTO return_requests (tenant_id, order_id, reference, status) VALUES (?, ?, 'RR-AB2CD4', 'approved'), "
                + "(?, ?, 'RR-AB2CD5', 'requested'), (?, ?, 'RR-AB2CD6', 'refunded')", a, o1, a, o1, a, o2);

        // Receiving: pieces received today, never packed.
        UUID r = t.get("receiving");
        UUID rStore = pg.queryForObject("SELECT id FROM stores WHERE tenant_id = ?", UUID.class, r);
        UUID rLoc = location(r);
        UUID rVar = variant(r, rStore);
        piece(r, "01HZA3MERCH0000000000000R1", rLoc, rVar);
        event(r, "01HZA3MERCH0000000000000R1", "received", null, "now() - interval '2 hours'");

        // Went quiet: activity 20 days ago only.
        UUID q = t.get("quiet");
        UUID qStore = pg.queryForObject("SELECT id FROM stores WHERE tenant_id = ?", UUID.class, q);
        UUID qLoc = location(q);
        UUID qVar = variant(q, qStore);
        piece(q, "01HZA3MERCH0000000000000Q1", qLoc, qVar);
        event(q, "01HZA3MERCH0000000000000Q1", "received", null, "now() - interval '20 days'");

        pg.update("INSERT INTO demo_leads (name, email, phone, ip, created_at) VALUES "
                + "('Old Lead', 'old.lead@example.com', '01011112222', '203.0.113.9', now() - interval '3 days'), "
                + "('Lead Person', ?, '01033334444', '203.0.113.10', now())", LEAD_EMAIL);

        Mockito.doThrow(new IllegalStateException("simulated read failure"))
                .when(facts).read(eq(t.get("broken")));
        snapshots.run(true); // A3p: the pages read the background snapshot
    }

    // ── fixtures ────────────────────────────────────────────────────────────────────────────────────────────────

    void tenant(String key, String name, int daysAgo, String ownerEmail, String ownerPhone) {
        UUID id = UUID.randomUUID();
        t.put(key, id);
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, now() - make_interval(days => ?))",
                id, name, daysAgo);
        pg.update("INSERT INTO users (tenant_id, name, email, phone, role) VALUES (?, 'Owner Person', ?, ?, 'owner')",
                id, ownerEmail, ownerPhone);
    }

    void store(String key, String status, String reason) {
        pg.update("INSERT INTO stores (tenant_id, shop_domain, status, disconnect_reason, disconnected_at) "
                        + "VALUES (?, ?, ?::store_status, ?, CASE WHEN ? = 'disconnected' THEN now() - interval '5 days' END)",
                t.get(key), key + "-store.myshopify.com", status, reason, status);
    }

    UUID location(UUID tenant) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Main Warehouse')", id, tenant);
        return id;
    }

    UUID variant(UUID tenant, UUID store) {
        UUID p = UUID.randomUUID(), v = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Shirt')",
                p, tenant, store, "p-" + p);
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'M', ?)",
                v, tenant, p, "v-" + v, "SKU-" + v.toString().substring(0, 6));
        return v;
    }

    UUID order(UUID tenant, UUID store, String number) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, placed_at, status) "
                + "VALUES (?, ?, ?, ?, ?, now() - interval '3 days', 'confirmed')", id, tenant, store, "gid://shopify/Order/" + id, number);
        return id;
    }

    UUID line(UUID tenant, UUID order) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
                id, tenant, order, variant);
        return id;
    }

    void leg(UUID tenant, UUID order, String tn, String state) {
        pg.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state) "
                + "VALUES (?, ?, 'bosta', ?, 'forward', ?::shipment_internal_state)", tenant, order, tn, state);
    }

    void piece(UUID tenant, String id, UUID loc) {
        piece(tenant, id, loc, variant);
    }

    void piece(UUID tenant, String id, UUID loc, UUID var) {
        pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) "
                + "VALUES (?, ?, ?, ?, ?, 'available', ?)", id, tenant, var, "PC-" + id, "S" + id.substring(20), loc);
    }

    void event(UUID tenant, String piece, String type, UUID order, String at) {
        pg.update("INSERT INTO piece_events (tenant_id, piece_id, event_type, order_id, to_status, occurred_at) "
                + "VALUES (?, ?, ?, ?, 'available', " + at + ")", tenant, piece, type, order);
    }

    // ── http ────────────────────────────────────────────────────────────────────────────────────────────────────

    record Admin(String email, String cookie, String ip, SoftAuthenticator key) {}

    Admin admin(String tag) throws Exception {
        String e = tag + "-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        String ip = "198.51.100." + (int) (Math.random() * 250 + 1);
        List<SoftAuthenticator> keys = http.enroll(e, ip);
        return new Admin(e, http.signIn(e, keys.get(0), ip).cookie(), ip, keys.get(0));
    }

    AdminHttp.Res get(Admin a, String path) throws Exception {
        return http.get(path, a.cookie(), a.ip());
    }

    AdminHttp.Res put(Admin a, String path, String json, boolean csrf) throws Exception {
        var b = MockMvcRequestBuilders.put(path).header("Host", AdminHttp.HOST).header("Origin", AdminHttp.ORIGIN)
                .header("User-Agent", "TestBrowser/1.0").contentType(MediaType.APPLICATION_JSON).content(json);
        if (csrf) b.header(AdminHostFilter.CSRF_HEADER, "1");
        return http.run(b, a.cookie(), a.ip());
    }

    JsonNode rowOf(JsonNode list, String key) {
        for (JsonNode r : list.get("rows")) if (r.get("tenantId").asText().equals(t.get(key).toString())) return r;
        throw new AssertionError("no row for " + key);
    }

    List<String> audit(Admin a, String action) {
        return pg.queryForList("SELECT l.details::text FROM admin_audit_log l JOIN admin_users u ON u.id = l.admin_user_id "
                + "WHERE u.email = ? AND l.action = ? ORDER BY l.created_at, l.id", String.class, a.email(), action);
    }

    static void noOwnerPii(AdminHttp.Res r) {
        assertThat(r.raw()).doesNotContainIgnoringCase(SHARED_EMAIL).doesNotContainIgnoringCase("founder.nile")
                .doesNotContain(OWNER_PHONE).doesNotContain("steps@example.com").doesNotContain(LEAD_EMAIL)
                .doesNotContain("01033334444").doesNotContain("203.0.113");
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void m1_rowsAndStatuses() throws Exception {
        Admin a = admin("m1");
        AdminHttp.Res r = get(a, "/admin-api/merchants");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.body().get("rows").size()).isGreaterThanOrEqualTo(9);

        JsonNode act = rowOf(r.body(), "active");
        assertThat(act.get("status").asText()).isEqualTo("active");
        assertThat(act.get("couriers").toString()).isEqualTo("[\"bosta\"]");
        assertThat(act.get("shopify").get("state").asText()).isEqualTo("connected");
        assertThat(act.get("pieces").asLong()).isEqualTo(2);
        assertThat(act.get("shippedLast30Days").asLong()).isEqualTo(2);
        assertThat(act.get("packedInTracedPct").asInt()).isEqualTo(50);
        assertThat(act.get("barcodedPct").asInt()).isEqualTo(50);
        assertThat(act.get("openPortalRequests").asLong()).isEqualTo(2);
        assertThat(act.has("lastActivityAt")).isTrue();

        JsonNode dis = rowOf(r.body(), "disconnected");
        assertThat(dis.get("status").asText()).isEqualTo("shopify_disconnected");
        assertThat(dis.get("shopify").get("state").asText()).isEqualTo("disconnected");
        assertThat(dis.get("shopify").get("disconnectReason").asText()).isEqualTo("app_uninstalled");
        assertThat(dis.get("shopify").has("disconnectedAt")).isTrue();

        JsonNode rec = rowOf(r.body(), "receiving");
        assertThat(rec.get("status").asText()).isEqualTo("receiving");
        assertThat(rec.get("couriers").toString()).isEqualTo("[\"other\"]");
        assertThat(rec.get("pieces").asLong()).isEqualTo(1); // its own piece only — not Active's two
        assertThat(rec.has("packedInTracedPct")).isFalse();  // nothing shipped → no percentage

        assertThat(rowOf(r.body(), "quiet").get("status").asText()).isEqualTo("went_quiet");
        assertThat(rowOf(r.body(), "integrated").get("status").asText()).isEqualTo("integrated_only");
        assertThat(rowOf(r.body(), "signedup").get("status").asText()).isEqualTo("signed_up_only");
        assertThat(rowOf(r.body(), "simulated").get("status").asText()).isEqualTo("test");
        assertThat(r.body().get("statuses").size()).isEqualTo(7);
    }

    @Test
    void m2_maskingAndHints() throws Exception {
        Admin a = admin("m2");
        AdminHttp.Res list = get(a, "/admin-api/merchants");
        noOwnerPii(list);
        JsonNode act = rowOf(list.body(), "active"), up = rowOf(list.body(), "signedup");
        assertThat(act.get("hints").toString()).contains("duplicate").contains("Same owner email as Razed");
        assertThat(up.get("hints").toString()).contains("Same owner email as Nile Threads").contains("no_activity");
        assertThat(rowOf(list.body(), "testy").get("hints").toString()).contains("test_like_name");
        assertThat(act.get("hints").toString()).doesNotContain("no_activity").doesNotContain("test_like_name");

        AdminHttp.Res s = get(a, "/admin-api/merchants/signups");
        assertThat(s.status()).as(s.raw()).isEqualTo(200);
        noOwnerPii(s);
        JsonNode rows = s.body().get("rows");
        List<String> order = new java.util.ArrayList<>();
        for (JsonNode n : rows) if (t.containsValue(UUID.fromString(n.get("tenantId").asText()))) order.add(n.get("tenantId").asText());
        assertThat(order.get(0)).isEqualTo(t.get("testy").toString());               // newest first
        assertThat(order.get(order.size() - 1)).isEqualTo(t.get("quiet").toString()); // oldest last
        JsonNode nile = null;
        for (JsonNode n : rows) if (n.get("tenantId").asText().equals(t.get("active").toString())) nile = n;
        assertThat(nile.get("ownerEmail").asText()).isEqualTo("f•••@e•••.com");
        assertThat(nile.get("ownerPhone").asText()).isEqualTo("+20 10• ••• ••99");
        assertThat(nile.get("ownerUserId").asText()).isEqualTo(pg.queryForObject(
                "SELECT id::text FROM users WHERE tenant_id = ?", String.class, t.get("active")));
    }

    @Test
    void m3_flags() throws Exception {
        Admin a = admin("m3");
        UUID target = t.get("integrated");
        String path = "/admin-api/merchants/" + target + "/flags";
        String body = "{\"isTest\":true,\"ignoreInHealth\":true,\"note\":\"" + NOTE + "\"}";
        assertThat(get(a, "/admin-api/merchants").status()).isEqualTo(200); // facts now cached
        assertThat(put(a, path, body, false).status()).isEqualTo(403);
        assertThat(pg.queryForObject("SELECT COUNT(*) FROM admin_tenant_flags WHERE tenant_id = ?", Integer.class, target))
                .isZero();

        AdminHttp.Res ok = put(a, path, body, true);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        assertThat(ok.body().get("isTest").asBoolean()).isTrue();
        assertThat(ok.body().get("note").asText()).isEqualTo(NOTE);

        JsonNode row = rowOf(get(a, "/admin-api/merchants").body(), "integrated");
        assertThat(row.get("status").asText()).isEqualTo("test");
        assertThat(row.get("flags").get("ignoreInHealth").asBoolean()).isTrue();

        List<String> changes = audit(a, "tenant_flags_changed");
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0)).contains(target.toString()).contains("\"before\"").contains("\"after\"")
                .contains("note changed").doesNotContain("Churned").doesNotContain("November");

        assertThat(put(a, path, "{\"note\":\"" + "x".repeat(501) + "\"}", true).status()).isEqualTo(400);
        assertThat(put(a, "/admin-api/merchants/" + UUID.randomUUID() + "/flags", "{\"isTest\":true}", true).status())
                .isEqualTo(404);
        AdminHttp.Res g = get(a, path);
        assertThat(g.status()).isEqualTo(200);
        assertThat(g.body().get("ignoreInHealth").asBoolean()).isTrue();

        // Unset again: the next list shows it as before at once.
        assertThat(put(a, path, "{\"isTest\":false}", true).status()).isEqualTo(200);
        assertThat(rowOf(get(a, "/admin-api/merchants").body(), "integrated").get("status").asText())
                .isEqualTo("integrated_only");
        assertThat(audit(a, "tenant_flags_changed")).hasSize(2);
        assertThat(audit(a, "tenant_flags_changed").get(1)).doesNotContain("note changed");
    }

    @Test
    void m4_demoLeads() throws Exception {
        Admin a = admin("m4");
        AdminHttp.Res r = get(a, "/admin-api/merchants/demo-leads");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        noOwnerPii(r);
        JsonNode first = r.body().get("rows").get(0);
        assertThat(first.get("email").asText()).isEqualTo("l•••@e•••.com");
        assertThat(first.get("name").asText()).isEqualTo("Le••• P•••");
        assertThat(first.has("ip")).isFalse();

        String revealPath = "/admin-api/merchants/demo-leads/" + first.get("id").asText() + "/reveal";
        pg.update("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE admin_user_id = "
                + "(SELECT id FROM admin_users WHERE email = ?)", a.email());
        AdminHttp.Res no = http.post(revealPath, Map.of("field", "email"), a.cookie(), a.ip());
        assertThat(no.status()).isEqualTo(403);
        assertThat(no.body().get("code").asText()).isEqualTo("STEP_UP_REQUIRED");

        assertThat(http.stepUp(a.cookie(), a.key(), a.ip()).status()).isEqualTo(200);
        AdminHttp.Res yes = http.post(revealPath, Map.of("field", "email"), a.cookie(), a.ip());
        assertThat(yes.status()).as(yes.raw()).isEqualTo(200);
        assertThat(yes.body().get("value").asText()).isEqualTo(LEAD_EMAIL);
        assertThat(http.post(revealPath, Map.of("field", "ip"), a.cookie(), a.ip()).status()).isEqualTo(400);

        List<String> reveals = audit(a, "reveal");
        assertThat(reveals).hasSize(1);
        assertThat(reveals.get(0)).contains("demo_lead").contains("\"field\": \"email\"").doesNotContain(LEAD_EMAIL)
                .doesNotContain("lead.person");
    }

    @Test
    void m5_oneAuditRowPerLoad() throws Exception {
        Admin a = admin("m5");
        get(a, "/admin-api/merchants");
        get(a, "/admin-api/merchants");
        get(a, "/admin-api/merchants/signups");
        get(a, "/admin-api/merchants/demo-leads");
        List<String> rows = audit(a, "merchants_list");
        assertThat(rows).hasSize(4);
        assertThat(rows.get(0)).contains("\"view\": \"merchants\"").contains("\"rows\"");
        assertThat(rows.get(2)).contains("\"view\": \"signups\"");
        assertThat(rows.get(3)).contains("\"view\": \"demo_leads\"");
        for (String d : rows) {
            assertThat(d).doesNotContain("@").doesNotContain("Nile").doesNotContain(OWNER_PHONE);
        }
    }

    @Test
    void m6_oneTenantFailing_rowUnavailable_pageOk() throws Exception {
        Admin a = admin("m6");
        AdminHttp.Res r = get(a, "/admin-api/merchants");
        assertThat(r.status()).isEqualTo(200);
        JsonNode broken = rowOf(r.body(), "broken");
        assertThat(broken.get("unavailable").asBoolean()).isTrue();
        assertThat(broken.get("name").asText()).isEqualTo("Broken Co");
        assertThat(broken.has("status")).isFalse();
        assertThat(rowOf(r.body(), "active").get("status").asText()).isEqualTo("active");
        assertThat(audit(a, "merchants_list").get(0)).contains("\"unavailable\": 1");
    }

    @Test
    void m7_factsCachedSixtySeconds() throws Exception {
        Admin a = admin("m7");
        get(a, "/admin-api/merchants");
        Mockito.clearInvocations(facts);
        get(a, "/admin-api/merchants");
        get(a, "/admin-api/merchants/signups");
        Mockito.verify(facts, Mockito.never()).read(any());
    }

    @Test
    void m8_grants() throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "testpw")) {
            assertThatThrownBy(() -> c.createStatement().executeQuery("SELECT count(*) FROM admin_tenant_flags"))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        }
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "traced_admin", AdminHttp.DB_PASSWORD)) {
            var rs = c.createStatement().executeQuery("SELECT count(email) FROM demo_leads");
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(2);
            assertThatThrownBy(() -> c.createStatement().executeQuery("SELECT ip FROM demo_leads"))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(() -> c.createStatement().executeUpdate("DELETE FROM admin_tenant_flags"))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        }
    }
}
