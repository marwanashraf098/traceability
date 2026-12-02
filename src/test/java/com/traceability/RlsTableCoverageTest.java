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
import java.util.Map;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A1a (V259, 2026-12-02) — EVERY table in schema public has row-level security ENABLED and FORCED, unless
 * it is in {@link #NO_RLS} with a reason. Before V259 nothing checked this (MigrationSmokeTest only checks a hand-kept
 * list of tenant tables), and prod had 15 tables with RLS off plus 3 with RLS on but not forced.
 *
 * A new table therefore needs {@code ENABLE} + {@code FORCE ROW LEVEL SECURITY} and a policy in its own migration —
 * or an entry here with a reason a reviewer agrees with. Views must be {@code security_invoker} (so the caller's RLS
 * applies) unless listed in {@link #DEFINER_VIEWS}.
 *
 * Revert check (2026-12-02): a throwaway migration creating a table without RLS → t1 red naming it; restored → green.
 */
@Testcontainers
class RlsTableCoverageTest {

    /** Tables allowed without RLS — infrastructure read and written only on the owner pool, never by app_user. */
    static final Map<String, String> NO_RLS = Map.of(
        "flyway_schema_history",        "Flyway's own history; owner only (app_user: SELECT, no DML since V259)",
        "jobrunr_jobs",                 "JobRunr storage on the owner pool (JobRunrConfig); app_user: nothing since V259",
        "jobrunr_recurring_jobs",       "JobRunr storage on the owner pool; app_user: nothing since V259",
        "jobrunr_backgroundjobservers", "JobRunr storage on the owner pool; app_user: nothing since V259",
        "jobrunr_metadata",             "JobRunr storage on the owner pool; app_user: nothing since V259",
        "jobrunr_migrations",           "JobRunr storage on the owner pool; app_user: nothing since V259");

    /** Views allowed without security_invoker. */
    static final Map<String, String> DEFINER_VIEWS = Map.of(
        "jobrunr_jobs_stats", "JobRunr's stats view over jobrunr_jobs; owner pool only, app_user has no grant (V259)");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static JdbcTemplate pg;

    @BeforeAll
    static void migrate() {
        Flyway flyway = FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
        flyway.migrate();
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @Test
    void t1_everyPublicTableHasRlsEnabledAndForced_orIsAllowlisted() {
        List<String> missing = pg.queryForList("""
                SELECT c.relname || CASE WHEN NOT c.relrowsecurity THEN ' (RLS off)' ELSE ' (RLS not forced)' END
                FROM pg_class c
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
                  AND NOT (c.relrowsecurity AND c.relforcerowsecurity)
                  AND c.relname <> ALL (?)
                ORDER BY 1""", String.class, (Object) NO_RLS.keySet().toArray(new String[0]));
        assertThat(missing)
                .as("every public table needs ENABLE + FORCE ROW LEVEL SECURITY (or an entry in NO_RLS with a reason)")
                .isEmpty();
    }

    @Test
    void t2_everyRlsTableHasAtLeastOnePolicy() {
        // ENABLE without any policy silently hides every row from app_user — always a mistake here.
        List<String> noPolicy = pg.queryForList("""
                SELECT c.relname FROM pg_class c
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p') AND c.relrowsecurity
                  AND NOT EXISTS (SELECT 1 FROM pg_policy p WHERE p.polrelid = c.oid)
                ORDER BY 1""", String.class);
        assertThat(noPolicy).as("RLS tables with no policy").isEmpty();
    }

    @Test
    void t3_allowlistIsCurrent() {
        // The allowlist must not outlive its tables or hide a table that now has RLS (keep it exact).
        TreeSet<String> stillWithoutRls = new TreeSet<>(pg.queryForList("""
                SELECT c.relname FROM pg_class c
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
                  AND NOT (c.relrowsecurity AND c.relforcerowsecurity)""", String.class));
        assertThat(stillWithoutRls).as("tables without RLS + FORCE").containsExactlyInAnyOrderElementsOf(NO_RLS.keySet());
    }

    @Test
    void t4_everyViewIsSecurityInvoker_orIsAllowlisted() {
        List<String> definerViews = pg.queryForList("""
                SELECT c.relname FROM pg_class c
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('v', 'm')
                  AND NOT coalesce('security_invoker=true' = ANY (c.reloptions), false)
                  AND c.relname <> ALL (?)
                ORDER BY 1""", String.class, (Object) DEFINER_VIEWS.keySet().toArray(new String[0]));
        assertThat(definerViews).as("views must be security_invoker (or allowlisted in DEFINER_VIEWS)").isEmpty();
    }
}
