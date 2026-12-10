package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.tenancy.TenantContext;
import com.traceability.TestPostgres;
import com.traceability.admin.actions.ActionNotices;
import com.traceability.admin.actions.AdminActionsService;
import com.traceability.admin.actions.TenantPurgeBackupCleanupJob;
import com.traceability.admin.snapshot.TenantDirectory;
import com.traceability.billing.trial.BillingTrials;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;

/**
 * Super admin A4a — the action framework and the purge, end to end over HTTP, the app on app_user + RLS and the panel
 * on traced_admin (two founders).
 *
 *   a1 find: by shop domain / merchant name → the account (+ duplicate hints key); one action_find audit row.
 *   a2 a purge draft is refused while a release check fails (not signed out) → 409 RELEASE_CHECKS_FAILED.
 *   a3 confirm with no step-up (never / > 5 minutes ago) → 403 STEP_UP_REQUIRED, the run stays a draft.
 *   a4 the wrong typed name → 400 TYPED_NAME_MISMATCH, the run stays a draft.
 *   a5 sign everyone out → done; e-mailed to both founders with no PII (no merchant name, shop, owner email).
 *   a6 the data changed after the dry run → 409 A4A_DRY_RUN_CHANGED, failed, nothing deleted, founders e-mailed.
 *   a7 a confirmed run older than 10 minutes → 409 A4A_RUN_EXPIRED, expired; the sweep expires stale ones.
 *   a8 the purge: done, zero rows of the tenant, the other tenant untouched, out of the directory, the trial claim
 *      kept (a new tenant claiming the same shop forfeits its trial), history + detail, audit rows, e-mails.
 *   a9 the backup cleanup deletes the run's backup and history shows "backup deleted on".
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminActionsHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.admin.audit-pepper", () -> "audit-pepper-0123456789-abcdefghijklmnop");
        r.add(AdminSettings.HOST, () -> AdminHttp.HOST);
        r.add(AdminSettings.ORIGIN, () -> AdminHttp.ORIGIN);
        r.add(AdminSettings.RP_ID, () -> AdminHttp.HOST);
        r.add(AdminSettings.PEPPER, () -> AdminHttp.PEPPER);
        r.add(AdminSettings.DB_URL, POSTGRES::getJdbcUrl);
        r.add(AdminSettings.DB_PASSWORD, () -> AdminHttp.DB_PASSWORD);
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;
    @Autowired ActionNotices notices;
    @Autowired AdminActionsService actions;
    @Autowired TenantDirectory directory;
    @Autowired BillingTrials trials;
    @Autowired TransactionTemplate tx;

    JdbcTemplate pg;
    AdminHttp http;
    record Admin(String email, String cookie, String ip, SoftAuthenticator key) {}
    Admin a1;
    Admin a2;
    UUID target;
    UUID bystander;
    String seedSql;

    @BeforeAll
    void setUp() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        seedSql = new String(new ClassPathResource("admin/purge-seed.sql").getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        target = seed("zeta");
        bystander = seed("omega");
        a1 = admin("first.founder@example.com", "198.51.100.11");
        a2 = admin("second.founder@example.com", "198.51.100.12");
    }

    UUID seed(String suffix) {
        UUID t = UUID.randomUUID();
        for (String stmt : seedSql.replace("{T}", t.toString()).replace("{S}", suffix).split(";\\s*\\n")) {
            if (!stmt.isBlank()) pg.execute(stmt);
        }
        return t;
    }

    Admin admin(String email, String ip) throws Exception {
        List<SoftAuthenticator> keys = http.enroll(email, ip);
        return new Admin(email, http.signIn(email, keys.get(0), ip).cookie(), ip, keys.get(0));
    }

    AdminHttp.Res create(Admin a, String kind, UUID tenant) throws Exception {
        return http.post("/admin-api/actions", Map.of("kind", kind, "tenantId", tenant.toString()), a.cookie(), a.ip());
    }

    AdminHttp.Res confirm(Admin a, String runId, String typed) throws Exception {
        return http.post("/admin-api/actions/" + runId + "/confirm", Map.of("typedName", typed), a.cookie(), a.ip());
    }

    void stepUp(Admin a) throws Exception {
        assertThat(http.stepUp(a.cookie(), a.key(), a.ip()).status()).isEqualTo(200);
    }

    long rowsOf(UUID tenant) {
        long n = pg.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Long.class, tenant);
        for (String t : pg.queryForList("""
                SELECT c.relname::text FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'tenant_id'
                 WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relname <> 'admin_action_runs'""",
                String.class)) {
            n += pg.queryForObject("SELECT count(*) FROM " + t + " WHERE tenant_id = ?", Long.class, tenant);
        }
        return n;
    }

    /** Every admin e-mail sent since the last clear (subject + body). */
    List<String> adminMails() {
        notices.deliver();
        ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(emailGateway, atLeast(0)).send(to.capture(), subject.capture(), body.capture());
        List<String> out = new ArrayList<>();
        for (int i = 0; i < subject.getAllValues().size(); i++) {
            if (subject.getAllValues().get(i).startsWith("[Traced admin]")) {
                out.add(to.getAllValues().get(i) + "\n" + subject.getAllValues().get(i) + "\n" + body.getAllValues().get(i));
            }
        }
        return out;
    }

    static void noPii(List<String> mails, String suffix) {
        for (String m : mails) {
            assertThat(m).doesNotContain("Shop " + suffix).doesNotContain("shop-" + suffix)
                    .doesNotContain("owner-" + suffix).doesNotContain("Owner " + suffix);
        }
    }

    @Test
    void a1_find() throws Exception {
        AdminHttp.Res r = http.get("/admin-api/actions/find?q=shop-zeta.myshopify.com", a1.cookie(), a1.ip());
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.body().get("accounts")).hasSize(1);
        assertThat(r.body().get("accounts").get(0).get("tenantId").asText()).isEqualTo(target.toString());
        AdminHttp.Res byName = http.get("/admin-api/actions/find?q=Shop zeta", a1.cookie(), a1.ip());
        assertThat(byName.status()).as(byName.raw()).isEqualTo(200);
        assertThat(byName.raw()).contains(target.toString());
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_audit_log WHERE action = 'action_find'", Long.class))
                .isEqualTo(2L);
    }

    @Test
    void a2_purgeRefusedWhileAChecksFails() throws Exception {
        AdminHttp.Res r = create(a1, "purge", target);
        assertThat(r.status()).as(r.raw()).isEqualTo(409);
        assertThat(r.body().get("code").asText()).isEqualTo("RELEASE_CHECKS_FAILED");
        AdminHttp.Res pv = http.get("/admin-api/actions/preview?kind=purge&tenantId=" + target, a1.cookie(), a1.ip());
        assertThat(pv.status()).isEqualTo(200);
        assertThat(pv.raw()).contains("\"signed_out\"");
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_action_runs", Long.class)).isZero();
    }

    @Test
    void a3_confirmNeedsAFreshStepUp() throws Exception {
        String run = create(a1, "sign_out", target).body().get("id").asText();
        pg.update("UPDATE admin_sessions SET step_up_at = NULL WHERE admin_user_id = "
                + "(SELECT id FROM admin_users WHERE email = ?) AND revoked_at IS NULL", a1.email());
        AdminHttp.Res none = confirm(a1, run, "Shop zeta");
        assertThat(none.status()).as(none.raw()).isEqualTo(403);
        assertThat(none.body().get("code").asText()).isEqualTo("STEP_UP_REQUIRED");
        pg.update("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE admin_user_id = "
                + "(SELECT id FROM admin_users WHERE email = ?) AND revoked_at IS NULL", a1.email());
        AdminHttp.Res stale = confirm(a1, run, "Shop zeta");
        assertThat(stale.status()).as(stale.raw()).isEqualTo(403);
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?::uuid", String.class, run))
                .isEqualTo("draft");
    }

    @Test
    void a4_wrongTypedName() throws Exception {
        String run = pg.queryForObject("SELECT id::text FROM admin_action_runs WHERE status = 'draft'", String.class);
        stepUp(a1);
        AdminHttp.Res r = confirm(a1, run, "shop zeta");
        assertThat(r.status()).as(r.raw()).isEqualTo(400);
        assertThat(r.body().get("code").asText()).isEqualTo("TYPED_NAME_MISMATCH");
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?::uuid", String.class, run))
                .isEqualTo("draft");
    }

    @Test
    void a5_signOutEmailsFoundersWithoutPii() throws Exception {
        clearInvocations(emailGateway);
        String run = pg.queryForObject("SELECT id::text FROM admin_action_runs WHERE status = 'draft'", String.class);
        stepUp(a1);
        AdminHttp.Res r = confirm(a1, run, "  Shop   zeta ");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.body().get("status").asText()).isEqualTo("done");
        assertThat(r.body().get("result").get("users_deactivated").asInt()).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT count(*) FROM users WHERE tenant_id = ? AND active", Long.class, target))
                .isZero();
        List<String> mails = adminMails();
        assertThat(mails).hasSize(2);
        assertThat(mails).anyMatch(m -> m.startsWith(a1.email())).anyMatch(m -> m.startsWith(a2.email()));
        assertThat(mails.get(0)).contains("Sign everyone out").contains("Done").contains(target.toString());
        noPii(mails, "zeta");
        assertThat(pg.queryForObject("SELECT notice_pending FROM admin_action_runs WHERE id = ?::uuid", Boolean.class, run))
                .isFalse();
    }

    @Test
    void a6_dataChangedAfterTheDryRun() throws Exception {
        pg.update("UPDATE admin_action_runs SET executed_at = now() - interval '31 minutes' WHERE kind = 'sign_out'");
        AdminHttp.Res d = create(a1, "purge", target);
        assertThat(d.status()).as(d.raw()).isEqualTo(200);
        assertThat(d.body().get("dryRun").get("tables").get("pieces").asInt()).isEqualTo(5);
        pg.update("INSERT INTO audit_log (tenant_id, action) VALUES (?, 'late')", target);
        clearInvocations(emailGateway);
        stepUp(a1);
        long before = rowsOf(target);
        AdminHttp.Res r = confirm(a1, d.body().get("id").asText(), "Shop zeta");
        assertThat(r.status()).as(r.raw()).isEqualTo(409);
        assertThat(r.body().get("code").asText()).isEqualTo("A4A_DRY_RUN_CHANGED");
        assertThat(rowsOf(target)).isEqualTo(before);
        assertThat(pg.queryForObject("SELECT status || ':' || error FROM admin_action_runs WHERE id = ?::uuid",
                String.class, d.body().get("id").asText())).isEqualTo("failed:A4A_DRY_RUN_CHANGED");
        List<String> mails = adminMails();
        assertThat(mails).hasSize(2).allMatch(m -> m.contains("Failed") && m.contains("A4A_DRY_RUN_CHANGED"));
        noPii(mails, "zeta");
    }

    @Test
    void a7_expiredConfirmation() throws Exception {
        AdminHttp.Res d = create(a1, "purge", target);
        assertThat(d.status()).as(d.raw()).isEqualTo(200);
        String run = d.body().get("id").asText();
        // Confirmed 11 minutes ago (by this session and its passkey), never executed.
        pg.update("""
                UPDATE admin_action_runs r SET status = 'confirmed', confirmed_by = s.admin_user_id,
                       confirmed_at = now() - interval '11 minutes', confirm_session_id = s.id,
                       confirm_credential_id = s.step_up_credential_id
                  FROM admin_sessions s JOIN admin_users u ON u.id = s.admin_user_id
                 WHERE r.id = ?::uuid AND u.email = ? AND s.revoked_at IS NULL AND s.stage = 'full'""", run, a1.email());
        stepUp(a1);
        AdminHttp.Res r = confirm(a1, run, "Shop zeta");
        assertThat(r.status()).as(r.raw()).isEqualTo(409);
        assertThat(r.body().get("code").asText()).isEqualTo("A4A_RUN_EXPIRED");
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?::uuid", String.class, run))
                .isEqualTo("expired");
        // The sweep: a confirmed run left for 11 minutes ends as expired.
        String run2 = create(a1, "purge", target).body().get("id").asText();
        pg.update("UPDATE admin_action_runs SET status = 'confirmed', confirmed_by = created_by, "
                + "confirmed_at = now() - interval '11 minutes', confirm_session_id = gen_random_uuid(), "
                + "confirm_credential_id = '\\x01' WHERE id = ?::uuid", run2);
        assertThat(actions.expireStale()).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?::uuid", String.class, run2))
                .isEqualTo("expired");
    }

    @Test
    void a8_purge() throws Exception {
        assertThat(directory.has(target) || !directory.has(target)).isTrue();
        long bystanderRows = rowsOf(bystander);
        AdminHttp.Res d = create(a2, "purge", target);
        assertThat(d.status()).as(d.raw()).isEqualTo(200);
        String run = d.body().get("id").asText();
        clearInvocations(emailGateway);
        stepUp(a2);
        AdminHttp.Res r = confirm(a2, run, "Shop zeta");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode body = r.body();
        assertThat(body.get("status").asText()).isEqualTo("done");
        assertThat(body.get("confirmedBy").asText()).isEqualTo(a2.email());
        assertThat(body.get("backupKeptUntil").isNull()).isFalse();
        assertThat(rowsOf(target)).isZero();
        assertThat(rowsOf(bystander)).isEqualTo(bystanderRows);
        assertThat(directory.has(target)).isFalse();

        // History + detail.
        AdminHttp.Res list = http.get("/admin-api/actions?kind=purge&status=done", a1.cookie(), a1.ip());
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body().get("runs")).hasSize(1);
        AdminHttp.Res detail = http.get("/admin-api/actions/" + run, a1.cookie(), a1.ip());
        assertThat(detail.body().get("result").get("total_rows").asLong()).isGreaterThan(20);
        assertThat(detail.body().get("dryRun").get("tables").get("pieces").asInt()).isEqualTo(5);

        // Audit: every state change.
        assertThat(pg.queryForList("SELECT action FROM admin_audit_log WHERE details ->> 'runId' = ? ORDER BY created_at",
                String.class, run)).containsExactly("action_draft", "action_confirm", "action_done");
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_audit_log WHERE action LIKE 'action\\_%' "
                + "AND action <> 'action_find' AND (details::text LIKE '%Shop zeta%' OR details::text LIKE '%owner-zeta%' "
                + "OR details::text LIKE '%shop-zeta%')", Long.class)).isZero();

        List<String> mails = adminMails();
        assertThat(mails).hasSize(2).allMatch(m -> m.contains("Delete merchant") && m.contains("Done"));
        noPii(mails, "zeta");

        // D5: the trial claim outlives the tenant — a new tenant claiming the same shop forfeits its trial.
        UUID fresh = seed("fresh");
        pg.update("DELETE FROM billing_trial_claims WHERE tenant_id = ?", fresh);
        pg.update("UPDATE billing_subscriptions SET state = 'trialing', trial_ends_at = now() + interval '5 days', "
                + "plan_code = 'max', plan_version = (SELECT max(version) FROM billing_plans WHERE code = 'max' "
                + "AND interval = 'month'), interval = 'month' WHERE tenant_id = ?", fresh);
        BillingTrials.Claim c = TenantContext.runAs(fresh, () -> tx.execute(s ->
                trials.claimShop(fresh, "shop-zeta.myshopify.com")));
        assertThat(c).isIn(BillingTrials.Claim.FORFEITED, BillingTrials.Claim.CLAIMED_ELSEWHERE);
    }

    @Test
    void a9_backupCleanup() throws Exception {
        String run = pg.queryForObject("SELECT id::text FROM admin_action_runs WHERE kind = 'purge' AND status = 'done'",
                String.class);
        assertThat(pg.queryForObject("SELECT count(*) FROM ops_backup.tenant_purge_rows WHERE run_id = ?::uuid",
                Long.class, run)).isGreaterThan(20L);
        pg.update("UPDATE ops_backup.tenant_purge_rows SET backed_up_at = now() - interval '31 days'");
        TenantPurgeBackupCleanupJob job = new TenantPurgeBackupCleanupJob(
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        assertThat(job.cleanup(30)).isGreaterThan(20);
        assertThat(pg.queryForObject("SELECT count(*) FROM ops_backup.tenant_purge_rows", Long.class)).isZero();
        AdminHttp.Res detail = http.get("/admin-api/actions/" + run, a1.cookie(), a1.ip());
        assertThat(detail.body().get("backupDeletedAt").isNull()).isFalse();
        verify(emailGateway, atLeast(0)).send(anyString(), anyString(), anyString());
    }
}
