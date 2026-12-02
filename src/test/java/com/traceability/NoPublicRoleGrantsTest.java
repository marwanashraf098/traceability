package com.traceability;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A1a (V259, 2026-12-02) — the Supabase roles {@code anon} and {@code authenticated} hold no privilege on
 * any table, sequence or routine in schema public, no explicit grant on the schema, and no default privilege that
 * would hand them a FUTURE object. Traced is JDBC-only and never uses them; on prod (Supabase) they held SELECT on
 * every table through Supabase's default privileges (the Data API is disabled, so unreachable — this closes it for
 * good). Also: no SECURITY DEFINER function is executable by PUBLIC (the three V1 / V3 hatches were, until V259).
 *
 * Testcontainers has no Supabase roles, so the container is shaped like prod BEFORE the migrations: the two roles,
 * an explicit schema USAGE grant, and Supabase's default privileges for the migrating role (ALL on tables, sequences
 * and functions). Then every migration runs, then a future migration is simulated (a new table, sequence, function
 * and procedure) to prove the default privileges are gone too.
 *
 * Note: anon still has USAGE on schema public through PUBLIC (stock PostgreSQL 15+). With no object privilege that
 * only lets it call INVOKER functions, which run with its own (empty) privileges — not revoked from PUBLIC because
 * app_user and every other role rely on it; documented in V259.
 *
 * The seed matches prod's pg_default_acl (read 2026-12-02): postgres's SCHEMA-SCOPED entries in public (anon /
 * authenticated / service_role ALL, app_user arwd + rU) and the same shape in storage, a global postgres entry, and
 * supabase_admin's entries in public / graphql / graphql_public. V259 must clear only anon / authenticated from the
 * migrating role's public + global entries (n4) and leave every other entry exactly as it was (n6).
 *
 * Revert checks (2026-12-02): V259 section 1 removed → n1 / n2 / n3 / n4 / n5 red; ALL ROUTINES → ALL FUNCTIONS → n1 red
 * (the procedure shopify_pii_backfill kept anon's EXECUTE); section 2 removed → n5 red (the three old hatches); the
 * three IN SCHEMA public default-privilege revokes removed → n1 / n2 / n4 red (the future table got anon's grants).
 * Note: the V259 pushed as dc19a6b0 was already GREEN on this prod-shaped seed — its IN SCHEMA revoke ran as the
 * migrating role; prod's R4 failure (3 entries) was postgres's entries in schema storage, counted by a too-broad R4.
 */
@Testcontainers
class NoPublicRoleGrantsTest {

    static final String[] ROLES = {"anon", "authenticated"};

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static JdbcTemplate pg;
    static List<String> defaultAclsBefore;

    /** Every default-ACL entry V259 must NOT change: other schemas, other owners, and the other grantees in public. */
    static List<String> otherDefaultAcls() {
        return pg.queryForList("""
                SELECT pg_get_userbyid(d.defaclrole) || ' ' || coalesce(d.defaclnamespace::regnamespace::text, '(global)')
                       || ' ' || d.defaclobjtype::text || ' ' || a.grantee::regrole::text || '=' || a.privilege_type
                FROM pg_default_acl d, aclexplode(d.defaclacl) a
                WHERE a.grantee <> d.defaclrole   -- the owner's own (implicit) entry vanishes with an emptied row
                  AND NOT (pg_get_userbyid(d.defaclrole) = 'postgres'
                           AND (d.defaclnamespace = 0 OR d.defaclnamespace = 'public'::regnamespace)
                           AND a.grantee::regrole::text IN ('anon', 'authenticated'))
                ORDER BY 1""", String.class);
    }

    @BeforeAll
    static void migrate() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        // Prod's shape (pg_default_acl read 2026-12-02), before any migration runs.
        pg.execute("CREATE ROLE anon NOLOGIN");
        pg.execute("CREATE ROLE authenticated NOLOGIN");
        pg.execute("CREATE ROLE service_role NOLOGIN BYPASSRLS");
        pg.execute("CREATE ROLE app_user LOGIN");   // V1 creates it only when missing
        pg.execute("CREATE ROLE supabase_admin NOLOGIN");
        pg.execute("GRANT USAGE ON SCHEMA public TO anon, authenticated, service_role");
        for (String schema : List.of("storage", "graphql", "graphql_public")) pg.execute("CREATE SCHEMA " + schema);
        // postgres, IN SCHEMA public and IN SCHEMA storage (same shape): the schema-scoped entries prod has.
        for (String schema : List.of("public", "storage")) {
            String in = "ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA " + schema + " ";
            pg.execute(in + "GRANT ALL ON TABLES TO anon, authenticated, service_role");
            pg.execute(in + "GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO app_user");
            pg.execute(in + "GRANT ALL ON SEQUENCES TO anon, authenticated, service_role");
            pg.execute(in + "GRANT SELECT, USAGE ON SEQUENCES TO app_user");
            pg.execute(in + "GRANT EXECUTE ON FUNCTIONS TO anon, authenticated, service_role");
        }
        // postgres, global (not on prod today; V259 must remove it too should it ever appear).
        pg.execute("ALTER DEFAULT PRIVILEGES FOR ROLE postgres GRANT ALL ON TABLES TO anon, authenticated");
        pg.execute("ALTER DEFAULT PRIVILEGES FOR ROLE postgres GRANT ALL ON SEQUENCES TO anon, authenticated");
        // supabase_admin's entries — not the migrating role's, out of reach and out of scope: must stay as they are.
        for (String schema : List.of("public", "graphql", "graphql_public")) {
            String in = "ALTER DEFAULT PRIVILEGES FOR ROLE supabase_admin IN SCHEMA " + schema + " ";
            pg.execute(in + "GRANT ALL ON TABLES TO anon, authenticated, service_role");
            pg.execute(in + "GRANT ALL ON SEQUENCES TO anon, authenticated, service_role");
            pg.execute(in + "GRANT EXECUTE ON FUNCTIONS TO anon, authenticated, service_role");
        }
        defaultAclsBefore = otherDefaultAcls();

        Flyway flyway = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
        flyway.migrate();

        // A future migration (run by the same role): it must hand anon / authenticated nothing.
        pg.execute("CREATE TABLE a1a_future_table (id bigserial PRIMARY KEY)");
        pg.execute("CREATE SEQUENCE a1a_future_seq");
        pg.execute("CREATE FUNCTION a1a_future_fn() RETURNS int LANGUAGE sql AS 'SELECT 1'");
        pg.execute("CREATE PROCEDURE a1a_future_proc() LANGUAGE sql AS 'SELECT 1'");
    }

    @Test
    void n1_noExplicitAclEntryOnAnyTableSequenceOrRoutine() {
        for (String r : ROLES) {
            List<String> rel = pg.queryForList("""
                    SELECT c.relname FROM pg_class c
                    WHERE c.relnamespace = 'public'::regnamespace
                      AND EXISTS (SELECT 1 FROM aclexplode(c.relacl) a WHERE a.grantee = ?::regrole)
                    ORDER BY 1""", String.class, r);
            List<String> fn = pg.queryForList("""
                    SELECT f.oid::regprocedure::text FROM pg_proc f
                    WHERE f.pronamespace = 'public'::regnamespace
                      AND EXISTS (SELECT 1 FROM aclexplode(f.proacl) a WHERE a.grantee = ?::regrole)
                    ORDER BY 1""", String.class, r);
            assertThat(rel).as(r + ": tables / views / sequences with a grant").isEmpty();
            assertThat(fn).as(r + ": functions / procedures with a grant").isEmpty();
        }
    }

    @Test
    void n2_noEffectiveTableOrSequencePrivilege() {
        for (String r : ROLES) {
            Integer tables = pg.queryForObject("""
                    SELECT count(*) FROM pg_class c
                    WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                      AND (has_table_privilege(?, c.oid, 'SELECT') OR has_table_privilege(?, c.oid, 'INSERT')
                        OR has_table_privilege(?, c.oid, 'UPDATE') OR has_table_privilege(?, c.oid, 'DELETE')
                        OR has_table_privilege(?, c.oid, 'TRUNCATE') OR has_table_privilege(?, c.oid, 'REFERENCES')
                        OR has_table_privilege(?, c.oid, 'TRIGGER'))""", Integer.class, r, r, r, r, r, r, r);
            Integer seqs = pg.queryForObject("""
                    SELECT count(*) FROM pg_class c
                    WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'S'
                      AND (has_sequence_privilege(?, c.oid, 'USAGE') OR has_sequence_privilege(?, c.oid, 'SELECT')
                        OR has_sequence_privilege(?, c.oid, 'UPDATE'))""", Integer.class, r, r, r);
            assertThat(tables).as(r + ": tables with any privilege").isZero();
            assertThat(seqs).as(r + ": sequences with any privilege").isZero();
        }
    }

    @Test
    void n3_noExplicitGrantOnTheSchema() {
        for (String r : ROLES) {
            Boolean explicit = pg.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_namespace n, aclexplode(n.nspacl) a
                                   WHERE n.nspname = 'public' AND a.grantee = ?::regrole)""", Boolean.class, r);
            assertThat(explicit).as(r + ": explicit grant on schema public").isFalse();
            assertThat(pg.queryForObject("SELECT has_schema_privilege(?, 'public', 'CREATE')", Boolean.class, r))
                    .as(r + ": CREATE on schema public").isFalse();
        }
    }

    @Test
    void n4_noDefaultPrivilegeOfTheMigratingRoleForFutureObjects() {
        for (String r : ROLES) {
            // The migrating role's (postgres) entries in schema public and global — prod had them IN SCHEMA public.
            List<String> left = pg.queryForList("""
                    SELECT coalesce(d.defaclnamespace::regnamespace::text, '(global)') || ' ' || d.defaclobjtype::text
                    FROM pg_default_acl d, aclexplode(d.defaclacl) a
                    WHERE d.defaclrole = 'postgres'::regrole
                      AND (d.defaclnamespace = 0 OR d.defaclnamespace = 'public'::regnamespace)
                      AND a.grantee = ?::regrole ORDER BY 1""", String.class, r);
            assertThat(left).as(r + ": default privileges of the migrating role (public / global)").isEmpty();
            for (String obj : List.of("a1a_future_table", "a1a_future_seq")) {
                assertThat(pg.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_class c, aclexplode(c.relacl) a
                                       WHERE c.relname = ? AND a.grantee = ?::regrole)""", Boolean.class, obj, r))
                        .as(r + " on future " + obj).isFalse();
            }
            for (String fn : List.of("a1a_future_fn()", "a1a_future_proc()")) {
                assertThat(pg.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM aclexplode((SELECT proacl FROM pg_proc WHERE oid = ?::regprocedure)) a
                                       WHERE a.grantee = ?::regrole)""", Boolean.class, fn, r))
                        .as(r + " on future " + fn).isFalse();
            }
        }
    }

    @Test
    void n6_otherDefaultPrivilegesAreUntouched() {
        // app_user's and service_role's entries in public, postgres's in storage, supabase_admin's everywhere.
        assertThat(defaultAclsBefore).as("seed sanity").isNotEmpty()
                .anyMatch(e -> e.startsWith("postgres public r app_user=INSERT"))
                .anyMatch(e -> e.startsWith("postgres public S app_user=USAGE"))
                .anyMatch(e -> e.startsWith("postgres public r service_role="))
                .anyMatch(e -> e.startsWith("postgres storage r anon="))
                .anyMatch(e -> e.startsWith("supabase_admin public r anon="));
        assertThat(otherDefaultAcls()).containsExactlyElementsOf(defaultAclsBefore);
        // and the future table really did get app_user's / service_role's privileges from them
        assertThat(pg.queryForObject("SELECT has_table_privilege('app_user', 'a1a_future_table', 'INSERT')", Boolean.class)).isTrue();
        assertThat(pg.queryForObject("SELECT has_table_privilege('service_role', 'a1a_future_table', 'SELECT')", Boolean.class)).isTrue();
    }

    @Test
    void n5_noSecurityDefinerFunctionIsExecutableByPublicOrTheSupabaseRoles() {
        List<String> byPublic = pg.queryForList("""
                SELECT f.oid::regprocedure::text FROM pg_proc f
                WHERE f.pronamespace = 'public'::regnamespace AND f.prosecdef
                  AND (f.proacl IS NULL OR EXISTS (SELECT 1 FROM aclexplode(f.proacl) a WHERE a.grantee = 0))
                ORDER BY 1""", String.class);
        assertThat(byPublic).as("SECURITY DEFINER functions executable by PUBLIC").isEmpty();
        for (String r : ROLES) {
            List<String> exec = pg.queryForList("""
                    SELECT f.oid::regprocedure::text FROM pg_proc f
                    WHERE f.pronamespace = 'public'::regnamespace AND f.prosecdef
                      AND has_function_privilege(?, f.oid, 'EXECUTE')
                    ORDER BY 1""", String.class, r);
            assertThat(exec).as(r + ": SECURITY DEFINER functions it may execute").isEmpty();
        }
        // app_user keeps EXECUTE on the three old hatches (sign-in, shop → tenant, refresh).
        for (String fn : List.of("auth_lookup_user(text)", "resolve_tenant_by_shop_domain(text)", "lookup_refresh_token(text)")) {
            assertThat(pg.queryForObject("SELECT has_function_privilege('app_user', ?::regprocedure, 'EXECUTE')",
                    Boolean.class, fn)).as("app_user EXECUTE " + fn).isTrue();
        }
    }
}
