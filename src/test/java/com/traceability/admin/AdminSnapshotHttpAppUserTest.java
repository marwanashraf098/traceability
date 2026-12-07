package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.admin.merchants.MerchantFacts;
import com.traceability.admin.platform.AdminTimings;
import com.traceability.admin.platform.FounderAlerts;
import com.traceability.admin.platform.TenantHealthFacts;
import com.traceability.admin.snapshot.SnapshotTiers.Tier;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.admin.stock.StockSyncFacts;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Super admin A3p — the background snapshot, end to end on app_user + RLS (admin pool as traced_admin).
 * <ul>
 *   <li>g1 admin_tenant_snapshot: RLS + FORCE, traced_admin SELECT / INSERT / UPDATE / DELETE only, app_user /
 *       PUBLIC nothing (42501).</li>
 *   <li>e1 equivalence: every tenant's stored sections equal what the A3 live readers return now (owner contact and
 *       shop domains stripped); a flagged tenant: the core only, no health when ignored, no stock.</li>
 *   <li>k1 tiers: busy → active, old orders → dormant, empty → quiet, flagged → quiet; a non-forced run right after
 *       recomputes only the active tenant.</li>
 *   <li>f1 one tenant's read failing: its row carries "health:IllegalStateException", every other tenant is computed,
 *       the run finishes.</li>
 *   <li>o1 no overlapping runs: a second run while one is going is skipped.</li>
 *   <li>p1 PII guard: every stored key path is in the allowlist; no owner e-mail, phone or shop domain stored.</li>
 *   <li>a1 alerts: a tenant whose row is older than 10 min is unknown (its alert kept, never resolved), and the
 *       snapshot_stale platform alert fires; fresh rows again → snapshot_stale resolves.</li>
 *   <li>r1 refresh: one merchant inline (200, audited with the tenant id), every merchant queued (202) then 429
 *       within 2 min; writes need the CSRF header; audit rows carry no PII.</li>
 *   <li>h1 hatch #19 cached 30 s for the page; the page reads no tenant facts.</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminSnapshotHttpAppUserTest {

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
        r.add("traced.admin.alerts.enabled", () -> "true");
        r.add("traced.admin.snapshot.startup-grace-seconds", () -> "0");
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
    @SpyBean TenantHealthFacts healthFacts;
    @SpyBean MerchantFacts merchantFacts;
    @Autowired StockSyncFacts stockFacts;
    @Autowired TenantSnapshots snapshots;
    @Autowired FounderAlerts alerts;
    @Autowired MockMvc mvc;

    static final String OWNER_EMAIL = "snap.owner@example.com";
    static final String OWNER_PHONE = "01012345678";

    JdbcTemplate pg;
    AdminHttp http;
    final Map<String, UUID> t = new HashMap<>();
    String adminEmail;
    String adminCookie;
    final String adminIp = "198.51.100.91";

    @BeforeAll
    void setUp() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        adminEmail = "snap-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        var keys = http.enroll(adminEmail, adminIp);
        adminCookie = http.signIn(adminEmail, keys.get(0), adminIp).cookie();

        for (String k : List.of("busy", "dormant", "empty", "flagged", "broken")) {
            UUID id = UUID.randomUUID();
            t.put(k, id);
            pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Snap " + k);
            pg.update("INSERT INTO users (tenant_id, name, email, phone, role) VALUES (?, 'Owner Person', ?, ?, 'owner')",
                    id, k + "." + OWNER_EMAIL, OWNER_PHONE);
        }
        UUID busyStore = store("busy"), dormantStore = store("dormant");
        store("flagged");
        store("broken");
        order("busy", busyStore, "now() - interval '1 day'");
        order("dormant", dormantStore, "now() - interval '60 days'");
        hook("busy", "now() - interval '10 minutes'", "now() - interval '10 minutes'");
        hook("busy", "now() - interval '9 minutes'", null); // unprocessed → live integration
        pg.update("INSERT INTO courier_accounts (tenant_id, provider, status, api_key_encrypted) VALUES (?, 'bosta', 'active', 'v2:k')",
                t.get("busy"));
        pg.update("INSERT INTO admin_tenant_flags (tenant_id, is_test, ignore_in_health, updated_by) "
                + "VALUES (?, true, true, (SELECT id FROM admin_users WHERE email = ?))", t.get("flagged"), adminEmail);
    }

    @BeforeEach
    void brokenTenant() {
        Mockito.doThrow(new IllegalStateException("simulated read failure")).when(healthFacts).read(eq(t.get("broken")));
    }

    UUID store(String key) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain, status) VALUES (?, ?, ?, 'connected')",
                id, t.get(key), key + "-snapshop.myshopify.com");
        return id;
    }

    void order(String key, UUID store, String placedAt) {
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, placed_at, status) "
                + "VALUES (gen_random_uuid(), ?, ?, ?, '#1', " + placedAt + ", 'confirmed')",
                t.get(key), store, "gid://shopify/Order/" + UUID.randomUUID());
    }

    void hook(String key, String receivedAt, String processedAt) {
        pg.update("INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, processed_at) "
                + "VALUES (?, 'orders/create', ?, ?, '{}', " + receivedAt + ", " + (processedAt == null ? "NULL" : processedAt) + ")",
                t.get(key), key + "-snapshop.myshopify.com", UUID.randomUUID().toString());
    }

    List<String> audit(String action) {
        return pg.queryForList("SELECT l.details::text FROM admin_audit_log l JOIN admin_users u ON u.id = l.admin_user_id "
                + "WHERE u.email = ? AND l.action = ? ORDER BY l.created_at, l.id", String.class, adminEmail, action);
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void g1_rlsForcedAndAdminOnly() throws Exception {
        assertThat(pg.queryForObject("SELECT relrowsecurity AND relforcerowsecurity FROM pg_class "
                + "WHERE oid = 'public.admin_tenant_snapshot'::regclass", Boolean.class)).isTrue();
        List<String> grants = pg.queryForList("SELECT grantee || ':' || privilege_type FROM information_schema.role_table_grants "
                + "WHERE table_name = 'admin_tenant_snapshot' AND grantee <> 'postgres' ORDER BY 1", String.class);
        assertThat(grants).containsExactly("traced_admin:DELETE", "traced_admin:INSERT", "traced_admin:SELECT",
                "traced_admin:UPDATE");
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "testpw")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> c.createStatement().executeQuery("SELECT count(*) FROM admin_tenant_snapshot"))
                    .isInstanceOf(java.sql.SQLException.class)
                    .extracting(e -> ((java.sql.SQLException) e).getSQLState()).isEqualTo("42501");
        }
    }

    @Test
    void e1_equivalence_withTheLiveReaders() {
        TenantSnapshots.RunResult r = snapshots.run(true);
        assertThat(r.ran()).isTrue();
        Map<UUID, TenantSnapshots.Row> rows = snapshots.all();
        for (String k : List.of("busy", "dormant", "empty")) {
            UUID id = t.get(k);
            TenantSnapshots.Row row = rows.get(id);
            assertThat(row.error()).as(k).isNull();
            assertThat(row.merchants()).as(k).isEqualTo(
                    TenantSnapshots.strip(TenantContext.runAs(id, () -> merchantFacts.read(id))));
            assertThat(row.health()).as(k).isEqualTo(
                    TenantSnapshots.strip(TenantContext.runAs(id, () -> healthFacts.read(id))));
            assertThat(row.stock()).as(k).isEqualTo(TenantContext.runAs(id, () -> stockFacts.summary(id)));
        }
        // Spot-check real numbers so "equal" isn't "both empty".
        TenantSnapshots.Row busy = rows.get(t.get("busy"));
        assertThat(busy.merchants().couriers()).containsExactly("bosta");
        assertThat(busy.merchants().lastOrderAt()).isNotNull();
        assertThat(busy.health().received1h()).isEqualTo(2);
        assertThat(busy.health().oldestUnprocessedAt()).isNotNull();
        assertThat(busy.stock().storeConnected()).isTrue();

        UUID f = t.get("flagged");
        TenantSnapshots.Row flagged = rows.get(f);
        assertThat(flagged.merchants()).isEqualTo(
                TenantSnapshots.strip(TenantContext.runAs(f, () -> merchantFacts.readCore(f))));
        assertThat(flagged.merchants().orders30()).isNull();
        assertThat(flagged.health()).isNull();   // ignored in health: never read
        assertThat(flagged.stock()).isNull();    // cheap facts only
        Mockito.verify(healthFacts, Mockito.never()).read(eq(f));
    }

    @Test
    void f1_failingTenant_runCarriesOn() {
        TenantSnapshots.RunResult r = snapshots.run(true);
        assertThat(r.ran()).isTrue();
        assertThat(r.computed()).isEqualTo(r.tenants());
        assertThat(r.failed()).isEqualTo(1);
        TenantSnapshots.Row broken = snapshots.one(t.get("broken"));
        assertThat(broken.error()).isEqualTo("health:IllegalStateException");
        assertThat(broken.health()).isNull();
        assertThat(broken.merchants()).isNotNull();
        assertThat(broken.stock()).isNotNull();
        assertThat(snapshots.one(t.get("busy")).error()).isNull();
    }

    @Test
    void k1_tiers_andCadence() {
        snapshots.run(true);
        Map<UUID, TenantSnapshots.Row> before = snapshots.all();
        assertThat(before.get(t.get("busy")).tier()).isEqualTo(Tier.ACTIVE);
        assertThat(before.get(t.get("dormant")).tier()).isEqualTo(Tier.DORMANT);
        assertThat(before.get(t.get("empty")).tier()).isEqualTo(Tier.QUIET);
        assertThat(before.get(t.get("flagged")).tier()).isEqualTo(Tier.QUIET);

        TenantSnapshots.RunResult r = snapshots.run(false);
        Map<UUID, TenantSnapshots.Row> after = snapshots.all();
        assertThat(after.get(t.get("busy")).computedAt()).isAfter(before.get(t.get("busy")).computedAt());
        for (String k : List.of("dormant", "empty", "flagged")) {
            assertThat(after.get(t.get(k)).computedAt()).as(k).isEqualTo(before.get(t.get(k)).computedAt());
        }
        assertThat(r.skipped()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void o1_noOverlappingRuns() throws Exception {
        CountDownLatch inside = new CountDownLatch(1), release = new CountDownLatch(1);
        UUID busy = t.get("busy");
        Mockito.doAnswer(inv -> {
            inside.countDown();
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(merchantFacts).read(eq(busy));
        try {
            CompletableFuture<TenantSnapshots.RunResult> first = CompletableFuture.supplyAsync(() -> snapshots.run(true));
            assertThat(inside.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(snapshots.running()).isTrue();
            TenantSnapshots.RunResult second = snapshots.run(true);
            assertThat(second.ran()).isFalse();
            release.countDown();
            assertThat(first.get(60, TimeUnit.SECONDS).ran()).isTrue();
        } finally {
            release.countDown();
            Mockito.reset(merchantFacts);
        }
        assertThat(snapshots.running()).isFalse();
    }

    /** Every stored key path; object keys under adjustments / batches are data (bucket names), shown as "*". */
    static void paths(JsonNode n, String prefix, Set<String> out) {
        if (n.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            while (it.hasNext()) {
                var e = it.next();
                boolean dyn = prefix.endsWith("stock.adjustments") || prefix.endsWith("stock.batches")
                        || prefix.matches(".*stock\\.batches\\.\\*$");
                String key = dyn ? "*" : e.getKey();
                paths(e.getValue(), prefix.isEmpty() ? key : prefix + "." + key, out);
            }
        } else if (n.isArray()) {
            if (n.isEmpty()) out.add(prefix + "[]");
            for (JsonNode x : n) paths(x, prefix + "[]", out);
        } else {
            out.add(prefix);
        }
    }

    /** A3p's keys + (A5a) the billing sections' keys ({@link BillingSnapshotPaths#ALLOWED}). */
    static final Set<String> ALLOWED = java.util.stream.Stream.concat(BillingSnapshotPaths.ALLOWED.stream(), Set.of(
            "v", "reason",
            "merchants.demo", "merchants.simulated", "merchants.genericCourier", "merchants.couriers[]",
            "merchants.stores[]", "merchants.stores[].id", "merchants.stores[].status", "merchants.stores[].disconnectedAt",
            "merchants.stores[].reconnectedAt", "merchants.stores[].disconnectReason", "merchants.pieces",
            "merchants.lastActivityAt", "merchants.lastPackingAt", "merchants.lastOrderAt",
            "merchants.orders30.lines", "merchants.orders30.trackedLines", "merchants.orders30.shipped",
            "merchants.orders30.packed", "merchants.openPortalRequests", "merchants.ownerUserId",
            "health.received15m", "health.processed15m", "health.received1h", "health.processed1h", "health.failed1h",
            "health.oldestUnprocessedAt", "health.bostaAccount", "health.bostaKeyRejected", "health.bostaPollNeeded",
            "health.bostaLastPolledAt", "health.bostaErrors1h", "health.disconnectedStores[]",
            "health.disconnectedStores[].storeId", "health.disconnectedStores[].disconnectedAt",
            "health.disconnectedStores[].webhooksLastHour",
            "stock.storeConnected", "stock.storeStatus", "stock.syncEnabled", "stock.hold", "stock.setup",
            "stock.adjustments.*.count", "stock.adjustments.*.oldestAt",
            "stock.batches.*.*.count", "stock.batches.*.*.oldestAt",
            "stock.lastError.source", "stock.lastError.at", "stock.lastError.errorClass", "stock.lastError.message",
            "stock.mainLinked", "stock.locationProblems",
            "stock.drift.at", "stock.drift.mode", "stock.drift.variantsChecked", "stock.drift.differences",
            "stock.drift.confirmed", "stock.drift.stale").stream())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    @Test
    void p1_storedKeysWithinAllowlist_noPii() throws Exception {
        snapshots.run(true);
        ObjectMapper m = new ObjectMapper();
        Set<String> seen = new TreeSet<>();
        for (String text : pg.queryForList("SELECT metrics::text FROM admin_tenant_snapshot", String.class)) {
            paths(m.readTree(text), "", seen);
            assertThat(text).doesNotContainIgnoringCase(OWNER_EMAIL).doesNotContain(OWNER_PHONE)
                    .doesNotContain("myshopify.com").doesNotContain("Owner Person").doesNotContain("Snap ");
        }
        assertThat(seen).isSubsetOf(ALLOWED);
        assertThat(seen).contains("merchants.ownerUserId", "merchants.stores[].id", "health.received1h", "stock.mainLinked");
        assertThat(pg.queryForList("SELECT error FROM admin_tenant_snapshot WHERE error IS NOT NULL", String.class))
                .allMatch(e -> e.matches("^[a-z]+:[A-Za-z]+(, [a-z]+:[A-Za-z]+)*$"));
    }

    @Test
    void q1_alerts_staleRowUnknown_andSnapshotStaleFires() {
        snapshots.run(true);
        UUID busy = t.get("busy");
        // busy's open webhook is stalled > 5 min → webhook_stall fires from a fresh row.
        alerts.run();
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_alert_state WHERE rule_key = 'webhook_stall' "
                + "AND tenant_id = ? AND resolved_at IS NULL", Integer.class, busy)).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_alert_state WHERE rule_key = 'snapshot_stale' "
                + "AND resolved_at IS NULL", Integer.class)).isZero();

        // The stall clears and the snapshot records it ("no stall") — but before the alert job sees it, busy's row
        // turns 11 min old. Using that old row would RESOLVE the alert; busy must be unknown instead → alert KEPT, and
        // the snapshot is stale → snapshot_stale fires instead of quietly using old numbers.
        pg.update("UPDATE shopify_webhook_events SET processed_at = now() WHERE tenant_id = ?", busy);
        snapshots.run(true);
        assertThat(snapshots.one(busy).health().oldestUnprocessedAt()).isNull();
        pg.update("UPDATE admin_tenant_snapshot SET computed_at = now() - interval '11 minutes' WHERE tenant_id = ?", busy);
        alerts.run();
        assertThat(pg.queryForObject("SELECT resolved_at IS NULL FROM admin_alert_state WHERE rule_key = 'webhook_stall' "
                + "AND tenant_id = ?", Boolean.class, busy)).isTrue();
        Map<String, Object> stale = pg.queryForMap("SELECT tenant_id, details::text AS d FROM admin_alert_state "
                + "WHERE rule_key = 'snapshot_stale' AND resolved_at IS NULL");
        assertThat(stale.get("tenant_id")).isNull();
        assertThat((String) stale.get("d")).contains("\"merchants_overdue\": 1");

        // A fresh run: the stall resolves from the fresh row, and snapshot_stale resolves.
        snapshots.run(true);
        alerts.run();
        assertThat(pg.queryForObject("SELECT resolved_at IS NOT NULL FROM admin_alert_state WHERE rule_key = 'webhook_stall' "
                + "AND tenant_id = ?", Boolean.class, busy)).isTrue();
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_alert_state WHERE rule_key = 'snapshot_stale' "
                + "AND resolved_at IS NULL", Integer.class)).isZero();
        hook("busy", "now() - interval '9 minutes'", null); // restore the fixture for later tests
    }

    @Test
    void r1_refresh_inlineOne_queuedAll_rateLimited_audited() throws Exception {
        UUID busy = t.get("busy");
        pg.update("UPDATE admin_tenant_snapshot SET computed_at = now() - interval '3 hours' WHERE tenant_id = ?", busy);
        AdminHttp.Res one = http.post("/admin-api/snapshot/" + busy + "/refresh", Map.of(), adminCookie, adminIp);
        assertThat(one.status()).as(one.raw()).isEqualTo(200);
        assertThat(one.body().get("tier").asText()).isEqualTo("active");
        assertThat(pg.queryForObject("SELECT computed_at > now() - interval '1 minute' FROM admin_tenant_snapshot "
                + "WHERE tenant_id = ?", Boolean.class, busy)).isTrue();
        assertThat(http.post("/admin-api/snapshot/" + UUID.randomUUID() + "/refresh", Map.of(), adminCookie, adminIp)
                .status()).isEqualTo(404);

        AdminHttp.Res status = http.get("/admin-api/snapshot/" + busy, adminCookie, adminIp);
        assertThat(status.body().get("minutesAgo").asLong()).isZero();

        int enqueued = enqueues();
        AdminHttp.Res all = http.post("/admin-api/snapshot/refresh", Map.of(), adminCookie, adminIp);
        assertThat(all.status()).as(all.raw()).isEqualTo(202);
        assertThat(enqueues()).isEqualTo(enqueued + 1);
        AdminHttp.Res again = http.post("/admin-api/snapshot/refresh", Map.of(), adminCookie, adminIp);
        assertThat(again.status()).isEqualTo(429);
        assertThat(again.body().get("code").asText()).isEqualTo("REFRESH_RATE_LIMITED");
        assertThat(enqueues()).isEqualTo(enqueued + 1);

        List<String> a = audit("snapshot_refresh");
        assertThat(a).hasSize(2);
        assertThat(a.get(0)).contains("\"scope\": \"tenant\"").contains(busy.toString());
        assertThat(a.get(1)).contains("\"scope\": \"all\"");
        for (String d : a) assertThat(d).doesNotContain("@").doesNotContain("Snap ").doesNotContain("myshopify");
    }

    int enqueues() {
        return (int) Mockito.mockingDetails(jobScheduler).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("enqueue")).count();
    }

    @Test
    void h1_healthPage_hatchCached30s_noTenantReads() throws Exception {
        snapshots.run(true);
        Mockito.clearInvocations(healthFacts, merchantFacts);
        AdminTimings.drain();
        assertThat(http.get("/admin-api/health", adminCookie, adminIp).status()).isEqualTo(200);
        Map<String, Long> first = AdminTimings.drain();
        assertThat(http.get("/admin-api/health", adminCookie, adminIp).status()).isEqualTo(200);
        Map<String, Long> second = AdminTimings.drain();
        assertThat(first).containsKey("health.snapshot");
        assertThat(second).containsKey("health.snapshot");
        // The hatch is read on the first load only (unless a run of the alert job re-primed it in between).
        assertThat(second).doesNotContainKey("health.platform_hatch");
        assertThat(http.get("/admin-api/merchants", adminCookie, adminIp).status()).isEqualTo(200);
        assertThat(http.get("/admin-api/stock", adminCookie, adminIp).status()).isEqualTo(200);
        Mockito.verifyNoInteractions(healthFacts, merchantFacts);
    }

    @Test
    void m1_pages_showComputing_forATenantWithNoRowYet() throws Exception {
        UUID fresh = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'Snap brand new')", fresh);
        try {
            JsonNode merchants = http.get("/admin-api/merchants", adminCookie, adminIp).body();
            JsonNode health = http.get("/admin-api/health", adminCookie, adminIp).body();
            JsonNode stock = http.get("/admin-api/stock", adminCookie, adminIp).body();
            assertThat(find(merchants.get("rows"), fresh).get("computing").asBoolean()).isTrue();
            assertThat(find(health.get("tenants"), fresh).get("computing").asBoolean()).isTrue();
            assertThat(find(stock.get("merchants"), fresh).get("computing").asBoolean()).isTrue();
            assertThat(merchants.has("asOf")).isTrue();
        } finally {
            pg.update("DELETE FROM tenants WHERE id = ?", fresh);
        }
    }

    static JsonNode find(JsonNode rows, UUID id) {
        List<JsonNode> hit = new ArrayList<>();
        for (JsonNode r : rows) if (r.get("tenantId").asText().equals(id.toString())) hit.add(r);
        assertThat(hit).hasSize(1);
        return hit.get(0);
    }
}
