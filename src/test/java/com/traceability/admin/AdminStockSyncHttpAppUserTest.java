package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.admin.stock.StockSyncFacts;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A3b — the Health page and the founder alerts end to end: the whole app on app_user (RLS), the admin pool
 * as traced_admin, hatch #19 for the platform part, ADMIN_ALERTS_ENABLED=true for this class.
 *
 *   a0 GET /admin-api/health: four tiles (Shopify red — one tenant stalled > 5 min; Bosta red — a poll 45 min old),
 *      per-tenant rows with their own numbers (received / processed, oldest unprocessed, poll age, Bosta errors minus
 *      the known noise), the disconnected store still receiving webhooks (compliance topics and the grace minutes left
 *      out); an ignored tenant is listed under "ignored" and never read; a tenant whose read fails is "unavailable";
 *      one health_view audit row; platform keys only from the allowlist.
 *   a1 a run fires webhook_stall / disconnected_store_webhooks / bosta_poll_stale for the right tenants (+ the
 *      platform rule job_heartbeat_stale — no job server runs in tests) and e-mails every active admin once per alert:
 *      rule + merchant name + numbers, never a shop domain, payload or error text.
 *   a2 a second run sends nothing; with last_notified_at 2 h old → one "STILL FIRING" e-mail for that alert only.
 *   a3 the stall cleared → resolved + one "RESOLVED" e-mail; the next run sends nothing more.
 *   a4 a tenant whose read fails keeps its open alert (never resolved on missing data); flagged ignore_in_health → its
 *      alert resolved quietly (no e-mail).
 *   a5 kill switch: alerts off → run() does nothing (-1), no row written, no e-mail.
 *   a6 app_user can't read admin_alert_state (42501).
 *
 * Revert checks (2026-12-05): the ignore_in_health skip removed → a0 red; the re-notify interval check removed → a2 red;
 * the "unknown tenant → leave alone" guard removed → a4 red; the kill switch ignored → a5 red.
 */
