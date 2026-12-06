package com.traceability.admin;

import com.traceability.TestPostgres;
import com.traceability.admin.platform.FounderAlerts;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A3p — the timing harness (NOT part of the normal suite: runs only with {@code -Dtraced.perf.harness=true}).
 * Seeds {@link #TENANTS} tenants — {@link #BUSY} with realistic activity (a connected store, catalogue, pieces, orders
 * over 60 days with lines / legs / pack events, Shopify webhooks, a Bosta account with open shipments, stock-sync
 * claims, a reconcile sweep, return requests), the rest bare signups (owner + main warehouse) — then times the panel's
 * list views and one founder-alert run, the way a founder hits them: every measurement cold (the 60 s page caches
 * cleared first), {@link #ROUNDS} rounds, median and max. Results go to stdout and {@code target/a3p-perf.txt}.
 *
 * <pre>mvn -Dtest=AdminA3pPerfHarnessTest -Dtraced.perf.harness=true -Dsurefire.forkCount=1 test</pre>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "traced.perf.harness", matches = "true")
class AdminA3pPerfHarnessTest {

    static final int TENANTS = 120;
    static final int BUSY = 15;
    static final int ROUNDS = 5;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    /** Added to every client → server packet (one request = one round trip) — models the prod app ↔ DB latency. */
    static final int RTT_MS = Integer.getInteger("traced.perf.rtt-ms", 5);
    static final LatencyProxy PROXY;

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        PROXY = new LatencyProxy(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), RTT_MS);
    }

    /** The app's and the admin pool's JDBC URL, through the latency proxy (Flyway and the fixtures go direct). */
    static String slowUrl() {
        return POSTGRES.getJdbcUrl().replaceFirst("//[^/]+/", "//127.0.0.1:" + PROXY.port() + "/");
    }

    /** A minimal TCP proxy: each chunk the client sends waits {@code delayMs} before it is forwarded. */
    static final class LatencyProxy {
        private final java.net.ServerSocket server;

        LatencyProxy(String host, int port, int delayMs) {
            try {
                server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        java.net.Socket client = server.accept();
                        java.net.Socket upstream = new java.net.Socket(host, port);
                        client.setTcpNoDelay(true);
                        upstream.setTcpNoDelay(true);
                        pump(client, upstream, delayMs);
                        pump(upstream, client, 0);
                    } catch (java.io.IOException e) {
                        return;
                    }
                }
            }, "a3p-latency-proxy");
            accept.setDaemon(true);
            accept.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private static void pump(java.net.Socket from, java.net.Socket to, int delayMs) {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[65536];
                try (var in = from.getInputStream(); var out = to.getOutputStream()) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (delayMs > 0) Thread.sleep(delayMs);
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (Exception e) {
                    // connection closed
                } finally {
                    try { from.close(); to.close(); } catch (java.io.IOException ignored) { }
                }
            }, "a3p-latency-pump");
            t.setDaemon(true);
            t.start();
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", AdminA3pPerfHarnessTest::slowUrl);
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
        r.add(AdminSettings.DB_URL, AdminA3pPerfHarnessTest::slowUrl);
        r.add(AdminSettings.DB_PASSWORD, () -> AdminHttp.DB_PASSWORD);
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;
    @Autowired ApplicationContext ctx;
    @Autowired FounderAlerts alerts;
    @Autowired com.traceability.admin.snapshot.TenantSnapshots snapshots;

    JdbcTemplate pg;
    AdminHttp http;
    String cookie;
    final String ip = "198.51.100.91";

    @BeforeAll
    void seed() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        String email = "perf-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        List<SoftAuthenticator> keys = http.enroll(email, ip);
        cookie = http.signIn(email, keys.get(0), ip).cookie();

        long t0 = System.currentTimeMillis();
        for (int i = 0; i < TENANTS; i++) {
            UUID tenant = UUID.randomUUID();
            pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, now() - make_interval(days => ?))",
                    tenant, "Perf merchant " + i, 1 + (i * 7) % 200);
            pg.update("INSERT INTO users (tenant_id, name, email, phone, role) VALUES (?, 'Owner', ?, ?, 'owner')",
                    tenant, "owner" + i + "@perf.example", "0105550" + String.format("%04d", i));
            pg.update("INSERT INTO locations (tenant_id, name, is_fulfillment) VALUES (?, 'Main Warehouse', true)", tenant);
            if (i < BUSY) busy(tenant, i);
        }
        pg.execute("ANALYZE");
        System.out.println("A3P seed: " + TENANTS + " tenants (" + BUSY + " busy) in " + (System.currentTimeMillis() - t0) + " ms");
    }

    /** One realistic tenant: store, 40 variants, 400 pieces, 600 orders over 60 days, webhooks, Bosta, claims, sweep. */
    void busy(UUID t, int i) {
        String s = t.toString();
        pg.execute("""
                DO $$
                DECLARE
                  tid uuid := '%1$s';
                  st uuid := gen_random_uuid();
                  loc uuid;
                  pr uuid := gen_random_uuid();
                  run uuid := gen_random_uuid();
                BEGIN
                  SELECT id INTO loc FROM locations WHERE tenant_id = tid AND is_fulfillment;
                  UPDATE locations SET shopify_sync_status = 'linked', shopify_location_id = '9900%2$s',
                         shopify_location_state = 'active' WHERE id = loc;
                  INSERT INTO stores (id, tenant_id, shop_domain, status, shopify_inventory_sync_enabled, access_token_scopes)
                  VALUES (st, tid, 'perf-%2$s.myshopify.com', 'connected', true, 'read_products,write_inventory');
                  INSERT INTO courier_accounts (tenant_id, provider, status, api_key_encrypted) VALUES (tid, 'bosta', 'active', 'v2:k');
                  INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (pr, tid, st, 'p-' || pr, 'Shirt');
                  INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku)
                  SELECT gen_random_uuid(), tid, pr, 'v-%2$s-' || g, 'Size ' || g, 'SKU-%2$s-' || g FROM generate_series(1, 40) g;
                  -- 600 orders over 60 days, 1-2 lines each
                  INSERT INTO orders (id, tenant_id, store_id, external_id, number, placed_at, status)
                  SELECT gen_random_uuid(), tid, st, 'gid://shopify/Order/%2$s' || g, '#' || (1000 + g),
                         now() - make_interval(hours => g * 2), 'delivered'
                    FROM generate_series(1, 600) g;
                  INSERT INTO order_items (tenant_id, order_id, variant_id, quantity)
                  SELECT tid, o.id, (SELECT id FROM variants v WHERE v.tenant_id = tid ORDER BY v.sku OFFSET (abs(hashtext(o.number)) %% 40) LIMIT 1), 1
                    FROM orders o, generate_series(1, 2) k WHERE o.tenant_id = tid AND (k = 1 OR abs(hashtext(o.number)) %% 3 = 0);
                  INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, shipment_leg, internal_state, last_polled_at)
                  SELECT tid, o.id, 'bosta', '9%2$s' || lpad(row_number() OVER ()::text, 6, '0'), 'forward',
                         (CASE WHEN o.placed_at > now() - interval '3 days' THEN 'with_courier' ELSE 'delivered' END)::shipment_internal_state,
                         now() - interval '4 minutes'
                    FROM orders o WHERE o.tenant_id = tid;
                  -- 400 pieces, received then packed against an order line
                  INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id)
                  SELECT 'P%2$s' || lpad(g::text, 8, '0'), tid,
                         (SELECT id FROM variants v WHERE v.tenant_id = tid ORDER BY v.sku OFFSET (g %% 40) LIMIT 1),
                         'BC-%2$s-' || g, 'S%2$s' || g, 'available', loc
                    FROM generate_series(1, 400) g;
                  INSERT INTO piece_events (tenant_id, piece_id, event_type, to_status, occurred_at)
                  SELECT tid, p.id, 'received', 'available', now() - interval '50 days' FROM pieces p WHERE p.tenant_id = tid;
                  INSERT INTO allocations (tenant_id, order_item_id, piece_id, status)
                  SELECT tid, x.oi, x.pid, 'packed' FROM (
                    SELECT oi.id AS oi, row_number() OVER (ORDER BY oi.id) AS n FROM order_items oi WHERE oi.tenant_id = tid) x0
                    JOIN LATERAL (SELECT x0.oi, p.id AS pid FROM pieces p WHERE p.tenant_id = tid
                                   ORDER BY p.id OFFSET x0.n - 1 LIMIT 1) x ON true
                   WHERE x0.n <= 300;
                  INSERT INTO piece_events (tenant_id, piece_id, event_type, order_id, to_status, occurred_at)
                  SELECT tid, a.piece_id, 'pack', oi.order_id, 'packed', o.placed_at + interval '2 hours'
                    FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id JOIN orders o ON o.id = oi.order_id
                   WHERE a.tenant_id = tid;
                  -- Shopify webhooks: ~2,000 over 30 days, all processed but a couple recent
                  INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, processed_at)
                  SELECT tid, 'orders/updated', 'perf-%2$s.myshopify.com', gen_random_uuid()::text, '{}',
                         now() - make_interval(mins => g * 20), now() - make_interval(mins => g * 20) + interval '2 seconds'
                    FROM generate_series(1, 2000) g;
                  INSERT INTO webhook_events (source, tenant_id, topic, external_event_id, payload, status, error, received_at)
                  SELECT 'bosta', tid, 'state', 'e-%2$s-' || g, '{}', (CASE WHEN g %% 50 = 0 THEN 'failed' ELSE 'processed' END)::webhook_status,
                         CASE WHEN g %% 50 = 0 THEN 'Bosta answered 500' END, now() - make_interval(mins => g * 15)
                    FROM generate_series(1, 1000) g;
                  INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, trigger_type,
                         trigger_id, status, failure_class, error, legacy, attempt_count, created_at)
                  SELECT tid, gen_random_uuid(), (SELECT id FROM variants v WHERE v.tenant_id = tid ORDER BY v.sku OFFSET (g %% 40) LIMIT 1),
                         loc, 1, 'receiving_session', 'r:' || g, (CASE WHEN g %% 97 = 0 THEN 'failed' ELSE 'applied' END),
                         CASE WHEN g %% 97 = 0 THEN 'rejected' END, NULL, false, 1, now() - make_interval(hours => g)
                    FROM generate_series(1, 1500) g;
                  INSERT INTO main_reconcile_runs (id, tenant_id, kind, status, started_at, finished_at, variants_checked, differences, confirmed)
                  VALUES (run, tid, 'sweep', 'completed', now() - interval '2 hours', now() - interval '2 hours', 40, 2, 1);
                  INSERT INTO main_reconcile_diffs (tenant_id, run_id, variant_id, status, target, shopify_on_hand, shopify_available, delta)
                  SELECT tid, run, v.id, 'unconfirmed', 10, 10, 10, 0 FROM variants v WHERE v.tenant_id = tid;
                  INSERT INTO return_requests (tenant_id, order_id, reference, status)
                  SELECT tid, o.id, 'RR-' || translate(upper(substr(md5(o.id::text), 1, 8)), '01', 'ZZ'), 'approved'
                    FROM orders o WHERE o.tenant_id = tid ORDER BY o.placed_at DESC LIMIT 8;
                END $$""".formatted(s, i));
    }

    // ── timing ──────────────────────────────────────────────────────────────────────────────────────────────────

    /** Clears every 60 s page cache so each measurement is a cold page load (what a founder gets after a minute). */
    void cold() throws Exception {
        for (String bean : List.of("merchantsService", "platformHealthService", "stockSyncService")) {
            if (!ctx.containsBean(bean)) continue;
            Object svc = ctx.getBean(bean);
            for (var f : svc.getClass().getDeclaredFields()) {
                if (f.getType().getSimpleName().equals("TtlCache")) {
                    f.setAccessible(true);
                    Object c = f.get(svc);
                    c.getClass().getMethod("invalidate").invoke(c);
                }
            }
        }
    }

    interface Step {
        void run() throws Exception;
    }

    /** AFTER (A3p): the pages read the background snapshot — compute it once before the rounds (a warm snapshot). */
    void warm() throws Exception {
        snapshots.run(true);
    }

    long[] measure(Step s) throws Exception {
        long[] ms = new long[ROUNDS];
        for (int i = 0; i < ROUNDS; i++) {
            cold();
            long t0 = System.nanoTime();
            s.run();
            ms[i] = (System.nanoTime() - t0) / 1_000_000;
        }
        java.util.Arrays.sort(ms);
        return new long[] {ms[ROUNDS / 2], ms[ROUNDS - 1]};
    }

    void page(String path) throws Exception {
        AdminHttp.Res r = http.get(path, cookie, ip);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
    }

    @Test
    void timings() throws Exception {
        warm();
        page("/admin-api/merchants"); // JIT / pool warm-up, not measured
        Map<String, long[]> out = new LinkedHashMap<>();
        out.put("GET /admin-api/merchants", measure(() -> page("/admin-api/merchants")));
        out.put("GET /admin-api/merchants/signups", measure(() -> page("/admin-api/merchants/signups")));
        out.put("GET /admin-api/health", measure(() -> page("/admin-api/health")));
        out.put("GET /admin-api/stock", measure(() -> page("/admin-api/stock")));
        out.put("founder alert run", measure(() -> alerts.run()));
        // A3p: where the per-tenant cost went — the background job (not a page load).
        out.put("snapshot run, forced (every tenant)", measure(() -> snapshots.run(true)));
        out.put("snapshot run, steady state (due only)", measure(() -> snapshots.run(false)));
        List<String> lines = new ArrayList<>();
        lines.add("A3P timings — " + TENANTS + " tenants (" + BUSY + " busy), " + ROUNDS + " rounds each, cold caches, "
                + RTT_MS + " ms per DB round trip");
        out.forEach((k, v) -> lines.add(String.format("%-36s median %6d ms   max %6d ms", k, v[0], v[1])));
        lines.forEach(System.out::println);
        Files.write(Path.of("target", "a3p-perf-rtt" + RTT_MS + ".txt"), lines);
    }
}
