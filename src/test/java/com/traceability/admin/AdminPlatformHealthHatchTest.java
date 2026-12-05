package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Super admin A3b — escape hatch #19 {@code admin_platform_health()} (V283).
 *
 *   h1 shape of the function: SECURITY DEFINER, STABLE, search_path pinned to pg_catalog, public, owned by a BYPASSRLS /
 *      superuser role.
 *   h2 grants: EXECUTE held by traced_admin ONLY — not PUBLIC, app_user, anon or authenticated; app_user's call → 42501.
 *   h3 the result has no key outside the allowlist (top level, jobrunr, statements entries, top_failing entries); the
 *      JobRunr table absent → "jobrunr" is null, not an error; pg_stat_statements not installed → "statements" null.
 *   h4 counts by state, FAILED in 15 min / 1 h / 24 h, top failing signatures as class.method with the argument list
 *      cut, heartbeat age — correct from a Cairo session (JobRunr stores UTC wall time); a job's arguments never come
 *      out (jobAsJson unread).
 *   h5 traced_admin (LOGIN given as ops does) can call it.
 *   h7 with the JobRunr tables present the "jobrunr" part is non-null — empty: servers 0, no states; with 2 servers and
 *      jobs in 3 states: the server count and every state's count.
 *
 * Revert checks (2026-12-05): GRANT EXECUTE … TO app_user added → h2 red; split_part on '(' removed → h4 red; the
 * to_regclass guard removed → h3 red (error instead of null); now() instead of now() AT TIME ZONE 'UTC' → h4 red; a 'query_text' key of pg_stat_activity added → h3 red; the JobRunr part's guard
 * turned off (IF false — the part always null) → h7 red; jobs_by_state grouped wrongly (count(DISTINCT state)) → h7 red;
 * servers capped at 1 → h7 red.
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminPlatformHealthHatchTest {

    static final Set<String> TOP = Set.of("db_size_bytes", "max_connections", "connections_by_state",
            "longest_active_query_seconds", "oldest_idle_in_transaction_seconds", "statements", "jobrunr");
    static final Set<String> JOBRUNR = Set.of("servers", "newest_heartbeat_age_seconds", "jobs_by_state",
            "failed_last_15m", "failed_last_1h", "failed_last_24h", "top_failing");
    static final Set<String> STATEMENT = Set.of("queryid", "calls", "mean_ms", "total_ms", "query");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static JdbcTemplate pg;
    static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll
    static void migrate() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("CREATE ROLE anon NOLOGIN");
        pg.execute("CREATE ROLE authenticated NOLOGIN");
        pg.execute("CREATE ROLE app_user LOGIN PASSWORD 'apppw'");
        FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD 'adminpw'");
    }

    static JsonNode call() throws Exception {
        return JSON.readTree(pg.queryForObject("SELECT admin_platform_health()::text", String.class));
    }

    static void onlyAllowedKeys(JsonNode n, Set<String> allowed, String where) {
        List<String> keys = new ArrayList<>();
        n.fieldNames().forEachRemaining(keys::add);
        assertThat(allowed).as(where).containsAll(keys);
    }

    @Test
    void h1_functionShape() {
        Map<String, Object> f = pg.queryForMap("""
                SELECT p.prosecdef, p.provolatile::text AS vol, array_to_string(p.proconfig, ',') AS cfg,
                       (SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE oid = p.proowner) AS owner_bypass
                  FROM pg_proc p WHERE p.proname = 'admin_platform_health'""");
        assertThat(f).containsEntry("prosecdef", true).containsEntry("vol", "s").containsEntry("owner_bypass", true);
        assertThat((String) f.get("cfg")).isEqualTo("search_path=pg_catalog, public");
    }

    @Test
    void h2_executeTracedAdminOnly() throws Exception {
        List<String> grantees = pg.queryForList("""
                SELECT DISTINCT grantee::regrole::text FROM pg_proc p, aclexplode(p.proacl) a
                 WHERE p.proname = 'admin_platform_health' AND a.privilege_type = 'EXECUTE'
                   AND a.grantee <> p.proowner""", String.class);
        assertThat(grantees).containsExactly("traced_admin");
        Boolean publicExec = pg.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM pg_proc p, aclexplode(p.proacl) a
                                WHERE p.proname = 'admin_platform_health' AND a.grantee = 0)""", Boolean.class);
        assertThat(publicExec).isFalse();
        for (String r : List.of("app_user", "anon", "authenticated")) {
            assertThat(pg.queryForObject("SELECT has_function_privilege(?, 'admin_platform_health()', 'EXECUTE')",
                    Boolean.class, r)).as(r).isFalse();
        }
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "apppw")) {
            assertThatThrownBy(() -> c.createStatement().executeQuery("SELECT admin_platform_health()"))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        }
    }

    @Test
    void h3_allowlistedKeys_missingPartsAreNull() throws Exception {
        JsonNode r = call();
        onlyAllowedKeys(r, TOP, "top level");
        assertThat(r.get("statements").isNull()).isTrue(); // pg_stat_statements isn't installed in the test image
        assertThat(r.get("db_size_bytes").asLong()).isPositive();
        assertThat(r.get("max_connections").asInt()).isPositive();
        assertThat(r.get("connections_by_state").isObject()).isTrue();
        assertThat(r.toString()).doesNotContain("SELECT admin_platform_health");
        onlyAllowedKeys(r.get("jobrunr"), JOBRUNR, "jobrunr");

        pg.execute("ALTER TABLE jobrunr_jobs RENAME TO jobrunr_jobs_away");
        try {
            JsonNode gone = call();
            assertThat(gone.get("jobrunr").isNull()).isTrue();
            assertThat(gone.get("max_connections").asInt()).isPositive();
        } finally {
            pg.execute("ALTER TABLE jobrunr_jobs_away RENAME TO jobrunr_jobs");
        }
    }

    @Test
    void h4_jobrunrAggregates_utcWallTime() throws Exception {
        // JobRunr writes UTC wall time into `timestamp` columns; the session here is Cairo (UTC+2) like the app's JVM.
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres")) {
            var st = c.createStatement();
            st.execute("SET TIME ZONE 'Africa/Cairo'");
            st.executeUpdate("""
                    INSERT INTO jobrunr_backgroundjobservers (id, workerPoolSize, pollIntervalInSeconds, firstHeartbeat,
                        lastHeartbeat, running, systemTotalMemory, systemFreeMemory, systemCpuLoad, processMaxMemory,
                        processFreeMemory, processAllocatedMemory, processCpuLoad)
                    VALUES ('srv-1', 4, 15, now() AT TIME ZONE 'UTC', (now() AT TIME ZONE 'UTC') - interval '30 seconds',
                            1, 1, 1, 0.1, 1, 1, 1, 0.1)""");
            String sig = "com.traceability.inventory.FooJob.run(java.util.UUID,java.lang.String)";
            String secret = "{\"jobDetails\":{\"jobParameters\":[{\"object\":\"0105555123\"}]}}";
            String ins = "INSERT INTO jobrunr_jobs (id, version, jobAsJson, jobSignature, state, createdAt, updatedAt) "
                    + "VALUES (gen_random_uuid()::text, 1, '" + secret + "', '%s', '%s', now() AT TIME ZONE 'UTC', "
                    + "(now() AT TIME ZONE 'UTC') - interval '%s')";
            for (int i = 0; i < 3; i++) st.executeUpdate(ins.formatted(sig, "FAILED", "5 minutes"));
            st.executeUpdate(ins.formatted("com.x.BarJob.go()", "FAILED", "90 minutes"));
            st.executeUpdate(ins.formatted("com.x.OldJob.go()", "FAILED", "3 days"));
            st.executeUpdate(ins.formatted("com.x.OkJob.go()", "SUCCEEDED", "1 minute"));

            var rs = st.executeQuery("SELECT admin_platform_health()::text");
            rs.next();
            JsonNode r = JSON.readTree(rs.getString(1));
            onlyAllowedKeys(r, TOP, "top level");
            JsonNode j = r.get("jobrunr");
            onlyAllowedKeys(j, JOBRUNR, "jobrunr");
            assertThat(j.get("servers").asInt()).isEqualTo(1);
            assertThat(j.get("newest_heartbeat_age_seconds").asInt()).isBetween(29, 120);
            assertThat(j.get("jobs_by_state").get("FAILED").asInt()).isEqualTo(5);
            assertThat(j.get("jobs_by_state").get("SUCCEEDED").asInt()).isEqualTo(1);
            assertThat(j.get("failed_last_15m").asInt()).isEqualTo(3);
            assertThat(j.get("failed_last_1h").asInt()).isEqualTo(3);
            assertThat(j.get("failed_last_24h").asInt()).isEqualTo(4);
            JsonNode top = j.get("top_failing");
            assertThat(top.size()).isEqualTo(2);
            assertThat(top.get(0).get("signature").asText()).isEqualTo("com.traceability.inventory.FooJob.run");
            assertThat(top.get(0).get("count").asInt()).isEqualTo(3);
            assertThat(top.get(1).get("signature").asText()).isEqualTo("com.x.BarJob.go");
            for (JsonNode t : top) onlyAllowedKeys(t, Set.of("signature", "count"), "top_failing");
            assertThat(j.toString()).doesNotContain("0105555123").doesNotContain("java.util.UUID").doesNotContain("(");
        } finally {
            pg.update("DELETE FROM jobrunr_jobs");
            pg.update("DELETE FROM jobrunr_backgroundjobservers");
        }
    }

    @Test
    void h5_tracedAdminCanCall() throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "traced_admin", "adminpw")) {
            var rs = c.createStatement().executeQuery("SELECT admin_platform_health()::text");
            rs.next();
            JsonNode r = JSON.readTree(rs.getString(1));
            onlyAllowedKeys(r, TOP, "as traced_admin");
            assertThat(r.get("connections_by_state").size()).isPositive();
        }
    }

    @Test
    void h7_jobrunrTablesPresent_partIsNonNull_withServerAndStateCounts() throws Exception {
        // The JobRunr tables exist here (V18). Empty: the part is still an object (not null) with zero counts.
        assertThat(pg.queryForObject("SELECT to_regclass('public.jobrunr_jobs') IS NOT NULL "
                + "AND to_regclass('public.jobrunr_backgroundjobservers') IS NOT NULL", Boolean.class)).isTrue();
        JsonNode empty = call().get("jobrunr");
        assertThat(empty).isNotNull();
        assertThat(empty.isObject()).as("jobrunr part with the tables present").isTrue();
        assertThat(empty.get("servers").asInt()).isZero();
        assertThat(empty.get("jobs_by_state").isObject()).isTrue();
        assertThat(empty.get("jobs_by_state").size()).isZero();

        try {
            pg.update("""
                    INSERT INTO jobrunr_backgroundjobservers (id, workerPoolSize, pollIntervalInSeconds, firstHeartbeat,
                        lastHeartbeat, running, systemTotalMemory, systemFreeMemory, systemCpuLoad, processMaxMemory,
                        processFreeMemory, processAllocatedMemory, processCpuLoad)
                    VALUES ('srv-a', 4, 15, now() AT TIME ZONE 'UTC', now() AT TIME ZONE 'UTC', 1, 1, 1, 0.1, 1, 1, 1, 0.1),
                           ('srv-b', 4, 15, now() AT TIME ZONE 'UTC', now() AT TIME ZONE 'UTC', 1, 1, 1, 0.1, 1, 1, 1, 0.1)""");
            String ins = "INSERT INTO jobrunr_jobs (id, version, jobAsJson, jobSignature, state, createdAt, updatedAt) "
                    + "VALUES (gen_random_uuid()::text, 1, '{}', 'com.x.Job.run()', ?, now() AT TIME ZONE 'UTC', now() AT TIME ZONE 'UTC')";
            for (String state : List.of("ENQUEUED", "ENQUEUED", "PROCESSING", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED")) {
                pg.update(ins, state);
            }
            JsonNode j = call().get("jobrunr");
            assertThat(j.isObject()).isTrue();
            assertThat(j.get("servers").asInt()).isEqualTo(2);
            JsonNode byState = j.get("jobs_by_state");
            assertThat(byState.get("ENQUEUED").asInt()).isEqualTo(2);
            assertThat(byState.get("PROCESSING").asInt()).isEqualTo(1);
            assertThat(byState.get("SUCCEEDED").asInt()).isEqualTo(3);
            assertThat(byState.size()).isEqualTo(3);
            assertThat(j.get("newest_heartbeat_age_seconds").isNumber()).isTrue();
        } finally {
            pg.update("DELETE FROM jobrunr_jobs");
            pg.update("DELETE FROM jobrunr_backgroundjobservers");
        }
    }

    @Test
    void h6_statementsEntriesAllowlisted_whenTheExtensionExists() throws Exception {
        // pg_stat_statements needs shared_preload_libraries, which the test image doesn't set: statements stay null.
        // The entry shape is pinned here for the day it runs somewhere that has it.
        JsonNode s = call().get("statements");
        if (s != null && s.isArray()) for (JsonNode e : s) onlyAllowedKeys(e, STATEMENT, "statement");
    }
}
