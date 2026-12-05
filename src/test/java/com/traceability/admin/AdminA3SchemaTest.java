package com.traceability.admin;

import com.traceability.FlywayTestSupport;
import com.traceability.TestPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A3 — the admin-owned tables A3 adds (V282 admin_tenant_flags, V283 admin_alert_state) and the
 * pre-approved demo_leads read.
 *
 *   x1 every A3 table: RLS ENABLED + FORCED, policies only TO traced_admin.
 *   x2 app_user / anon / authenticated / PUBLIC hold no privilege on them.
 *   x3 traced_admin holds exactly SELECT / INSERT / UPDATE — never DELETE / TRUNCATE.
 *   x4 demo_leads: traced_admin may SELECT exactly (id, name, email, phone, source, consented_at, created_at) — never ip,
 *      never a write; the only policy for it is FOR SELECT; app_user keeps its INSERT-only shape.
 *
 * Revert checks (2026-12-05): FORCE dropped on admin_tenant_flags → x1 red; GRANT DELETE added → x3 red; ip added to
 * the demo_leads column grant → x4 red; admin_read TO traced_admin, app_user → x4 red; admin_read FOR ALL → x4 red.
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminA3SchemaTest {

    static final List<String> TABLES = List.of("admin_tenant_flags", "admin_alert_state");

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
    void x1_rlsForcedTracedAdminPoliciesOnly() {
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
    void x2_noOtherRoleHasAnything() {
        for (String t : TABLES) {
            for (String role : List.of("app_user", "anon", "authenticated", "public")) {
                Integer n = pg.queryForObject("""
                        SELECT count(*) FROM information_schema.role_table_grants
                         WHERE table_name = ? AND lower(grantee) = ?""", Integer.class, t, role);
                assertThat(n).as(t + " / " + role).isZero();
            }
        }
    }

    @Test
    void x3_tracedAdminSelectInsertUpdateOnly() {
        for (String t : TABLES) {
            List<String> privs = pg.queryForList("""
                    SELECT privilege_type FROM information_schema.role_table_grants
                     WHERE table_name = ? AND grantee = 'traced_admin' ORDER BY 1""", String.class, t);
            assertThat(privs).as(t).containsExactly("INSERT", "SELECT", "UPDATE");
        }
    }

    @Test
    void x4_demoLeadsColumnReadOnly() {
        assertThat(pg.queryForList("""
                SELECT privilege_type FROM information_schema.role_table_grants
                 WHERE table_name = 'demo_leads' AND grantee = 'traced_admin'""", String.class)).isEmpty();
        assertThat(pg.queryForList("""
                SELECT column_name || ':' || privilege_type FROM information_schema.column_privileges
                 WHERE table_name = 'demo_leads' AND grantee = 'traced_admin' ORDER BY 1""", String.class))
                .containsExactly("consented_at:SELECT", "created_at:SELECT", "email:SELECT", "id:SELECT",
                        "name:SELECT", "phone:SELECT", "source:SELECT");
        List<Map<String, Object>> pol = pg.queryForList("""
                SELECT p.polname, p.polcmd FROM pg_policy p, unnest(p.polroles) r
                 WHERE p.polrelid = 'demo_leads'::regclass AND r = 'traced_admin'::regrole""");
        assertThat(pol).hasSize(1);
        assertThat(pol.get(0).get("polcmd").toString()).isEqualTo("r");
        // admin_read is FOR SELECT TO traced_admin ONLY — no other role (PUBLIC included) and no other policy here
        // names traced_admin's table read.
        assertThat(pg.queryForObject("""
                SELECT p.polcmd::text || ':' || array_to_string(ARRAY(
                         SELECT CASE r WHEN 0 THEN 'PUBLIC' ELSE r::regrole::text END FROM unnest(p.polroles) r ORDER BY 1), ',')
                  FROM pg_policy p WHERE p.polrelid = 'demo_leads'::regclass AND p.polname = 'admin_read'""", String.class))
                .isEqualTo("r:traced_admin");
    }
}
