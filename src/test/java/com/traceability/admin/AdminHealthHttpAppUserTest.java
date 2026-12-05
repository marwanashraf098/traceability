package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.admin.platform.FounderAlerts;
import com.traceability.admin.platform.PlatformHealthService;
import com.traceability.admin.platform.TenantHealthFacts;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.mockito.ArgumentCaptor;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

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
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminHealthHttpAppUserTest {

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
    @SpyBean TenantHealthFacts facts;

    @Autowired MockMvc mvc;
    @Autowired FounderAlerts alerts;
    @Autowired PlatformHealthService health;
    @Autowired AdminDb adminDb;
    @Autowired AdminMailer mailer;

    JdbcTemplate pg;
    AdminHttp http;
    final Map<String, UUID> t = new HashMap<>();
    String adminEmail;
    String adminCookie;
    String adminIp = "198.51.100.77";

    @BeforeAll
    void setUp() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        adminEmail = "health-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        List<SoftAuthenticator> keys = http.enroll(adminEmail, adminIp);
        adminCookie = http.signIn(adminEmail, keys.get(0), adminIp).cookie();

        for (String k : List.of("stall", "disc", "bosta", "ignored", "broken", "calm")) {
            UUID id = UUID.randomUUID();
            t.put(k, id);
            pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Health " + k);
        }
        // stall: one webhook unprocessed for 10 minutes, two processed.
        hook("stall", "orders/create", "stall.myshopify.com", "now() - interval '10 minutes'", null);
        hook("stall", "orders/updated", "stall.myshopify.com", "now() - interval '3 minutes'", "now() - interval '3 minutes'");
        hook("stall", "orders/updated", "stall.myshopify.com", "now() - interval '40 minutes'", "now() - interval '40 minutes'");
        // disc: store disconnected 2 h ago, still sent 2 order webhooks (+ compliance topics that don't count).
        pg.update("INSERT INTO stores (tenant_id, shop_domain, status, disconnect_reason, disconnected_at) "
                + "VALUES (?, 'disc-shop.myshopify.com', 'disconnected', 'user_pause', now() - interval '2 hours')", t.get("disc"));
        hook("disc", "orders/create", "disc-shop.myshopify.com", "now() - interval '20 minutes'", "now() - interval '20 minutes'");
        hook("disc", "products/update", "disc-shop.myshopify.com", "now() - interval '10 minutes'", "now() - interval '10 minutes'");
        hook("disc", "app/uninstalled", "disc-shop.myshopify.com", "now() - interval '10 minutes'", "now() - interval '10 minutes'");
        hook("disc", "shop/redact", "disc-shop.myshopify.com", "now() - interval '5 minutes'", "now() - interval '5 minutes'");
        // bosta: active account, an open shipment last polled 45 min ago, one real error + one noise error.
        pg.update("INSERT INTO courier_accounts (tenant_id, provider, status, api_key_encrypted) VALUES (?, 'bosta', 'active', 'v2:k')",
                t.get("bosta"));
        UUID order = UUID.randomUUID(), store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain, status) VALUES (?, ?, 'bosta-shop.myshopify.com', 'connected')",
                store, t.get("bosta"));
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, placed_at, status) "
                + "VALUES (?, ?, ?, 'h-1', '#1', now(), 'confirmed')", order, t.get("bosta"), store);
        pg.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state, last_polled_at) "
                + "VALUES (?, ?, 'bosta', '445777001', 'forward', 'with_courier', now() - interval '45 minutes')", t.get("bosta"), order);
        pg.update("INSERT INTO webhook_events (source, tenant_id, topic, external_event_id, payload, status, error) VALUES "
                + "('bosta', ?, 'state', 'e1', '{}', 'failed', 'Bosta answered 500'), "
                + "('bosta_poll', ?, 'state', 'e2', '{}', 'failed', 'HTTP 429 Too Many Requests')", t.get("bosta"), t.get("bosta"));
        // ignored: stalled too, but flagged ignore_in_health.
        hook("ignored", "orders/create", "ign.myshopify.com", "now() - interval '30 minutes'", null);
        pg.update("INSERT INTO admin_tenant_flags (tenant_id, ignore_in_health, updated_by) "
                + "VALUES (?, true, (SELECT id FROM admin_users WHERE email = ?))", t.get("ignored"), adminEmail);
    }

    @BeforeEach
    void brokenTenant() {
        // @SpyBean stubs are reset after every test: the "broken" tenant's read fails in each of them.
        Mockito.doThrow(new IllegalStateException("simulated read failure")).when(facts).read(eq(t.get("broken")));
    }

    void hook(String tenant, String topic, String shop, String receivedAt, String processedAt) {
        pg.update("INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, processed_at) "
                + "VALUES (?, ?, ?, ?, '{\"note\":\"customer secret\"}', " + receivedAt + ", " + (processedAt == null ? "NULL" : processedAt) + ")",
                t.get(tenant), topic, shop, UUID.randomUUID().toString());
    }

    JsonNode row(JsonNode page, String key) {
        for (JsonNode r : page.get("tenants")) if (r.get("tenantId").asText().equals(t.get(key).toString())) return r;
        return null;
    }

    record Sent(String to, String subject, String body) {}

    List<Sent> mailsSince(int before) {
        ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class), subj = ArgumentCaptor.forClass(String.class),
                body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(emailGateway, Mockito.atLeast(0)).send(to.capture(), subj.capture(), body.capture());
        List<Sent> all = new ArrayList<>();
        for (int i = 0; i < to.getAllValues().size(); i++) all.add(new Sent(to.getAllValues().get(i), subj.getAllValues().get(i), body.getAllValues().get(i)));
        return all.subList(before, all.size()).stream().filter(s -> s.subject().startsWith("[Traced alert]")).toList();
    }

    int mailCount() {
        return Mockito.mockingDetails(emailGateway).getInvocations().size();
    }

    List<Sent> runAndCollect() throws Exception {
        int before = mailCount();
        int queued = alerts.run();
        long deadline = System.currentTimeMillis() + 5000;
        // AdminMailer sends on its own thread: wait for the queued alert mails (one per admin per alert).
        int admins = pg.queryForObject("SELECT count(*) FROM admin_users WHERE disabled_at IS NULL", Integer.class);
        while (mailsSince(before).size() < queued * admins && System.currentTimeMillis() < deadline) Thread.onSpinWait();
        return mailsSince(before);
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void a0_healthPage() throws Exception {
        AdminHttp.Res r = http.get("/admin-api/health", adminCookie, adminIp);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode b = r.body();
        Map<String, String> tiles = new HashMap<>();
        for (JsonNode tile : b.get("tiles")) tiles.put(tile.get("key").asText(), tile.get("level").asText());
        assertThat(tiles).containsEntry("shopify", "red").containsEntry("bosta", "red").containsKeys("jobs", "database");

        JsonNode stall = row(b, "stall");
        assertThat(stall.get("shopify").get("received1h").asInt()).isEqualTo(3);
        assertThat(stall.get("shopify").get("processed1h").asInt()).isEqualTo(2);
        assertThat(stall.get("shopify").get("received15m").asInt()).isEqualTo(2);
        assertThat(stall.get("shopify").get("oldestUnprocessedMinutes").asInt()).isBetween(9, 11);
        assertThat(stall.get("level").asText()).isEqualTo("red");

        JsonNode disc = row(b, "disc").get("disconnectedStores").get(0);
        assertThat(disc.get("webhooksLastHour").asInt()).isEqualTo(2);

        JsonNode bosta = row(b, "bosta").get("bosta");
        assertThat(bosta.get("pollNeeded").asBoolean()).isTrue();
        assertThat(bosta.get("minutesSincePoll").asInt()).isBetween(44, 46);
        assertThat(bosta.get("errors1h").asInt()).isEqualTo(1);

        assertThat(row(b, "ignored")).isNull();
        assertThat(b.get("ignored").toString()).contains(t.get("ignored").toString());
        Mockito.verify(facts, Mockito.never()).read(eq(t.get("ignored")));
        assertThat(row(b, "broken").get("unavailable").asBoolean()).isTrue();
        assertThat(row(b, "calm").get("level").asText()).isEqualTo("green");

        List<String> keys = new ArrayList<>();
        b.get("platform").fieldNames().forEachRemaining(keys::add);
        assertThat(List.of("db_size_bytes", "max_connections", "connections_by_state", "longest_active_query_seconds",
                "oldest_idle_in_transaction_seconds", "statements", "jobrunr")).containsAll(keys);
        assertThat(r.raw()).doesNotContain("customer secret").doesNotContain("Bosta answered 500");

        List<String> audit = pg.queryForList("SELECT l.details::text FROM admin_audit_log l JOIN admin_users u "
                + "ON u.id = l.admin_user_id WHERE u.email = ? AND l.action = 'health_view'", String.class, adminEmail);
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0)).contains("\"unavailable\": 1").contains("\"ignored\": 1");
    }

    @Test
    void a1_firstRunFires() throws Exception {
        List<Sent> sent = runAndCollect();
        List<Map<String, Object>> rows = pg.queryForList("SELECT rule_key, tenant_id FROM admin_alert_state WHERE resolved_at IS NULL");
        List<String> keys = rows.stream().map(m -> m.get("rule_key") + ":" + m.get("tenant_id")).toList();
        assertThat(keys).contains("webhook_stall:" + t.get("stall"), "disconnected_store_webhooks:" + t.get("disc"),
                "bosta_poll_stale:" + t.get("bosta"), "job_heartbeat_stale:null");
        assertThat(keys).noneMatch(k -> k.contains(t.get("ignored").toString()) || k.contains(t.get("calm").toString()));
        assertThat(sent).anySatisfy(s -> {
            assertThat(s.to()).isEqualTo(adminEmail);
            assertThat(s.subject()).isEqualTo("[Traced alert] FIRING — Shopify webhooks stalled — Health stall");
            assertThat(s.body()).contains("oldest unprocessed minutes");
        });
        for (Sent s : sent) {
            assertThat(s.body()).doesNotContain("myshopify.com").doesNotContain("customer secret")
                    .doesNotContain("Bosta answered 500");
        }
        assertThat(sent.stream().filter(s -> s.subject().contains("FIRING")).count()).isEqualTo(rows.size());
    }

    @Test
    void a2_quietWhileFiring_thenRenotifyAfterTwoHours() throws Exception {
        assertThat(runAndCollect()).isEmpty();
        pg.update("UPDATE admin_alert_state SET last_notified_at = now() - interval '2 hours 1 minute' "
                + "WHERE rule_key = 'webhook_stall' AND tenant_id = ?", t.get("stall"));
        List<Sent> sent = runAndCollect();
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).subject()).isEqualTo("[Traced alert] STILL FIRING — Shopify webhooks stalled — Health stall");
    }

    @Test
    void a3_resolvedOnce() throws Exception {
        pg.update("UPDATE shopify_webhook_events SET processed_at = now() WHERE tenant_id = ? AND processed_at IS NULL",
                t.get("stall"));
        List<Sent> sent = runAndCollect();
        assertThat(sent).extracting(Sent::subject).containsExactly("[Traced alert] RESOLVED — Shopify webhooks stalled — Health stall");
        assertThat(pg.queryForObject("SELECT resolved_at IS NOT NULL FROM admin_alert_state WHERE rule_key = 'webhook_stall' "
                + "AND tenant_id = ?", Boolean.class, t.get("stall"))).isTrue();
        assertThat(runAndCollect()).isEmpty();
    }

    @Test
    void a4_unknownTenantKept_ignoredTenantResolvedQuietly() throws Exception {
        pg.update("INSERT INTO admin_alert_state (rule_key, tenant_id, first_fired_at, last_seen_at, last_notified_at) "
                + "VALUES ('webhook_stall', ?, now(), now(), now()), ('bosta_poll_stale', ?, now(), now(), now())",
                t.get("broken"), t.get("ignored"));
        assertThat(runAndCollect()).isEmpty();
        assertThat(pg.queryForObject("SELECT resolved_at IS NULL FROM admin_alert_state WHERE tenant_id = ?",
                Boolean.class, t.get("broken"))).isTrue();
        assertThat(pg.queryForObject("SELECT resolved_at IS NOT NULL FROM admin_alert_state WHERE tenant_id = ?",
                Boolean.class, t.get("ignored"))).isTrue();
    }

    @Test
    void a5_killSwitch() throws Exception {
        int rows = pg.queryForObject("SELECT count(*) FROM admin_alert_state", Integer.class);
        String before = pg.queryForObject("SELECT string_agg(id::text || coalesce(last_seen_at::text, ''), ',' ORDER BY id) "
                + "FROM admin_alert_state", String.class);
        int mails = mailCount();
        FounderAlerts off = new FounderAlerts(adminDb, health, mailer, false);
        assertThat(off.run()).isEqualTo(-1);
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_alert_state", Integer.class)).isEqualTo(rows);
        assertThat(pg.queryForObject("SELECT string_agg(id::text || coalesce(last_seen_at::text, ''), ',' ORDER BY id) "
                + "FROM admin_alert_state", String.class)).isEqualTo(before);
        Thread.sleep(200);
        assertThat(mailCount()).isEqualTo(mails);
        Mockito.verify(emailGateway, Mockito.never()).send(anyString(), Mockito.startsWith("[Traced alert] FIRING — Database"), anyString());
    }

    @Test
    void a6_appUserCantReadAlertState() throws Exception {
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "testpw")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> c.createStatement().executeQuery("SELECT count(*) FROM admin_alert_state"))
                    .isInstanceOf(java.sql.SQLException.class)
                    .extracting(e -> ((java.sql.SQLException) e).getSQLState()).isEqualTo("42501");
        }
    }
}
