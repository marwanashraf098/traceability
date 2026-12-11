package com.traceability.admin;

import com.traceability.FlywayTestSupport;
import com.traceability.TestPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Super admin A1b — V267: the traced_admin role and the admin tables.
 *
 *   s1 traced_admin is NOLOGIN after the migration, not BYPASSRLS / superuser, a member of pg_read_all_stats and NOT of
 *      pg_monitor.
 *   s2 every admin table has RLS ENABLED + FORCED and only policies TO traced_admin.
 *   s3 app_user / anon / authenticated / PUBLIC hold no privilege on any admin table; app_user's SELECT is refused.
 *   s4 traced_admin holds exactly the privileges the panel needs: never DELETE / TRUNCATE, no UPDATE of the audit log,
 *      UPDATE only on the named columns.
 *   s5 traced_admin reaches no tenant table (tenants, users, orders, pieces, billing_events): 42501.
 *   s6 admin_audit_log is append-only: UPDATE / DELETE / TRUNCATE refused even for the owner (trigger); traced_admin
 *      can't UPDATE it at all (no grant).
 *   s7 a traced_admin login works once ops gives it LOGIN + a password, and reads / writes the admin tables under FORCE.
 *
 * Revert checks (2026-12-03): the audit TRUNCATE trigger dropped → s6 red; GRANT DELETE ON admin_sessions added → s4 red;
 * the REVOKE from app_user removed → s3 red; FORCE dropped on admin_sessions → s2 red.
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminSchemaTest {

    static final List<String> TABLES = List.of("admin_users", "admin_webauthn_credentials", "admin_sessions",
            "admin_login_attempts", "admin_enrollment_tokens", "admin_audit_log");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static JdbcTemplate pg;

    @BeforeAll
    static void migrate() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("CREATE ROLE anon NOLOGIN");
        pg.execute("CREATE ROLE authenticated NOLOGIN");
        pg.execute("CREATE ROLE app_user LOGIN PASSWORD 'apppw'");
        pg.execute("ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA public GRANT ALL ON TABLES TO anon, authenticated");
        Flyway flyway = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
        flyway.migrate();
    }

    @Test
    void s1_roleShape() {
        Map<String, Object> r = pg.queryForMap("""
                SELECT rolcanlogin, rolbypassrls, rolsuper, rolcreaterole, rolcreatedb,
                       pg_has_role('traced_admin', 'pg_read_all_stats', 'MEMBER') AS stats,
                       pg_has_role('traced_admin', 'pg_monitor', 'MEMBER') AS monitor
                  FROM pg_roles WHERE rolname = 'traced_admin'""");
        assertThat(r).containsEntry("rolcanlogin", false).containsEntry("rolbypassrls", false)
                .containsEntry("rolsuper", false).containsEntry("rolcreaterole", false)
                .containsEntry("rolcreatedb", false).containsEntry("stats", true).containsEntry("monitor", false);
    }

    @Test
    void s2_rlsForcedWithTracedAdminPoliciesOnly() {
        for (String t : TABLES) {
            Map<String, Object> r = pg.queryForMap(
                    "SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE oid = ?::regclass", t);
            assertThat(r).as(t).containsEntry("relrowsecurity", true).containsEntry("relforcerowsecurity", true);
            List<String> roles = pg.queryForList("""
                    SELECT DISTINCT r::regrole::text FROM pg_policy p, unnest(p.polroles) r
                     WHERE p.polrelid = ?::regclass""", String.class, t);
            assertThat(roles).as(t).containsExactly("traced_admin");
        }
    }

    @Test
    void s3_noOtherRoleHasAnyPrivilege() throws Exception {
        for (String t : TABLES) {
            for (String role : List.of("app_user", "anon", "authenticated", "public")) {
                for (String priv : List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")) {
                    Boolean has = pg.queryForObject("SELECT has_table_privilege(?, ?, ?)", Boolean.class,
                            role, t, priv);
                    assertThat(has).as(role + " " + priv + " " + t).isFalse();
                }
            }
        }
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "apppw");
             Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.executeQuery("SELECT count(*) FROM admin_users"))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState())
                    .isEqualTo("42501");
        }
    }

    @Test
    void s4_tracedAdminPrivilegesAreExactlyThese() {
        for (String t : TABLES) {
            assertThat(priv(t, "SELECT")).as(t).isTrue();
            assertThat(priv(t, "INSERT")).as(t).isTrue();
            assertThat(priv(t, "DELETE")).as(t).isFalse();
            assertThat(priv(t, "TRUNCATE")).as(t).isFalse();
            assertThat(priv(t, "UPDATE")).as("table-wide UPDATE " + t).isFalse();
        }
        Map<String, List<String>> updatable = Map.of(
                "admin_users", List.of("disabled_at", "password_hash", "updated_at"),
                "admin_webauthn_credentials", List.of("last_used_at", "removed_at", "sign_count"),
                "admin_sessions", List.of("credential_id", "last_seen_at", "pending_ceremony", "revoked_at",
                        "revoked_reason", "stage", "step_up_at", "step_up_credential_id"),
                "admin_login_attempts", List.of(),
                "admin_enrollment_tokens", List.of("used_at"),
                "admin_audit_log", List.of());
        updatable.forEach((t, cols) -> {
            List<String> actual = pg.queryForList("""
                    SELECT a.attname FROM pg_attribute a
                     WHERE a.attrelid = ?::regclass AND a.attnum > 0 AND NOT a.attisdropped
                       AND has_column_privilege('traced_admin', a.attrelid, a.attnum, 'UPDATE')
                     ORDER BY 1""", String.class, t);
            assertThat(actual).as("UPDATE columns of " + t).containsExactlyElementsOf(cols);
        });
    }

    @Test
    void s5_noTenantTable() throws Exception {
        enableLogin();
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "traced_admin", "adminpw-test");
             Statement st = c.createStatement()) {
            for (String t : List.of("tenants", "users", "orders", "pieces", "billing_events", "flyway_schema_history")) {
                assertThatThrownBy(() -> st.executeQuery("SELECT 1 FROM " + t + " LIMIT 1")).as(t)
                        .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState())
                        .isEqualTo("42501");
            }
        }
    }

    @Test
    void s6_auditLogAppendOnly() throws Exception {
        pg.update("INSERT INTO admin_audit_log (action) VALUES ('schema_test')");
        assertThatThrownBy(() -> pg.update("UPDATE admin_audit_log SET action = 'changed'"))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> pg.update("DELETE FROM admin_audit_log")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> pg.execute("TRUNCATE admin_audit_log")).hasMessageContaining("append-only");
        enableLogin();
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "traced_admin", "adminpw-test");
             Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.executeUpdate("UPDATE admin_audit_log SET action = 'x'"))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState())
                    .isEqualTo("42501");
        }
    }

    @Test
    void s7_loginWorksUnderForce() throws Exception {
        enableLogin();
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "traced_admin", "adminpw-test");
             Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO admin_users (email, webauthn_user_handle) "
                    + "VALUES ('schema-s7@example.com', decode(repeat('ab', 32), 'hex'))");
            try (var rs = st.executeQuery("SELECT count(*) FROM admin_users WHERE email = 'schema-s7@example.com'")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            try (var rs = st.executeQuery("SELECT count(*) FROM pg_stat_activity")) {   // pg_read_all_stats
                rs.next();
                assertThat(rs.getInt(1)).isPositive();
            }
        }
    }

    private static boolean priv(String t, String p) {
        return Boolean.TRUE.equals(pg.queryForObject("SELECT has_table_privilege('traced_admin', ?, ?)",
                Boolean.class, t, p));
    }

    private static void enableLogin() {
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD 'adminpw-test'");
    }
}
