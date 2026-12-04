package com.traceability;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * scripts/ops/2026-12-03-disconnect-reason-backfill-check.sql — the read-only prod check run BEFORE deploying V266.
 *
 *   k1 on a database at V265 (prod today): the script runs, lists exactly the stores V266's backfill then marks
 *      'app_uninstalled' (same predicate — run V266 afterwards and compare), and changes nothing (checksum of every
 *      row of stores + shopify_webhook_events before = after).
 *   k2 its transaction is READ ONLY: a write inside it is refused by Postgres.
 *   k3 it still runs after V266 (reads no V266 column).
 */
@Testcontainers
class DisconnectReasonBackfillCheckScriptTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final Path SCRIPT = Path.of("scripts/ops/2026-12-03-disconnect-reason-backfill-check.sql");
    static final Instant UNINSTALL = Instant.parse("2026-11-20T10:00:00Z");

    @Test
    void k1_k2_k3_readOnly_samePredicateAsTheMigration() throws Exception {
        Flyway toV265 = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").target("265").load();
        assertThat(toV265.migrate().success).isTrue();

        UUID tenant = UUID.randomUUID();
        try (Connection c = conn()) {
            exec(c, "INSERT INTO tenants (id, name) VALUES (?, 'check script')", tenant);
            store(c, tenant, "ck-proven", "disconnected", "oauth", null);
            uninstall(c, tenant, "ck-proven");
            store(c, tenant, "ck-later-event", "disconnected", "oauth", null);
            uninstall(c, tenant, "ck-later-event");
            event(c, tenant, "ck-later-event", "orders/updated", UNINSTALL.plusSeconds(60));
            store(c, tenant, "ck-later-sync", "disconnected", "oauth", UNINSTALL.plusSeconds(60));
            uninstall(c, tenant, "ck-later-sync");
            store(c, tenant, "ck-button", "disconnected", "oauth", null);
            store(c, tenant, "ck-connected", "connected", "oauth", null);
            uninstall(c, tenant, "ck-connected");
        }

        String before;
        List<Row> rows;
        try (Connection c = conn()) {
            before = checksum(c);
            rows = runScript(c);
            assertThat(checksum(c)).as("k1: the script changes nothing").isEqualTo(before);
        }
        assertThat(rows).extracting(Row::shop).as("every disconnected store is listed, connected ones are not")
            .containsExactlyInAnyOrder("ck-proven.myshopify.com", "ck-later-event.myshopify.com",
                "ck-later-sync.myshopify.com", "ck-button.myshopify.com");
        TreeSet<String> scriptMarks = new TreeSet<>();
        rows.stream().filter(Row::marks).forEach(r -> scriptMarks.add(r.shop()));
        assertThat(scriptMarks).containsExactly("ck-proven.myshopify.com");

        // k2: the script's own transaction mode refuses a write.
        try (Connection c = conn(); Statement st = c.createStatement()) {
            st.execute("BEGIN TRANSACTION READ ONLY");
            assertThatThrownBy(() -> st.executeUpdate("UPDATE stores SET status = status"))
                .isInstanceOf(SQLException.class).hasMessageContaining("read-only transaction");
            st.execute("ROLLBACK");
        }

        // Same predicate as V266: what the migration actually marks = what the script listed.
        Flyway all = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load();
        assertThat(all.migrate().success).isTrue();
        TreeSet<String> migrated = new TreeSet<>();
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "SELECT shop_domain FROM stores WHERE tenant_id = ? AND disconnect_reason = 'app_uninstalled'")) {
            ps.setObject(1, tenant);
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) migrated.add(rs.getString(1)); }
        }
        assertThat(migrated).isEqualTo(scriptMarks);

        // k3: still runs after V266, still writes nothing.
        try (Connection c = conn()) {
            String afterV266 = checksum(c);
            assertThat(runScript(c)).hasSize(4);
            assertThat(checksum(c)).isEqualTo(afterV266);
        }
    }

    private record Row(String shop, boolean marks) {}

    /** Runs the file exactly as psql would: statement by statement, in autocommit (its own BEGIN / ROLLBACK). */
    private static List<Row> runScript(Connection c) throws Exception {
        String sql = Files.readString(SCRIPT);
        StringBuilder clean = new StringBuilder();
        for (String line : sql.split("\n")) if (!line.trim().startsWith("--")) clean.append(line).append('\n');
        List<Row> rows = new ArrayList<>();
        try (Statement st = c.createStatement()) {
            for (String stmt : clean.toString().split(";\\s*\n")) {
                if (stmt.isBlank()) continue;
                if (st.execute(stmt)) {
                    try (ResultSet rs = st.getResultSet()) {
                        while (rs.next()) rows.add(new Row(rs.getString("shop_domain"), rs.getBoolean("backfill_marks_uninstalled")));
                    }
                }
            }
        }
        return rows;
    }

    private static String checksum(Connection c) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT (SELECT md5(coalesce(string_agg(s::text, '|' ORDER BY s.id), '')) FROM stores s) || " +
                "       (SELECT md5(coalesce(string_agg(e::text, '|' ORDER BY e.id), '')) FROM shopify_webhook_events e)")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private Connection conn() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void store(Connection c, UUID tenant, String handle, String status, String type, Instant lastSync) throws Exception {
        exec(c, "INSERT INTO stores (id, tenant_id, platform, shop_domain, status, connection_type, last_sync_at) " +
                "VALUES (?, ?, 'shopify', ?, ?::store_status, ?, ?)",
            UUID.randomUUID(), tenant, handle + ".myshopify.com", status, type,
            lastSync == null ? null : Timestamp.from(lastSync));
    }

    private static void uninstall(Connection c, UUID tenant, String handle) throws Exception {
        exec(c, "INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, " +
                "processed_at) VALUES (?, 'app/uninstalled', ?, ?, '{}'::jsonb, ?, ?)",
            tenant, handle + ".myshopify.com", "ck-" + UUID.randomUUID(), Timestamp.from(UNINSTALL),
            Timestamp.from(UNINSTALL.plusSeconds(5)));
    }

    private static void event(Connection c, UUID tenant, String handle, String topic, Instant at) throws Exception {
        exec(c, "INSERT INTO shopify_webhook_events (tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at, " +
                "processed_at) VALUES (?, ?, ?, ?, '{}'::jsonb, ?, ?)",
            tenant, topic, handle + ".myshopify.com", "ck-" + UUID.randomUUID(), Timestamp.from(at), Timestamp.from(at));
    }

    private static void exec(Connection c, String sql, Object... args) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            ps.executeUpdate();
        }
    }
}