/**
 * Super admin A3c — Shopify stock sync, read-only, end to end on app_user (RLS) with the admin pool as traced_admin.
 *
 *   s1 GET /admin-api/stock: one row per merchant — "sync" (sync on, 1 definite failure + 1 ambiguous + 1 queued per-unit
 *      claim + 1 ambiguous transfer push, a sweep with 2 confirmed differences) is red with those counts and the last
 *      error cut to 160 chars; "held" (store needs a reconnect) red with hold NEEDS_REAUTH; "inactive" (main warehouse
 *      linked to a deactivated Shopify location) red with LOCATION_INACTIVE + a location problem; "off" (no store) off;
 *      a legacy failure is never counted; one stock_sync_view audit row (counts only).
 *      Drift carries the sweep's completed time and stale (the sync tenant's 1 h old sweep: false; held's 2 days old: true).
 *   s2 GET /admin-api/stock/{tenant}: failing SKUs (per-unit claims + the transfer push's variants, ambiguous first),
 *      failing batch pushes, locations (main linked; a second location not linked is not a problem), drift rows from
 *      the latest completed sweep only (an older sweep and a later variant run are ignored) with Traced vs Shopify;
 *      audit row with the tenant id.
 *   s3 a merchant with no sweep → drift null, no drift rows ("drift not available").
 *   s4 an unknown tenant id → 404; not a uuid → 400.
 *   s5 nothing is written: every tenant-side table's row count is unchanged after the reads; the read makes no Shopify
 *      call (ShopifyGateway mock untouched).
 *
 * Revert checks (2026-12-05): ADJ_AMBIGUOUS without the failure_class branch → s1 red; NOT sia.legacy dropped → s1 red;
 * LATEST_SWEEP_SQL without status = 'completed' / kind = 'sweep' → s2 red; the held check dropped from level() → s1 red;
 * the stale comparison inverted (isAfter) → s1 red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminStockSyncHttpAppUserTest {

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
        r.add("traced.watchdog.enabled", () -> "false");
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

    @Autowired MockMvc mvc;
    @Autowired TenantSnapshots snapshots;

    JdbcTemplate pg;
    AdminHttp http;
    final Map<String, UUID> t = new HashMap<>();
    final Map<String, UUID> v = new HashMap<>();
    UUID mainSync;
    String adminEmail;
    String adminCookie;
    final String adminIp = "198.51.100.78";
    static final String LONG_ERROR = "Shopify answered 422: " + "x".repeat(400);

    @BeforeAll
    void setUp() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        adminEmail = "stock-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        List<SoftAuthenticator> keys = http.enroll(adminEmail, adminIp);
        adminCookie = http.signIn(adminEmail, keys.get(0), adminIp).cookie();

        for (String k : List.of("sync", "held", "inactive", "off", "nosweep")) {
            UUID id = UUID.randomUUID();
            t.put(k, id);
            pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Stock " + k);
        }
        UUID storeSync = store("sync", "connected", true);
        store("held", "needs_reauth", true);
        store("inactive", "connected", true);
        store("nosweep", "connected", true);
        mainSync = location("sync", "Main", true, "linked", "active");
        location("sync", "Shop floor", false, "unsynced", "active");
        location("held", "Main", true, "linked", "active");
        location("inactive", "Main", true, "linked", "inactive");
        location("nosweep", "Main", true, "linked", "active");

        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, 'p1', 'Linen shirt')",
                product, t.get("sync"), storeSync);
        for (String sku : List.of("SKU-A", "SKU-B", "SKU-C", "SKU-D")) {
            UUID id = UUID.randomUUID();
            v.put(sku, id);
            pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, sku, title) VALUES (?, ?, ?, ?, ?, ?)",
                    id, t.get("sync"), product, "gid://shopify/ProductVariant/" + sku, sku, sku + " / M");
        }
        adj("SKU-A", "failed", "rejected", LONG_ERROR, false, "now() - interval '3 hours'");
        adj("SKU-B", "failed", "ambiguous", "timeout", false, "now() - interval '2 hours'");
        adj("SKU-C", "queued", null, null, false, "now() - interval '10 minutes'");
        adj("SKU-D", "failed", "rejected", "old legacy failure", true, "now() - interval '90 days'");
        // An ambiguous transfer push of SKU-C (FKs off for this one fixture row: no transfer needed for a read test).
        pg.execute("""
                DO $$ BEGIN
                  SET LOCAL session_replication_role = replica;
                  INSERT INTO transfer_shopify_syncs (tenant_id, transfer_id, status, deltas, error, created_at)
                  VALUES ('%s', gen_random_uuid(), 'failed_ambiguous', '{"%s": -2}', 'connection reset',
                          now() - interval '1 hour');
                END $$""".formatted(t.get("sync"), v.get("SKU-C")));

        // Sweeps: an older completed one (must be ignored), the latest completed one, then a later variant run.
        UUID oldSweep = run("sync", "sweep", "completed", "now() - interval '2 days'", 4, 1, 0);
        diff("sync", oldSweep, "SKU-A", "confirmed", 10, 99, 99);
        UUID sweep = run("sync", "sweep", "completed", "now() - interval '1 hour'", 4, 3, 2);
        diff("sync", sweep, "SKU-A", "confirmed", 10, 7, -3);
        diff("sync", sweep, "SKU-B", "confirmed", 5, 6, 1);
        diff("sync", sweep, "SKU-C", "unconfirmed", 2, 2, 0);
        UUID variantRun = run("sync", "variant", "completed", "now() - interval '5 minutes'", 1, 1, 1);
        diff("sync", variantRun, "SKU-D", "confirmed", 1, 50, 49);
        UUID running = run("sync", "sweep", "running", "now() - interval '1 minute'", 0, 0, 0);
        run("held", "sweep", "completed", "now() - interval '2 days'", 3, 0, 0);   // a stale sweep (> 24 h)
        diff("sync", running, "SKU-D", "unconfirmed", 1, 70, 69);
        snapshots.run(true); // A3p: the list reads the background snapshot
    }

    UUID store(String tenant, String status, boolean syncOn) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain, status, shopify_inventory_sync_enabled, access_token_scopes) "
                + "VALUES (?, ?, ?, ?::store_status, ?, 'read_products,write_inventory')",
                id, t.get(tenant), tenant + "-" + id.toString().substring(0, 6) + ".myshopify.com", status, syncOn);
        return id;
    }

    UUID location(String tenant, String name, boolean main, String sync, String state) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment, shopify_sync_status, shopify_location_id, "
                + "shopify_location_state) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, t.get(tenant), name, main, sync, "linked".equals(sync) ? "7700" + (main ? "1" : "2") : null, state);
        return id;
    }

    void adj(String sku, String status, String failureClass, String error, boolean legacy, String createdAt) {
        pg.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, trigger_type, "
                + "trigger_id, status, failure_class, error, legacy, attempt_count, created_at) "
                + "VALUES (?, gen_random_uuid(), ?, ?, 1, 'receiving_session', ?, ?, ?, ?, ?, 1, " + createdAt + ")",
                t.get("sync"), v.get(sku), mainSync, "r:" + UUID.randomUUID(), status, failureClass, error, legacy);
    }

    UUID run(String tenant, String kind, String status, String startedAt, int checked, int diffs, int confirmed) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO main_reconcile_runs (id, tenant_id, kind, status, started_at, finished_at, variants_checked, "
                + "differences, confirmed) VALUES (?, ?, ?, ?, " + startedAt + ", "
                + ("completed".equals(status) ? startedAt : "NULL") + ", ?, ?, ?)",
                id, t.get(tenant), kind, status, checked, diffs, confirmed);
        return id;
    }

    void diff(String tenant, UUID runId, String sku, String status, int target, int onHand, int delta) {
        pg.update("INSERT INTO main_reconcile_diffs (tenant_id, run_id, variant_id, status, target, shopify_on_hand, "
                + "shopify_available, delta) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                t.get(tenant), runId, v.get(sku), status, target, onHand, onHand, delta);
    }

    JsonNode row(JsonNode list, String key) {
        for (JsonNode r : list.get("merchants")) if (r.get("tenantId").asText().equals(t.get(key).toString())) return r;
        return null;
    }

    List<String> audit() {
        return pg.queryForList("SELECT l.details::text FROM admin_audit_log l JOIN admin_users u ON u.id = l.admin_user_id "
                + "WHERE u.email = ? AND l.action = 'stock_sync_view' ORDER BY l.created_at", String.class, adminEmail);
    }

    static final List<String> TENANT_TABLES = List.of("shopify_inventory_adjustments", "transfer_shopify_syncs",
            "plan_hold_shopify_syncs", "stock_take_shopify_syncs", "main_reconcile_runs", "main_reconcile_diffs",
            "locations", "stores", "variants");

    Map<String, Long> counts() {
        Map<String, Long> m = new HashMap<>();
        for (String tb : TENANT_TABLES) m.put(tb, pg.queryForObject("SELECT count(*) FROM " + tb, Long.class));
        return m;
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void s1_list() throws Exception {
        AdminHttp.Res r = http.get("/admin-api/stock", adminCookie, adminIp);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode b = r.body();

        JsonNode sync = row(b, "sync");
        assertThat(sync.get("level").asText()).isEqualTo("red");
        assertThat(sync.get("syncEnabled").asBoolean()).isTrue();
        assertThat(sync.get("failing").asInt()).isEqualTo(3);     // A definite, B ambiguous, the transfer push
        assertThat(sync.get("ambiguous").asInt()).isEqualTo(2);   // B + the transfer push
        assertThat(sync.get("waiting").asInt()).isEqualTo(1);
        assertThat(sync.get("hold").isNull()).isTrue();
        assertThat(sync.get("mainLinked").asBoolean()).isTrue();
        assertThat(sync.get("locationProblems").asInt()).isZero();
        assertThat(sync.get("lastError").get("source").asText()).isEqualTo("transfer");
        assertThat(sync.get("drift").get("confirmed").asInt()).isEqualTo(2);
        assertThat(sync.get("drift").get("variantsChecked").asInt()).isEqualTo(4);
        assertThat(sync.get("drift").get("stale").asBoolean()).isFalse();
        assertThat(java.time.Instant.parse(sync.get("drift").get("at").asText()))
                .isBetween(java.time.Instant.now().minusSeconds(3700), java.time.Instant.now().minusSeconds(3500));

        JsonNode held = row(b, "held");
        assertThat(held.get("level").asText()).isEqualTo("red");
        assertThat(held.get("hold").asText()).isEqualTo("NEEDS_REAUTH");
        assertThat(held.get("drift").get("stale").asBoolean()).isTrue();

        JsonNode inactive = row(b, "inactive");
        assertThat(inactive.get("level").asText()).isEqualTo("red");
        assertThat(inactive.get("hold").asText()).isEqualTo("LOCATION_INACTIVE");
        assertThat(inactive.get("locationProblems").asInt()).isEqualTo(1);

        JsonNode off = row(b, "off");
        assertThat(off.get("level").asText()).isEqualTo("off");
        assertThat(off.get("syncEnabled").asBoolean()).isFalse();

        assertThat(r.raw()).doesNotContain("old legacy failure");
        List<String> a = audit();
        assertThat(a).hasSize(1);
        assertThat(a.get(0)).contains("\"view\": \"list\"").doesNotContain("SKU");
    }

    @Test
    void s2_detail() throws Exception {
        AdminHttp.Res r = http.get("/admin-api/stock/" + t.get("sync"), adminCookie, adminIp);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode b = r.body();
        assertThat(b.get("name").asText()).isEqualTo("Stock sync");

        JsonNode skus = b.get("failingSkus");
        List<String> order = new ArrayList<>();
        skus.forEach(s -> order.add(s.get("sku").asText()));
        assertThat(order).containsExactly("SKU-B", "SKU-C", "SKU-A");   // ambiguous first, legacy SKU-D absent
        JsonNode a = skus.get(2);
        assertThat(a.get("lastError").asText()).hasSize(StockSyncFacts.ERROR_CHARS).endsWith("…");
        assertThat(a.get("product").asText()).isEqualTo("Linen shirt");
        assertThat(skus.get(1).get("sources").toString()).contains("transfer");

        assertThat(b.get("failingBatches")).hasSize(1);
        assertThat(b.get("failingBatches").get(0).get("status").asText()).isEqualTo("failed_ambiguous");

        JsonNode locs = b.get("locations");
        assertThat(locs).hasSize(2);
        assertThat(locs.get(0).get("isMain").asBoolean()).isTrue();
        assertThat(locs.get(0).get("linked").asBoolean()).isTrue();
        assertThat(locs.get(1).get("problem").isNull()).isTrue();

        JsonNode drift = b.get("driftRows");
        List<String> dskus = new ArrayList<>();
        drift.forEach(d -> dskus.add(d.get("sku").asText()));
        assertThat(dskus).containsExactly("SKU-A", "SKU-B");   // latest completed sweep only; SKU-C has no delta
        assertThat(drift.get(0).get("traced").asInt()).isEqualTo(10);
        assertThat(drift.get(0).get("shopifyOnHand").asInt()).isEqualTo(7);
        assertThat(drift.get(0).get("delta").asInt()).isEqualTo(-3);

        assertThat(audit()).last().asString().contains("\"view\": \"merchant\"").contains(t.get("sync").toString());
    }

    @Test
    void s3_noSweep_driftNotAvailable() throws Exception {
        JsonNode b = http.get("/admin-api/stock/" + t.get("nosweep"), adminCookie, adminIp).body();
        assertThat(b.get("summary").get("drift").isNull()).isTrue();
        assertThat(b.get("driftRows")).isEmpty();
        assertThat(b.get("level").asText()).isEqualTo("green");
    }

    @Test
    void s4_unknownOrBadTenant() throws Exception {
        assertThat(http.get("/admin-api/stock/" + UUID.randomUUID(), adminCookie, adminIp).status()).isEqualTo(404);
        assertThat(http.get("/admin-api/stock/not-a-uuid", adminCookie, adminIp).status()).isEqualTo(400);
    }

    @Test
    void s5_readOnly_noShopifyCall() throws Exception {
        Map<String, Long> before = counts();
        http.get("/admin-api/stock", adminCookie, adminIp);
        for (String k : t.keySet()) http.get("/admin-api/stock/" + t.get(k), adminCookie, adminIp);
        assertThat(counts()).isEqualTo(before);
        Mockito.verifyNoInteractions(shopifyGateway, tokenProvider);
    }
}
