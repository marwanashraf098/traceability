package com.traceability;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V266's backfill marks a disconnected store 'app_uninstalled' ONLY when that is provable from what is stored: an
 * OAuth row whose latest processed, error-free, not-superseded app/uninstalled event is the last thing that happened
 * to the shop (no later business webhook, no later import, no later OAuth upgrade). Everything else stays NULL
 * (= read as a pause, today's behaviour). Expected on prod 2026-12-03: one shop.
 */
@Testcontainers
class V266DisconnectReasonBackfillTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final Instant UNINSTALL = Instant.parse("2026-11-20T10:00:00Z");

    @Test
    void backfill_marksOnlyProvablyUninstalledOauthRows() throws Exception {
        Flyway toV265 = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target("265")
                .load();
        assertThat(toV265.migrate().success).isTrue();

        UUID tenant = UUID.randomUUID();
        UUID proven, provenRedactAfter, laterEvent, laterSync, laterUpgrade, cc, noEvent, connected, errored, superseded;
        try (Connection c = conn()) {
            exec(c, "INSERT INTO tenants (id, name) VALUES (?, 'V266 backfill')", tenant);

            proven = store(c, tenant, "bf-proven", "disconnected", "oauth", null, null);
            uninstall(c, tenant, "bf-proven", null, false);

            provenRedactAfter = store(c, tenant, "bf-redact-after", "disconnected", "oauth", null, null);
            uninstall(c, tenant, "bf-redact-after", null, false);
            event(c, tenant, "bf-redact-after", "shop/redact", UNINSTALL.plusSeconds(48 * 3600));
            event(c, tenant, "bf-redact-after", "customers/redact", UNINSTALL.plusSeconds(3600));

            laterEvent = store(c, tenant, "bf-later-event", "disconnected", "oauth", null, null);
            uninstall(c, tenant, "bf-later-event", null, false);
            event(c, tenant, "bf-later-event", "orders/updated", UNINSTALL.plusSeconds(60));

            laterSync = store(c, tenant, "bf-later-sync", "disconnected", "oauth", UNINSTALL.plusSeconds(60), null);
            uninstall(c, tenant, "bf-later-sync", null, false);

            laterUpgrade = store(c, tenant, "bf-later-upgrade", "disconnected", "oauth", null, UNINSTALL.plusSeconds(60));
            uninstall(c, tenant, "bf-later-upgrade", null, false);

            cc = store(c, tenant, "bf-cc", "disconnected", "custom_app_cc", null, null);
            uninstall(c, tenant, "bf-cc", null, false);

            noEvent = store(c, tenant, "bf-button", "disconnected", "oauth", null, null);

            connected = store(c, tenant, "bf-connected", "connected", "oauth", null, null);
            uninstall(c, tenant, "bf-connected", null, false);

            errored = store(c, tenant, "bf-errored", "disconnected", "oauth", null, null);
            uninstall(c, tenant, "bf-errored", "boom", false);

            superseded = store(c, tenant, "bf-superseded", "disconnected", "oauth", null, null);
            uninstall(c, tenant, "bf-superseded", null, true);
        }

        Flyway all = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
        assertThat(all.migrate().success).isTrue();

        try (Connection c = conn()) {
            assertThat(reason(c, proven)).isEqualTo("app_uninstalled");
            assertThat(disconnectedAt(c, proven)).isEqualTo(Timestamp.from(UNINSTALL));
            assertThat(reason(c, provenRedactAfter)).as("compliance topics after an uninstall don't count").isEqualTo("app_uninstalled");
            assertThat(reason(c, laterEvent)).isNull();
            assertThat(reason(c, laterSync)).isNull();
            assertThat(reason(c, laterUpgrade)).isNull();
            assertThat(reason(c, cc)).isNull();
            assertThat(reason(c, noEvent)).isNull();
            assertThat(reason(c, connected)).isNull();
            assertThat(reason(c, errored)).isNull();
            assertThat(reason(c, superseded)).isNull();
            assertThat(disconnectedAt(c, laterEvent)).isNull();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT count(*) FROM stores WHERE reconnected_at IS NOT NULL OR (disconnected_at IS NOT NULL AND disconnect_reason IS NULL)");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    private Connection conn() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static UUID store(Connection c, UUID tenant, String handle, String status, String type,
                              Instant lastSync, Instant upgradedAt) throws Exception {
        UUID id = UUID.randomUUID();
        boolean isCc = "custom_app_cc".equals(type);
        exec(c, "INSERT INTO stores (id, tenant_id, platform, shop_domain, status, connection_type, last_sync_at, " +
                "oauth_upgraded_at, client_id_encrypted, api_secret_encrypted) " +
                "VALUES (?, ?, 'shopify', ?, ?::store_status, ?, ?, ?, ?, ?)",
            id, tenant, handle + ".myshopify.com", status, type,
            lastSync == null ? null : Timestamp.from(lastSync), upgradedAt == null ? null : Timestamp.from(upgradedAt),
            isCc ? "enc-id" : null, isCc ? "enc-secret" : null);
        return id;
    }

    private static void uninstall(Connection c, UUID tenant, String handle, String error, boolean superseded) throws Exception {
        exec(c, "INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, " +
                "processed_at, process_error, superseded_at) VALUES (?, 'app/uninstalled', ?, ?, '{}'::jsonb, ?, ?, ?, ?)",
            tenant, handle + ".myshopify.com", "bf-" + UUID.randomUUID(), Timestamp.from(UNINSTALL),
            Timestamp.from(UNINSTALL.plusSeconds(5)), error, superseded ? Timestamp.from(UNINSTALL.plusSeconds(5)) : null);
    }

    private static void event(Connection c, UUID tenant, String handle, String topic, Instant at) throws Exception {
        exec(c, "INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, " +
                "processed_at) VALUES (?, ?, ?, ?, '{}'::jsonb, ?, ?)",
            tenant, topic, handle + ".myshopify.com", "bf-" + UUID.randomUUID(), Timestamp.from(at), Timestamp.from(at));
    }

    private static String reason(Connection c, UUID store) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT disconnect_reason FROM stores WHERE id = ?")) {
            ps.setObject(1, store);
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getString(1); }
        }
    }

    private static Timestamp disconnectedAt(Connection c, UUID store) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT disconnected_at FROM stores WHERE id = ?")) {
            ps.setObject(1, store);
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getTimestamp(1); }
        }
    }

    private static void exec(Connection c, String sql, Object... args) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            ps.executeUpdate();
        }
    }
}
