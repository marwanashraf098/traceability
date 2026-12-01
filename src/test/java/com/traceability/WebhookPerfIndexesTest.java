package com.traceability;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DB perf follow-ups (ClickUp 123ru7v3m73, 2026-12-01) — V255 / V256 / V257.
 *
 * <p>Each migration is {@code CREATE INDEX CONCURRENTLY IF NOT EXISTS}. IF NOT EXISTS checks the NAME only: an
 * INVALID leftover of a failed concurrent build (or a hand-made index of another shape) silently satisfies it. So
 * this test asserts every index exists, is VALID and READY, and has exactly the expected definition — and proves the
 * check catches an INVALID leftover that a re-run of the migration's SQL leaves in place.
 */
@Testcontainers
class WebhookPerfIndexesTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    /** index name → pg_get_indexdef, exactly as on prod (webhook_events_external_event_id_idx copied from prod). */
    static final Map<String, String> EXPECTED = new LinkedHashMap<>();
    static {
        EXPECTED.put("webhook_events_external_event_id_idx",
            "CREATE INDEX webhook_events_external_event_id_idx ON public.webhook_events USING btree (external_event_id) " +
            "WHERE (external_event_id IS NOT NULL)");
        EXPECTED.put("variants_tenant_inventory_item_idx",
            "CREATE INDEX variants_tenant_inventory_item_idx ON public.variants USING btree (tenant_id, shopify_inventory_item_id)");
        EXPECTED.put("variants_tenant_external_id_idx",
            "CREATE INDEX variants_tenant_external_id_idx ON public.variants USING btree (tenant_id, external_id)");
    }

    static final String[] FILES = {
        "V255__webhook_events_external_event_id_idx",
        "V256__variants_tenant_inventory_item_idx",
        "V257__variants_tenant_external_id_idx",
    };

    @BeforeAll
    static void migrate() {
        FlywayTestSupport.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .locations("classpath:db/migration")
            .load()
            .migrate();
    }

    private static Connection owner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** null when the index is missing; else "valid|ready|definition". */
    private static String state(Statement s, String index) throws SQLException {
        try (ResultSet rs = s.executeQuery(
                "SELECT i.indisvalid, i.indisready, pg_get_indexdef(i.indexrelid) FROM pg_index i " +
                "JOIN pg_class c ON c.oid = i.indexrelid JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = 'public' AND c.relname = '" + index + "'")) {
            if (!rs.next()) return null;
            return rs.getBoolean(1) + "|" + rs.getBoolean(2) + "|" + rs.getString(3);
        }
    }

    @Test
    void ix1_allThreeIndexesExist_valid_ready_exactDefinition() throws Exception {
        try (Connection c = owner(); Statement s = c.createStatement()) {
            for (Map.Entry<String, String> e : EXPECTED.entrySet()) {
                assertThat(state(s, e.getKey())).as(e.getKey()).isEqualTo("true|true|" + e.getValue());
            }
        }
    }

    @Test
    void ix2_invalidLeftover_survivesIfNotExists_andTheCheckCatchesIt() throws Exception {
        String name = "variants_tenant_external_id_idx";
        String sql = Files.readString(migration(FILES[2] + ".sql"), StandardCharsets.UTF_8);
        try (Connection c = owner(); Statement s = c.createStatement()) {
            // A failed CONCURRENTLY build leaves the index behind marked INVALID.
            s.execute("UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'public." + name + "'::regclass");
            s.execute(sql);   // what a re-run of V257 does
            assertThat(state(s, name)).as("IF NOT EXISTS skips the invalid leftover").startsWith("false|");
            assertThat(state(s, name)).as("so the valid-check must fail here").isNotEqualTo("true|true|" + EXPECTED.get(name));
            // Repair: drop and run the migration's SQL again → valid.
            s.execute("DROP INDEX CONCURRENTLY public." + name);
            s.execute(sql);
            assertThat(state(s, name)).isEqualTo("true|true|" + EXPECTED.get(name));
        }
    }

    @Test
    void ix3_eachFileIsOneConcurrentStatement_noDrop_nonTransactional() throws Exception {
        for (String f : FILES) {
            String sql = Files.readString(migration(f + ".sql"), StandardCharsets.UTF_8);
            String code = sql.replaceAll("(?m)--.*$", "").trim();
            assertThat(code).as(f).startsWith("CREATE INDEX CONCURRENTLY IF NOT EXISTS");
            assertThat(code.chars().filter(ch -> ch == ';').count()).as(f + ": one statement").isEqualTo(1);
            assertThat(code.toUpperCase()).as(f + ": no DROP").doesNotContain("DROP");
            assertThat(Files.readString(migration(f + ".sql.conf"), StandardCharsets.UTF_8).trim())
                .as(f + ".sql.conf").isEqualTo("executeInTransaction=false");
        }
    }

    private static Path migration(String file) {
        return Paths.get("src/main/resources/db/migration", file);
    }
}
