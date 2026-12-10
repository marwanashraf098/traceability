package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.FlywayTestSupport;
import com.traceability.TestPostgres;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Super admin A4a — escape hatch #20 {@code admin_purge_preview} / {@code admin_purge_execute} (V292), run the way the
 * panel runs it: drafts / confirmations written by traced_admin, the hatch called by traced_admin.
 *
 *   h1 shape: both SECURITY DEFINER, search_path pinned, owned by a BYPASSRLS role; EXECUTE traced_admin only
 *      (PUBLIC / app_user / anon / authenticated none, app_user's call 42501); ops_backup unreachable for both roles.
 *   h2 refusals: unknown run, unconfirmed (draft), already executed, wrong kind, wrong tenant, confirmed > 10 min ago.
 *   h3 the step-up comes from the session row: > 5 minutes old, another passkey, a removed passkey, a revoked
 *      session → A4A_STEP_UP_REQUIRED.
 *   h4 the data changed after the dry run → A4A_DRY_RUN_CHANGED, nothing changed.
 *   h5 a failing release check blocks it (Shopify still connected; signed out less than 30 minutes ago).
 *   h6 sign out: sessions / pairings revoked, users off, Bosta disconnected.
 *   h7 purge: zero rows of the tenant in every tenant table (+ tenants, pending links); every other tenant's and
 *      every global table's counts unchanged; the backup holds exactly the tenant's rows and no secret column; the
 *      trial claim survives as a tombstone (or not, when released).
 *   h8 a failure mid-way (a delete refused half-way through) rolls everything back: rows intact, no backup, run still
 *      'confirmed', no tombstone — the purge is ONE transaction.
 *   h9 billing_events (D2): a marker alone, a marker naming another tenant's executing purge, a marker naming a run
 *      that isn't executing → DELETE refused; UPDATE / TRUNCATE always refused.
 *   h10 admin_action_runs guard: traced_admin can't execute, record a result, insert a non-draft, change what a run is
 *      or leave an ended state.
 *   h11 coverage: admin_purge_tables() + the kept tables = every public table with a tenant_id.
 */
@Testcontainers
class AdminPurgeHatchTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static JdbcTemplate pg;
    static JdbcTemplate admin;
    static final ObjectMapper JSON = new ObjectMapper();
    static String seedSql;

    UUID adminId;
    UUID sessionId;
    byte[] cred;

    @BeforeAll
    static void migrate() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("CREATE ROLE anon NOLOGIN");
        pg.execute("CREATE ROLE authenticated NOLOGIN");
        pg.execute("CREATE ROLE app_user LOGIN PASSWORD 'apppw'");
        FlywayTestSupport.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD 'adminpw'");
        admin = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "traced_admin", "adminpw"));
        seedSql = new String(new ClassPathResource("admin/purge-seed.sql").getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
    }

    @BeforeEach
    void founder() {
        adminId = UUID.randomUUID();
        cred = adminId.toString().getBytes(StandardCharsets.UTF_8);
        sessionId = UUID.randomUUID();
        byte[] handle = new byte[32];
        handle[0] = (byte) adminId.getMostSignificantBits();
        handle[1] = (byte) adminId.getLeastSignificantBits();
        System.arraycopy(adminId.toString().getBytes(StandardCharsets.UTF_8), 0, handle, 2, 30);
        pg.update("INSERT INTO admin_users (id, email, webauthn_user_handle) VALUES (?, ?, ?)", adminId,
                "f-" + adminId + "@x.test", handle);
        pg.update("INSERT INTO admin_webauthn_credentials (admin_user_id, credential_id, public_key_cose, nickname) "
                + "VALUES (?, ?, '\\x00', 'k')", adminId, cred);
        pg.update("""
                INSERT INTO admin_sessions (id, token_hash, admin_user_id, stage, absolute_expires_at, step_up_at,
                                            step_up_credential_id)
                VALUES (?, decode(md5(?::text) || md5(?::text), 'hex'), ?, 'full', now() + interval '1 hour', now(), ?)""",
                sessionId, sessionId, adminId, adminId, cred);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────

    static UUID seed(String suffix) {
        UUID t = UUID.randomUUID();
        for (String stmt : seedSql.replace("{T}", t.toString()).replace("{S}", suffix).split(";\\s*\\n")) {
            if (!stmt.isBlank()) pg.execute(stmt);
        }
        return t;
    }

    /** A draft the way AdminActionRuns writes it (hash from the hatch's own preview, in SQL). */
    UUID draft(String kind, UUID tenant, String params) {
        return admin.queryForObject("""
                INSERT INTO admin_action_runs (kind, tenant_id, tenant_label, params, created_by, dry_run, dry_run_hash)
                SELECT ?, ?, coalesce(p -> 'tenant' ->> 'name', '?'), ?::jsonb, ?, p,
                       encode(sha256(convert_to(p::text, 'UTF8')), 'hex')
                  FROM admin_purge_preview(?, ?) p RETURNING id""", UUID.class,
                kind, tenant, params, adminId, tenant, kind);
    }

    void confirm(UUID run) {
        assertThat(admin.update("""
                UPDATE admin_action_runs SET status = 'confirmed', confirmed_by = ?, confirmed_at = now(),
                       confirm_session_id = ?, confirm_credential_id = ? WHERE id = ? AND status = 'draft'""",
                adminId, sessionId, cred, run)).isEqualTo(1);
    }

    static JsonNode exec(UUID run, UUID tenant, String kind) throws Exception {
        return JSON.readTree(admin.queryForObject("SELECT admin_purge_execute(?, ?, ?)::text", String.class,
                run, tenant, kind));
    }

    static void refused(UUID run, UUID tenant, String kind, String code) {
        assertThatThrownBy(() -> exec(run, tenant, kind)).hasMessageContaining(code);
    }

    /** A done sign-out, aged past the 30-minute wait. */
    void signedOut(UUID tenant) throws Exception {
        UUID so = draft("sign_out", tenant, "{}");
        confirm(so);
        exec(so, tenant, "sign_out");
        pg.update("UPDATE admin_action_runs SET executed_at = now() - interval '31 minutes' WHERE id = ?", so);
    }

    static String status(UUID run) {
        return pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?", String.class, run);
    }

    static List<String> tenantTables() {
        return pg.queryForList("""
                SELECT c.relname::text FROM pg_class c JOIN pg_attribute a
                    ON a.attrelid = c.oid AND a.attname = 'tenant_id' AND NOT a.attisdropped
                 WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p') ORDER BY 1""", String.class);
    }

    static long rowsOf(UUID tenant) {
        long n = 0;
        for (String t : tenantTables()) {
            if (t.equals("admin_action_runs")) continue;   // kept on purpose: the run records the purge itself
            n += pg.queryForObject("SELECT count(*) FROM " + t + " WHERE tenant_id = ?", Long.class, tenant);
        }
        n += pg.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Long.class, tenant);
        return n;
    }

    /** Every table's count of rows that aren't {@code tenant}'s (admin bookkeeping and JobRunr left out). */
    static Map<String, Long> everythingBut(UUID tenant) {
        Map<String, Long> out = new TreeMap<>();
        List<String> scoped = tenantTables();
        for (String t : pg.queryForList("""
                SELECT relname::text FROM pg_class WHERE relnamespace = 'public'::regnamespace AND relkind = 'r'
                   AND relname NOT LIKE 'jobrunr%' AND relname NOT IN ('admin_action_runs',
                       'billing_trial_claim_tombstones', 'flyway_schema_history') ORDER BY 1""", String.class)) {
            String where = scoped.contains(t) ? " WHERE tenant_id IS DISTINCT FROM '" + tenant + "'"
                    : t.equals("tenants") ? " WHERE id <> '" + tenant + "'" : "";
            out.put(t, pg.queryForObject("SELECT count(*) FROM " + t + where, Long.class));
        }
        return out;
    }

    /** 42501, whatever Spring wraps it in. */
    static void denied(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).satisfies(e -> assertThat(
                org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e).getMessage())
                .contains("permission denied"));
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void h1_shapeGrantsAndBackupIsolation() {
        for (String f : List.of("admin_purge_preview", "admin_purge_execute")) {
            Map<String, Object> r = pg.queryForMap("""
                    SELECT p.prosecdef, array_to_string(p.proconfig, ',') AS cfg,
                           (SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE oid = p.proowner) AS owner_bypass
                      FROM pg_proc p WHERE p.proname = ?""", f);
            assertThat(r).as(f).containsEntry("prosecdef", true).containsEntry("owner_bypass", true)
                    .containsEntry("cfg", "search_path=pg_catalog, public");
            List<String> grantees = pg.queryForList("""
                    SELECT DISTINCT a.grantee::regrole::text FROM pg_proc p, aclexplode(p.proacl) a
                     WHERE p.proname = ? AND a.privilege_type = 'EXECUTE' AND a.grantee <> p.proowner""", String.class, f);
            assertThat(grantees).as(f).containsExactly("traced_admin");
        }
        for (String role : List.of("app_user", "anon", "authenticated", "public")) {
            assertThat(pg.queryForObject("SELECT has_function_privilege(?, 'admin_purge_execute(uuid,uuid,text)', 'EXECUTE')",
                    Boolean.class, role)).as(role).isFalse();
            assertThat(pg.queryForObject("SELECT has_function_privilege(?, 'admin_purge_preview(uuid,text)', 'EXECUTE')",
                    Boolean.class, role)).as(role).isFalse();
        }
        JdbcTemplate app = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "apppw"));
        denied(() -> app.queryForObject("SELECT admin_purge_preview(gen_random_uuid(), 'purge')::text", String.class));
        denied(() -> app.queryForObject(
                "SELECT admin_purge_execute(gen_random_uuid(), gen_random_uuid(), 'purge')::text", String.class));
        for (String role : List.of("app_user", "traced_admin")) {
            assertThat(pg.queryForObject("SELECT has_schema_privilege(?, 'ops_backup', 'USAGE')", Boolean.class, role))
                    .as(role).isFalse();
            assertThat(pg.queryForObject("SELECT has_table_privilege(?, 'ops_backup.tenant_purge_rows', 'SELECT')",
                    Boolean.class, role)).as(role).isFalse();
        }
        denied(() -> admin.queryForObject("SELECT count(*) FROM ops_backup.tenant_purge_rows", Long.class));
    }

    @Test
    void h2_runRefusals() throws Exception {
        UUID t = seed("h2");
        UUID other = seed("h2o");
        refused(UUID.randomUUID(), t, "sign_out", "A4A_RUN_NOT_FOUND");
        UUID run = draft("sign_out", t, "{}");
        refused(run, t, "sign_out", "A4A_RUN_NOT_CONFIRMED");          // a draft
        confirm(run);
        refused(run, t, "purge", "A4A_WRONG_KIND");
        refused(run, other, "sign_out", "A4A_WRONG_TENANT");
        pg.update("UPDATE admin_action_runs SET confirmed_at = now() - interval '11 minutes' WHERE id = ?", run);
        refused(run, t, "sign_out", "A4A_RUN_EXPIRED");
        pg.update("UPDATE admin_action_runs SET confirmed_at = now() WHERE id = ?", run);
        exec(run, t, "sign_out");
        assertThat(status(run)).isEqualTo("done");
        refused(run, t, "sign_out", "A4A_RUN_NOT_CONFIRMED");          // already executed
    }

    @Test
    void h3_stepUpFromTheSessionRow() throws Exception {
        UUID t = seed("h3");
        UUID run = draft("sign_out", t, "{}");
        confirm(run);
        pg.update("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE id = ?", sessionId);
        refused(run, t, "sign_out", "A4A_STEP_UP_REQUIRED");
        pg.update("UPDATE admin_sessions SET step_up_at = now(), step_up_credential_id = '\\x09' WHERE id = ?", sessionId);
        refused(run, t, "sign_out", "A4A_STEP_UP_REQUIRED");          // another passkey than the confirmation's
        pg.update("UPDATE admin_sessions SET step_up_credential_id = ? WHERE id = ?", cred, sessionId);
        pg.update("UPDATE admin_webauthn_credentials SET removed_at = now() WHERE admin_user_id = ?", adminId);
        refused(run, t, "sign_out", "A4A_STEP_UP_REQUIRED");          // passkey removed since
        pg.update("UPDATE admin_webauthn_credentials SET removed_at = NULL WHERE admin_user_id = ?", adminId);
        pg.update("UPDATE admin_sessions SET revoked_at = now() WHERE id = ?", sessionId);
        refused(run, t, "sign_out", "A4A_STEP_UP_REQUIRED");          // session revoked
        pg.update("UPDATE admin_sessions SET revoked_at = NULL WHERE id = ?", sessionId);
        exec(run, t, "sign_out");
        assertThat(status(run)).isEqualTo("done");
    }

    @Test
    void h4_dataChangedAfterTheDryRun() throws Exception {
        UUID t = seed("h4");
        signedOut(t);
        UUID run = draft("purge", t, "{}");
        confirm(run);
        pg.update("INSERT INTO audit_log (tenant_id, action) VALUES (?, 'late')", t);
        long before = rowsOf(t);
        refused(run, t, "purge", "A4A_DRY_RUN_CHANGED");
        assertThat(rowsOf(t)).isEqualTo(before);
        assertThat(status(run)).isEqualTo("confirmed");
    }

    @Test
    void h5_failingReleaseCheckBlocks() throws Exception {
        UUID t = seed("h5");
        // Signed out less than 30 minutes ago.
        UUID so = draft("sign_out", t, "{}");
        confirm(so);
        exec(so, t, "sign_out");
        UUID run = draft("purge", t, "{}");
        confirm(run);
        refused(run, t, "purge", "A4A_RELEASE_CHECK_FAILED:signed_out");
        admin.update("UPDATE admin_action_runs SET status = 'cancelled', ended_at = now() WHERE id = ?", run);
        // Past the wait, but the Shopify app is installed again.
        pg.update("UPDATE admin_action_runs SET executed_at = now() - interval '31 minutes' WHERE id = ?", so);
        pg.update("UPDATE stores SET status = 'connected', disconnect_reason = NULL, disconnected_at = NULL WHERE tenant_id = ?", t);
        UUID run2 = draft("purge", t, "{}");
        confirm(run2);
        long before = rowsOf(t);
        refused(run2, t, "purge", "A4A_RELEASE_CHECK_FAILED:shopify_uninstalled");
        assertThat(rowsOf(t)).isEqualTo(before);
    }

    @Test
    void h6_signOut() throws Exception {
        UUID t = seed("h6");
        pg.update("INSERT INTO courier_accounts (tenant_id, status) VALUES (?, 'active')", t);
        UUID run = draft("sign_out", t, "{}");
        confirm(run);
        JsonNode r = exec(run, t, "sign_out");
        assertThat(r.get("sessions_revoked").asInt()).isEqualTo(1);
        assertThat(r.get("users_deactivated").asInt()).isEqualTo(1);
        assertThat(r.get("courier_accounts_disconnected").asInt()).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT count(*) FROM refresh_tokens WHERE tenant_id = ? AND revoked_at IS NULL",
                Long.class, t)).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM users WHERE tenant_id = ? AND active", Long.class, t)).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM courier_accounts WHERE tenant_id = ? AND status = 'active'",
                Long.class, t)).isZero();
    }

    @Test
    void h7_purgeLeavesNothingAndTouchesNothingElse() throws Exception {
        UUID t = seed("h7");
        UUID other = seed("h7o");
        signedOut(t);
        Map<String, Long> othersBefore = everythingBut(t);
        long tenantRows = rowsOf(t);
        assertThat(tenantRows).isGreaterThan(20);
        Map<String, Long> perTable = new TreeMap<>();
        for (String tb : tenantTables()) {
            if (tb.equals("admin_action_runs")) continue;
            long n = pg.queryForObject("SELECT count(*) FROM " + tb + " WHERE tenant_id = ?", Long.class, t);
            if (n > 0) perTable.put(tb, n);
        }

        UUID run = draft("purge", t, "{\"release_trial_claim\": false}");
        confirm(run);
        JsonNode r = exec(run, t, "purge");

        assertThat(status(run)).isEqualTo("done");
        assertThat(rowsOf(t)).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM shopify_pending_links WHERE consumed_by_tenant = ?",
                Long.class, t)).isZero();
        assertThat(everythingBut(t)).isEqualTo(othersBefore);
        assertThat(rowsOf(other)).isGreaterThan(20);
        assertThat(r.get("total_rows").asLong()).isEqualTo(tenantRows);

        // The backup: exactly the tenant's rows, per table, and no secret column.
        Map<String, Long> backed = new TreeMap<>();
        pg.query("SELECT table_name, count(*) FROM ops_backup.tenant_purge_rows WHERE run_id = ? GROUP BY 1",
                rs -> { backed.put(rs.getString(1), rs.getLong(2)); }, run);
        assertThat(backed.remove("tenants")).isEqualTo(1L);
        assertThat(backed).isEqualTo(perTable);
        assertThat(pg.queryForObject("""
                SELECT count(*) FROM ops_backup.tenant_purge_rows
                 WHERE run_id = ? AND (jsonb_exists(row_data, 'password_hash') OR jsonb_exists(row_data, 'token_hash')
                    OR jsonb_exists(row_data, 'access_token_encrypted') OR jsonb_exists(row_data, 'refresh_token_encrypted')
                    OR jsonb_exists(row_data, 'webhook_secret'))""", Long.class, run)).isZero();
        assertThat(pg.queryForObject("SELECT row_data ->> 'email' FROM ops_backup.tenant_purge_rows "
                + "WHERE run_id = ? AND table_name = 'users'", String.class, run)).isEqualTo("owner-h7@example.test");

        // D5: the trial claim survives as a hash of the shop.
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_trial_claim_tombstones WHERE shop_hash = ?",
                Long.class, sha256("shop-h7.myshopify.com"))).isEqualTo(1L);

        // Released: no tombstone.
        signedOut(other);
        UUID run2 = draft("purge", other, "{\"release_trial_claim\": true}");
        confirm(run2);
        exec(run2, other, "purge");
        assertThat(rowsOf(other)).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_trial_claim_tombstones WHERE shop_hash = ?",
                Long.class, sha256("shop-h7o.myshopify.com"))).isZero();
    }

    @Test
    void h8_failureMidWayRollsEverythingBack() throws Exception {
        UUID t = seed("h8");
        signedOut(t);
        UUID run = draft("purge", t, "{}");
        confirm(run);
        long before = rowsOf(t);
        // products is deleted late (level 5) — by then most tables were already emptied in the transaction.
        pg.execute("""
                CREATE FUNCTION h8_refuse() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'h8 simulated failure'; END $$""");
        pg.execute("CREATE TRIGGER h8_refuse BEFORE DELETE ON products FOR EACH ROW EXECUTE FUNCTION h8_refuse()");
        try {
            assertThatThrownBy(() -> exec(run, t, "purge")).hasMessageContaining("h8 simulated failure");
        } finally {
            pg.execute("DROP TRIGGER h8_refuse ON products");
            pg.execute("DROP FUNCTION h8_refuse()");
        }
        assertThat(rowsOf(t)).isEqualTo(before);
        assertThat(pg.queryForObject("SELECT count(*) FROM ops_backup.tenant_purge_rows WHERE run_id = ?", Long.class, run))
                .isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_trial_claim_tombstones WHERE shop_hash = ?",
                Long.class, sha256("shop-h8.myshopify.com"))).isZero();
        assertThat(status(run)).isEqualTo("confirmed");
        // And it can simply run again.
        exec(run, t, "purge");
        assertThat(rowsOf(t)).isZero();
    }

    @Test
    void h9_billingEventsDeleteNeedsAnExecutingPurgeOfThatTenant() throws Exception {
        UUID t = seed("h9");
        UUID other = seed("h9o");
        String del = "DELETE FROM billing_events WHERE tenant_id = '" + t + "'";
        // A marker alone (no run).
        assertThatThrownBy(() -> pg.execute("BEGIN; SELECT set_config('traced.purge_run', '" + UUID.randomUUID()
                + "', true); " + del + "; COMMIT")).hasMessageContaining("append-only");
        pg.execute("ROLLBACK");
        // A marker naming an EXECUTING purge of another tenant.
        UUID foreign = draft("purge", other, "{}");
        pg.update("UPDATE admin_action_runs SET status = 'executing' WHERE id = ?", foreign);
        assertThatThrownBy(() -> pg.execute("BEGIN; SELECT set_config('traced.purge_run', '" + foreign + "', true); "
                + del + "; COMMIT")).hasMessageContaining("append-only");
        pg.execute("ROLLBACK");
        pg.update("UPDATE admin_action_runs SET status = 'cancelled', ended_at = now() WHERE id = ?", foreign);
        // A marker naming this tenant's purge that is only confirmed (not executing).
        UUID own = draft("purge", t, "{}");
        confirm(own);
        assertThatThrownBy(() -> pg.execute("BEGIN; SELECT set_config('traced.purge_run', '" + own + "', true); "
                + del + "; COMMIT")).hasMessageContaining("append-only");
        pg.execute("ROLLBACK");
        // UPDATE / TRUNCATE are never allowed.
        assertThatThrownBy(() -> pg.update("UPDATE billing_events SET type = type WHERE tenant_id = ?", t))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> pg.execute("TRUNCATE billing_events")).hasMessageContaining("append-only");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ?", Long.class, t))
                .isEqualTo(1L);
    }

    @Test
    void h10_runGuard() {
        UUID t = seed("h10");
        UUID run = draft("sign_out", t, "{}");
        assertThatThrownBy(() -> admin.update("UPDATE admin_action_runs SET status = 'executing' WHERE id = ?", run))
                .hasMessageContaining("only the purge hatch executes");
        assertThatThrownBy(() -> admin.update("UPDATE admin_action_runs SET result = '{}'::jsonb WHERE id = ?", run))
                .hasMessageContaining("only the purge hatch records");
        assertThatThrownBy(() -> admin.update("UPDATE admin_action_runs SET tenant_id = gen_random_uuid() WHERE id = ?", run))
                .hasMessageContaining("never changes");
        assertThatThrownBy(() -> admin.update("""
                INSERT INTO admin_action_runs (kind, tenant_id, tenant_label, created_by, dry_run, dry_run_hash, status,
                                               confirmed_at, confirmed_by, confirm_session_id, confirm_credential_id)
                VALUES ('purge', ?, 'x', ?, '{}', repeat('a', 64), 'confirmed', now(), ?, ?, ?)""",
                UUID.randomUUID(), adminId, adminId, sessionId, cred)).hasMessageContaining("starts as a draft");
        admin.update("UPDATE admin_action_runs SET status = 'cancelled', ended_at = now() WHERE id = ?", run);
        assertThatThrownBy(() -> admin.update("UPDATE admin_action_runs SET status = 'draft', ended_at = NULL WHERE id = ?",
                run)).hasMessageContaining("stays ended");
        denied(() -> admin.update("DELETE FROM admin_action_runs WHERE id = ?", run));
    }

    @Test
    void h11_coverage() throws Exception {
        List<String> listed = pg.queryForList("SELECT unnest(admin_purge_tables() || admin_purge_kept_tables()) ORDER BY 1",
                String.class);
        assertThat(listed).containsExactlyElementsOf(tenantTables());
        UUID t = seed("h11");
        JsonNode p = JSON.readTree(pg.queryForObject("SELECT admin_purge_preview(?, 'purge')::text", String.class, t));
        JsonNode coverage = null;
        for (JsonNode c : p.get("checks")) if (c.get("key").asText().equals("coverage")) coverage = c;
        assertThat(coverage).isNotNull();
        assertThat(coverage.get("ok").asBoolean()).isTrue();
    }
}
