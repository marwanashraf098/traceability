package com.traceability;

import com.traceability.integrations.shopify.ShopifyWebhookRetention;
import com.traceability.tenancy.TenantAwareDataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DB perf follow-ups (ClickUp 123ru7v3m73, 2026-12-01) — Shopify webhook retention in chunks.
 *
 * <p>Runs the retention as app_user under RLS (the prod shape) with a small chunk and cap: a backlog larger than the
 * cap drains over several runs, oldest first, never more than one chunk per statement, tenants round-robin (a big
 * backlog can't starve another tenant), and the safety rules still hold on every chunk (unprocessed rows never go;
 * nothing newer than the oldest runnable event goes; the 7-day window).
 */
@Testcontainers
class ShopifyWebhookRetentionChunkingTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static JdbcTemplate owner;
    static DataSource ownerDs, app;

    @BeforeAll
    static void migrate() {
        FlywayTestSupport.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .locations("classpath:db/migration")
            .load()
            .migrate();
        ownerDs = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        owner = new JdbcTemplate(ownerDs);
        owner.execute("ALTER ROLE app_user WITH PASSWORD 'testpw'");
        app = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
    }

    @BeforeEach
    void clean() {
        owner.update("DELETE FROM shopify_webhook_events");
    }

    private ShopifyWebhookRetention retention(int chunk, int cap) {
        return new ShopifyWebhookRetention(new JdbcTemplate(app), new DataSourceTransactionManager(app), ownerDs,
            7, chunk, cap, 0);
    }

    private UUID tenant(String slug) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, slug);
        return id;
    }

    /** n processed rows aged 10 days + g seconds (g = 1..n: g = n is the oldest). */
    private void backlog(UUID t, String tag, int n) {
        owner.update("INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, " +
            "received_at, processed_at) SELECT ?, 'inventory_levels/update', ?, ? || g, '{}'::jsonb, " +
            "now() - interval '10 days' - g * interval '1 second', now() - interval '10 days' " +
            "FROM generate_series(1, ?) g", t, tag + ".myshopify.com", "wh-" + tag + "-", n);
    }

    private int count(UUID t) {
        return owner.queryForObject("SELECT COUNT(*) FROM shopify_webhook_events WHERE tenant_id = ?", Integer.class, t);
    }

    @Test
    void ch1_backlogOverCap_drainsOverRuns_oldestFirst_chunked() {
        UUID a = tenant("cha");
        backlog(a, "cha", 2_350);
        ShopifyWebhookRetention r = retention(300, 1_000);

        assertThat(r.run().total()).isEqualTo(1_000);
        assertThat(count(a)).isEqualTo(1_350);
        assertThat(owner.queryForObject("SELECT min((substring(webhook_id from 8))::int) FROM shopify_webhook_events " +
            "WHERE tenant_id = ?", Integer.class, a)).as("oldest first: g 1351..2350 went").isEqualTo(1);
        assertThat(owner.queryForObject("SELECT max((substring(webhook_id from 8))::int) FROM shopify_webhook_events " +
            "WHERE tenant_id = ?", Integer.class, a)).isEqualTo(1_350);

        assertThat(r.run().total()).isEqualTo(1_000);
        assertThat(r.run().total()).isEqualTo(350);
        assertThat(r.run().total()).isZero();
        assertThat(count(a)).isZero();
    }

    @Test
    void ch2_roundRobin_bigBacklogDoesNotStarveAnotherTenant() {
        UUID big = tenant("chbig"), small = tenant("chsml");
        backlog(big, "chbig", 5_000);
        backlog(small, "chsml", 120);

        ShopifyWebhookRetention.Result res = retention(100, 600).run();

        assertThat(res.total()).isEqualTo(600);
        assertThat(res.perTenant().get(small)).as("the small tenant got its chunks in the same run").isEqualTo(120);
        assertThat(res.perTenant().get(big)).isEqualTo(480);
        assertThat(count(small)).isZero();
    }

    @Test
    void ch3_safetyRules_holdOnEveryChunk() {
        UUID a = tenant("chs");
        backlog(a, "chs", 1_000);   // 10 days + 1..1000 s
        // A runnable (unprocessed, not exhausted) event just older than g = 500 holds the cutoff there.
        UUID runnable = owner.queryForObject("INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, " +
            "webhook_id, payload_raw, received_at) VALUES (?, 'orders/updated', 'chs.myshopify.com', 'wh-chs-run', " +
            "'{}'::jsonb, (SELECT received_at - interval '500 milliseconds' FROM shopify_webhook_events " +
            "WHERE webhook_id = 'wh-chs-500')) RETURNING id", UUID.class, a);
        // Processed but inside the 7-day window.
        owner.update("INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, " +
            "received_at, processed_at) VALUES (?, 'orders/updated', 'chs.myshopify.com', 'wh-chs-young', '{}'::jsonb, " +
            "now() - interval '6 days', now() - interval '6 days')", a);

        ShopifyWebhookRetention r = retention(64, 100_000);
        int total = 0;
        for (int i = 0; i < 5; i++) total += r.run().total();

        assertThat(total).as("only the rows older than the runnable event (g 501..1000)").isEqualTo(500);
        assertThat(owner.queryForObject("SELECT EXISTS (SELECT 1 FROM shopify_webhook_events WHERE id = ?)",
            Boolean.class, runnable)).isTrue();
        assertThat(owner.queryForObject("SELECT COUNT(*) FROM shopify_webhook_events WHERE tenant_id = ? " +
            "AND webhook_id = 'wh-chs-young'", Integer.class, a)).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT COUNT(*) FROM shopify_webhook_events WHERE tenant_id = ? " +
            "AND received_at < (SELECT received_at FROM shopify_webhook_events WHERE id = ?)", Integer.class, a, runnable))
            .as("nothing older than the runnable event is left except the runnable itself").isZero();

        // Once it's processed, the rest of the backlog (but never the young row) goes.
        owner.update("UPDATE shopify_webhook_events SET processed_at = now() WHERE id = ?", runnable);
        r.run();
        assertThat(count(a)).as("the young row is all that's left").isEqualTo(1);
    }
}
