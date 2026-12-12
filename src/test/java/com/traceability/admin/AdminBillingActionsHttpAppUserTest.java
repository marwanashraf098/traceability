package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.admin.actions.ActionNotices;
import com.traceability.admin.actions.AdminActionsService;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierClient.LookupOutcome;
import com.traceability.billing.kashier.KashierClient.OrderInfo;
import com.traceability.billing.kashier.KashierClient.OrderLookup;
import com.traceability.billing.kashier.KashierClient.OrderTransaction;
import com.traceability.billing.kashier.KashierClient.Outcome;
import com.traceability.billing.kashier.KashierClient.PaymentResult;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.plan.PlanChangeSettings;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.billing.renewal.BillingRenewalSettings;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

/**
 * Super admin A5b — subscription actions on a merchant's behalf, end to end: the panel on traced_admin, the app (and
 * every billing write) on app_user + RLS, billing's own services doing the work. Kashier test mode; Kashier behind the
 * {@link BillingRenewalKashier} seam.
 *
 * <ul>
 *   <li>t1 extend trial: dry run (after = +7 days), passkey, no typed name → done; trial_ends_at / extension days
 *       moved through the ONE function ({@link BillingLaunch#trialEndsAt}); ledger actor admin + run id; notice
 *       trial_extended; audit before / after; founders' e-mail without the merchant's name or contact.</li>
 *   <li>t2 extend refusals: 31 days (400), over 30 in total (EXTENSION_LIMIT), not trialing, trial ended.</li>
 *   <li>t3 undo last extension → back to the earlier end; a second undo NOTHING_TO_UNDO.</li>
 *   <li>c1 next month free: typed name required; an EGP 0 'complimentary' period; the renewal then moves the
 *       subscription onto it with NO charge; no receipt.</li>
 *   <li>c2 next month free refusals: yearly (YEARLY_NOT_SUPPORTED), cancel pending, a subscription in live mode while
 *       the server runs test (MODE_MISMATCH), a second free month.</li>
 *   <li>x1 cancel at period end (typed name) → cancel_source 'admin', neutral notice; undo cancel → cleared,
 *       cancel_undone notice; undo again NOTHING_TO_UNDO.</li>
 *   <li>d1 downgrade at period end through the existing schedule; an upgrade / Free refused.</li>
 *   <li>d2 plan changes in dry run → PLAN_CHANGES_DRY_RUN, nothing written.</li>
 *   <li>r1 receipt copy: e-mailed to the owner, subject "Copy", the receipt's own send status untouched.</li>
 *   <li>p1 retry: renewals off → RENEWALS_OFF; on → the declined period is charged once through Pay now, active
 *       again; the try counts toward the owner's daily cap; save card off → SAVE_CARD_OFF.</li>
 *   <li>g1 passkey: no step-up → 403, the run stays a draft.</li>
 *   <li>g2 state changed after the dry run → 409 A4A_DRY_RUN_CHANGED, nothing applied.</li>
 *   <li>g3 V294 guard: traced_admin may move a BILLING run confirmed → executing → done, never a sign_out / purge
 *       run; hatch #20 refuses a billing run (A4A_WRONG_KIND) and changes nothing.</li>
 *   <li>g4 a run left 'executing' is settled by the sweep from billing's ledger (applied → done, else failed).</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminBillingActionsHttpAppUserTest {

    static final String TOKEN = "fake-card-token-a5b-1001";
    static final String AGREEMENT = "fake-agreement-a5b-2002";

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
        r.add("traced.watchdog.enabled", () -> "false");
        r.add("traced.admin.audit-pepper", () -> "audit-pepper-0123456789-abcdefghijklmnop");
        r.add("traced.billing.enabled", () -> "true");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("traced.billing.trial.enabled", () -> "true");
        r.add("traced.billing.trial.notices-enabled", () -> "true");
        r.add("traced.billing.notices.enabled", () -> "true");
        r.add("traced.billing.pay-now.enabled", () -> "true");
        r.add("traced.billing.plan-changes.enabled", () -> "true");
        r.add("traced.billing.plan-changes.dry-run", () -> "false");
        r.add("traced.billing.renewals.pending-check-after-seconds", () -> "0");
        // renewals: billing's defaults (off, dry run) — stubbed per test through the settings bean.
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
    @MockBean BostaV2Client bosta;
    @MockBean BillingRenewalKashier kashier;
    @SpyBean BillingRenewalSettings renewalSettings;
    @SpyBean PlanChangeSettings planSettings;

    @Autowired MockMvc mvc;
    @Autowired ActionNotices notices;
    @Autowired AdminActionsService actions;
    @Autowired BillingRenewalService renewals;
    @Autowired BillingCardCipher cipher;
    @Autowired com.traceability.identity.JwtService jwt;
    @Autowired com.traceability.billing.kashier.KashierProvider kashierProvider;
    @Autowired JdbcTemplate appJdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;

    JdbcTemplate pg;
    JdbcTemplate adminDb;
    AdminHttp http;
    String cookie;
    String adminEmail;
    UUID adminId;
    final String ip = "198.51.100.77";
    final Map<String, Long> captured = new HashMap<>();

    record Shop(UUID tenant, UUID owner, String name, UUID sub) {}

    @BeforeAll
    void setUp() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        adminDb = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "traced_admin", AdminHttp.DB_PASSWORD));
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        adminEmail = "a5b-founder@founders.test";
        var keys = http.enroll(adminEmail, ip);
        cookie = http.signIn(adminEmail, keys.get(0), ip).cookie();
        adminId = pg.queryForObject("SELECT id FROM admin_users WHERE email = ?", UUID.class, adminEmail);
        this.key = keys.get(0);
    }

    SoftAuthenticator key;

    @BeforeEach
    void each() {
        reset(emailGateway, kashier);
        doReturn(false).when(renewalSettings).enabled();
        doReturn(true).when(renewalSettings).dryRun();
        doReturn(false).when(planSettings).dryRun();
        captured.clear();
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            KashierAmount a = inv.getArgument(1);
            captured.put(ref, a.minor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + ref, "TX-" + ref);
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            Long amount = captured.get(ref);
            if (amount == null) return new OrderLookup(LookupOutcome.NOT_FOUND, null);
            OrderTransaction t = new OrderTransaction("pay", "SUCCESS", "00", "TX-" + ref, amount);
            return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", amount, "EGP",
                    amount, 0L, List.of(t)));
        }).when(kashier).orderByReference(anyString());
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────────────────────

    Shop shop(String label, Instant createdAt) {
        UUID t = UUID.randomUUID();
        String name = "A5B " + label + " " + t.toString().substring(0, 6);
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, ?)", t, name, Timestamp.from(createdAt));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
                + "VALUES (?, ?, 'Owner Person', ?, 'h', 'owner'::user_role, true)", owner, t,
                "owner-" + label + "-" + owner.toString().substring(0, 6) + "@merchant.test");
        return new Shop(t, owner, name, null);
    }

    Shop trialing() {
        Shop s = shop("trial", Instant.now().minus(2, ChronoUnit.DAYS));
        Instant end = BillingLaunch.trialEndsAt(Instant.now().minus(2, ChronoUnit.DAYS));
        Instant created = pg.queryForObject("SELECT created_at FROM tenants WHERE id = ?", Timestamp.class, s.tenant())
                .toInstant();
        end = BillingLaunch.trialEndsAt(created);
        UUID sub = pg.queryForObject("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_started_at,
                    trial_ends_at) VALUES (?, 'trialing', 'max', 'month', 1, now(), ?) RETURNING id""", UUID.class,
                s.tenant(), Timestamp.from(end));
        return new Shop(s.tenant(), s.owner(), s.name(), sub);
    }

    Shop active(String plan, String interval, String mode, int daysLeft) {
        Shop s = shop("active", Instant.now().minus(60, ChronoUnit.DAYS));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        OffsetDateTime end = now.plusDays(daysLeft);
        OffsetDateTime start = "year".equals(interval) ? end.minusYears(1) : end.minusMonths(1);
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, ?, ?)", s.tenant(), mode,
                CustomerReferences.forTenant(s.tenant()));
        UUID pm = UUID.randomUUID();
        pg.update("""
                INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted,
                    last4, brand, kashier_session_id) VALUES (?, ?, ?, ?, ?, '1019', 'Visa', ?)""", pm, s.tenant(), mode,
                cipher.encryptCardToken(s.tenant(), pm, mode, TOKEN), cipher.encryptAgreementId(s.tenant(), pm, mode, AGREEMENT),
                "sess" + pm.toString().replace("-", "").substring(0, 20));
        UUID sub = pg.queryForObject("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                    current_period_start, current_period_end, anchor_at)
                VALUES (?, 'active', ?, ?, 1, ?, ?, ?, ?) RETURNING id""", UUID.class, s.tenant(), plan, interval, mode,
                start, end, start);
        return new Shop(s.tenant(), s.owner(), s.name(), sub);
    }

    // ── panel helpers ────────────────────────────────────────────────────────────────────────────────────────────

    JsonNode preview(String kind, Shop s, String extra) throws Exception {
        AdminHttp.Res r = http.get("/admin-api/actions/preview?kind=" + kind + "&tenantId=" + s.tenant() + extra, cookie, ip);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.body();
    }

    AdminHttp.Res create(String kind, Shop s, Map<String, Object> params) throws Exception {
        Map<String, Object> body = new HashMap<>(params);
        body.put("kind", kind);
        body.put("tenantId", s.tenant().toString());
        return http.post("/admin-api/actions", body, cookie, ip);
    }

    AdminHttp.Res confirm(String runId, String typed) throws Exception {
        return http.post("/admin-api/actions/" + runId + "/confirm", Map.of("typedName", typed), cookie, ip);
    }

    void stepUp() throws Exception {
        assertThat(http.stepUp(cookie, key, ip).status()).isEqualTo(200);
    }

    /** Draft → step-up → confirm; returns the confirm response. */
    AdminHttp.Res run(String kind, Shop s, Map<String, Object> params, String typed) throws Exception {
        AdminHttp.Res d = create(kind, s, params);
        assertThat(d.status()).as(d.raw()).isEqualTo(200);
        stepUp();
        return confirm(d.body().get("id").asText(), typed);
    }

    Map<String, Object> sub(Shop s) {
        return pg.queryForMap("SELECT * FROM billing_subscriptions WHERE tenant_id = ?", s.tenant());
    }

    List<Map<String, Object>> adminLedger(Shop s, String runId) {
        return pg.queryForList("SELECT type, actor_type, actor_id, details::text AS d FROM billing_events "
                + "WHERE tenant_id = ? AND details->>'admin_run_id' = ? ORDER BY created_at", s.tenant(), runId);
    }

    List<String> founderMails() {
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

    static void noPii(List<String> mails, Shop s) {
        assertThat(mails).isNotEmpty();
        for (String m : mails) {
            assertThat(m).doesNotContain(s.name()).doesNotContain("@merchant.test").doesNotContain("Owner Person")
                    .doesNotContain(TOKEN).doesNotContain(AGREEMENT).doesNotContain("1019");
        }
    }

    // ── trial ────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void t1_extendTrial_done_ledgerAdmin_notice_auditBeforeAfter_mailNoPii() throws Exception {
        Shop s = trialing();
        Instant before = ((Timestamp) sub(s).get("trial_ends_at")).toInstant();
        JsonNode pv = preview("trial_extend", s, "&days=7");
        assertThat(pv.has("refusal")).as(pv.toString()).isFalse();
        assertThat(pv.get("after").get("trialExtensionDays").asInt()).isEqualTo(7);
        assertThat(Instant.parse(pv.get("after").get("trialEndsAt").asText())).isEqualTo(before.plus(7, ChronoUnit.DAYS));
        assertThat(pv.get("emails").get(0).get("notice").asText()).isEqualTo("trial_extended");

        AdminHttp.Res r = run("trial_extend", s, Map.of("days", 7), "");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.body().get("status").asText()).isEqualTo("done");
        String runId = r.body().get("id").asText();

        Map<String, Object> after = sub(s);
        assertThat(((Timestamp) after.get("trial_ends_at")).toInstant()).isEqualTo(before.plus(7, ChronoUnit.DAYS));
        assertThat(after.get("trial_extension_days")).isEqualTo(7);
        assertThat(after.get("trial_extension_last_days")).isEqualTo(7);
        // ONE function: the stored days feed BillingLaunch.trialEndsAt.
        Instant created = pg.queryForObject("SELECT created_at FROM tenants WHERE id = ?", Timestamp.class, s.tenant())
                .toInstant();
        assertThat(BillingLaunch.trialEndsAt(created, 7)).isEqualTo(before.plus(7, ChronoUnit.DAYS));

        List<Map<String, Object>> ledger = adminLedger(s, runId);
        assertThat(ledger).hasSize(1);
        assertThat(ledger.get(0).get("type")).isEqualTo("trial_extended");
        assertThat(ledger.get(0).get("actor_type")).isEqualTo("admin");
        assertThat(ledger.get(0).get("actor_id")).isEqualTo(adminId);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_notices WHERE tenant_id = ? AND kind = 'trial_extended'",
                Integer.class, s.tenant())).isEqualTo(1);
        String audit = pg.queryForObject("SELECT details::text FROM admin_audit_log WHERE action = 'action_done' "
                + "AND details->>'runId' = ?", String.class, runId);
        assertThat(audit).contains("\"before\"").contains("\"after\"").contains("trialExtensionDays")
                .doesNotContain(s.name()).doesNotContain("@merchant.test");
        noPii(founderMails(), s);
    }

    @Test
    void t2_extendTrial_refusals() throws Exception {
        Shop s = trialing();
        assertThat(create("trial_extend", s, Map.of("days", 31)).status()).isEqualTo(400);
        assertThat(run("trial_extend", s, Map.of("days", 20), "").status()).isEqualTo(200);
        JsonNode over = preview("trial_extend", s, "&days=11");
        assertThat(over.get("refusal").get("code").asText()).isEqualTo("EXTENSION_LIMIT");
        AdminHttp.Res draft = create("trial_extend", s, Map.of("days", 11));
        assertThat(draft.status()).isEqualTo(409);
        assertThat(draft.body().get("code").asText()).isEqualTo("EXTENSION_LIMIT");

        Shop paid = active("pro", "month", "test", 10);
        assertThat(preview("trial_extend", paid, "&days=3").get("refusal").get("code").asText()).isEqualTo("NOT_TRIALING");

        Shop ended = trialing();
        pg.update("UPDATE billing_subscriptions SET trial_ends_at = now() - interval '1 hour' WHERE tenant_id = ?",
                ended.tenant());
        assertThat(preview("trial_extend", ended, "&days=3").get("refusal").get("code").asText()).isEqualTo("TRIAL_ENDED");
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_action_runs WHERE tenant_id = ?", Integer.class,
                ended.tenant())).isZero();
    }

    @Test
    void t3_undoLastExtension() throws Exception {
        Shop s = trialing();
        Instant base = ((Timestamp) sub(s).get("trial_ends_at")).toInstant();
        assertThat(run("trial_extend", s, Map.of("days", 5), "").status()).isEqualTo(200);
        assertThat(run("trial_extend", s, Map.of("days", 3), "").status()).isEqualTo(200);
        assertThat(sub(s).get("trial_extension_days")).isEqualTo(8);
        AdminHttp.Res u = run("trial_extend_undo", s, Map.of(), "");
        assertThat(u.status()).as(u.raw()).isEqualTo(200);
        Map<String, Object> after = sub(s);
        assertThat(after.get("trial_extension_days")).isEqualTo(5);
        assertThat(after.get("trial_extension_last_days")).isNull();
        assertThat(((Timestamp) after.get("trial_ends_at")).toInstant()).isEqualTo(base.plus(5, ChronoUnit.DAYS));
        assertThat(preview("trial_extend_undo", s, "").get("refusal").get("code").asText()).isEqualTo("NOTHING_TO_UNDO");
    }

    // ── complimentary ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void c1_nextMonthFree_typedName_zeroPeriod_renewalChargesNothing() throws Exception {
        Shop s = active("pro", "month", "test", 5);
        Map<String, Object> before = sub(s);
        AdminHttp.Res d = create("complimentary_month", s, Map.of());
        assertThat(d.status()).as(d.raw()).isEqualTo(200);
        stepUp();
        AdminHttp.Res wrong = confirm(d.body().get("id").asText(), "not the name");
        assertThat(wrong.status()).isEqualTo(400);
        AdminHttp.Res ok = confirm(d.body().get("id").asText(), s.name());
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        assertThat(ok.body().get("status").asText()).isEqualTo("done");

        Map<String, Object> p = pg.queryForMap("SELECT * FROM billing_periods WHERE tenant_id = ?", s.tenant());
        assertThat(p.get("status")).isEqualTo("complimentary");
        assertThat(p.get("amount_minor")).isEqualTo(0L);
        assertThat(p.get("plan_code")).isEqualTo("pro");
        assertThat(((Timestamp) p.get("period_start")).toInstant())
                .isEqualTo(((Timestamp) before.get("current_period_end")).toInstant());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_notices WHERE tenant_id = ? "
                + "AND kind = 'complimentary_period'", Integer.class, s.tenant())).isEqualTo(1);

        // The renewal reaches it: no charge, the subscription moves onto the free month, no receipt.
        doReturn(true).when(renewalSettings).enabled();
        doReturn(false).when(renewalSettings).dryRun();
        Timestamp due = Timestamp.from(Instant.now().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS));
        pg.update("UPDATE billing_subscriptions SET current_period_end = ? WHERE tenant_id = ?", due, s.tenant());
        pg.update("UPDATE billing_periods SET period_start = ? WHERE tenant_id = ?", due, s.tenant());
        BillingRenewalService.Outcome o = renewals.renew(s.tenant(), s.sub(),
                OffsetDateTime.now(ZoneOffset.UTC).plusDays(1), "test", false);
        assertThat(o).isEqualTo(BillingRenewalService.Outcome.COMPLIMENTARY);
        verify(kashier, never()).pay(anyString(), any(), any(), anyString());
        Map<String, Object> after = sub(s);
        assertThat(after.get("state")).isEqualTo("active");
        assertThat(((Timestamp) after.get("current_period_end")).toInstant()).isEqualTo(((Timestamp) p.get("period_end")).toInstant());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_receipts WHERE tenant_id = ?", Integer.class, s.tenant()))
                .isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
                s.tenant())).isZero();
    }

    @Test
    void c2_nextMonthFree_refusals() throws Exception {
        assertThat(preview("complimentary_month", active("pro", "year", "test", 30), "").get("refusal").get("code").asText())
                .isEqualTo("YEARLY_NOT_SUPPORTED");
        Shop cancelling = active("pro", "month", "test", 10);
        pg.update("UPDATE billing_subscriptions SET cancel_at_period_end = true, cancel_requested_at = now(), "
                + "cancel_source = 'owner' WHERE tenant_id = ?", cancelling.tenant());
        assertThat(preview("complimentary_month", cancelling, "").get("refusal").get("code").asText())
                .isEqualTo("CANCEL_PENDING");
        assertThat(preview("complimentary_month", active("pro", "month", "live", 10), "").get("refusal").get("code")
                .asText()).isEqualTo("MODE_MISMATCH");
        Shop twice = active("plus", "month", "test", 10);
        assertThat(run("complimentary_month", twice, Map.of(), twice.name()).status()).isEqualTo(200);
        assertThat(preview("complimentary_month", twice, "").get("refusal").get("code").asText())
                .isEqualTo("ALREADY_COMPLIMENTARY");
    }

    /**
     * "Cancel wins" (approved 2026-12-12): free month granted → the OWNER cancels through the normal owner endpoint →
     * at the period end the renewal does NOT start the free month (no charge), and the period-end job ends the
     * subscription as the cancel says and voids the complimentary period (+ one complimentary_period_voided ledger
     * row). No charge attempt, no receipt.
     */
    @Test
    void c3_nextMonthFree_thenOwnerCancels_cancelWins_voided_noCharge() throws Exception {
        Shop s = active("pro", "month", "test", 5);
        assertThat(run("complimentary_month", s, Map.of(), s.name()).status()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT status FROM billing_periods WHERE tenant_id = ?", String.class, s.tenant()))
                .isEqualTo("complimentary");

        // The owner cancels — the normal owner path (bearer JWT, POST /api/v1/billing/cancel).
        var res = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/billing/cancel")
                        .header("Authorization", "Bearer " + jwt.issueAccessToken(s.owner(), s.tenant(), "owner"))
                        .contentType("application/json").content(""))
                .andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
        assertThat(sub(s).get("cancel_at_period_end")).isEqualTo(true);
        assertThat(sub(s).get("cancel_source")).isEqualTo("owner");

        // The period ends. Renewals charging: the renewal skips the cancelled subscription — the free month never starts.
        doReturn(true).when(renewalSettings).enabled();
        doReturn(false).when(renewalSettings).dryRun();
        Timestamp due = Timestamp.from(Instant.now().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS));
        pg.update("UPDATE billing_subscriptions SET current_period_end = ? WHERE tenant_id = ?", due, s.tenant());
        pg.update("UPDATE billing_periods SET period_start = ? WHERE tenant_id = ?", due, s.tenant());
        BillingRenewalService.Outcome o = renewals.renew(s.tenant(), s.sub(),
                OffsetDateTime.now(ZoneOffset.UTC).plusDays(1), "test", false);
        assertThat(o).isNotEqualTo(BillingRenewalService.Outcome.COMPLIMENTARY);
        assertThat(sub(s).get("state")).isEqualTo("active");

        // The period-end job ends it as the cancel says, and voids the free month.
        new com.traceability.billing.plan.BillingScheduledChangeJob(kashierProvider, planSettings, jobScheduler,
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"), appJdbc, txm).runOnce();
        Map<String, Object> after = sub(s);
        assertThat(after.get("state")).isEqualTo("free");
        assertThat(pg.queryForObject("SELECT status FROM billing_periods WHERE tenant_id = ?", String.class, s.tenant()))
                .isEqualTo("void");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? "
                + "AND type = 'complimentary_period_voided' AND actor_type = 'system' "
                + "AND details ->> 'reason' = 'cancel_at_period_end'", Integer.class, s.tenant())).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? "
                + "AND type = 'complimentary_period_started'", Integer.class, s.tenant())).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? "
                + "AND type = 'subscription_ended'", Integer.class, s.tenant())).isEqualTo(1);
        verify(kashier, never()).pay(anyString(), any(), any(), anyString());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
                s.tenant())).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_receipts WHERE tenant_id = ?", Integer.class, s.tenant()))
                .isZero();
    }

    // ── cancel / undo / downgrade ────────────────────────────────────────────────────────────────────────────────

    @Test
    void x1_cancelAtPeriodEnd_thenUndo() throws Exception {
        Shop s = active("pro", "month", "test", 12);
        AdminHttp.Res d = create("cancel_at_period_end", s, Map.of());
        stepUp();
        assertThat(confirm(d.body().get("id").asText(), "wrong").status()).isEqualTo(400);
        AdminHttp.Res c = confirm(d.body().get("id").asText(), s.name());
        assertThat(c.status()).as(c.raw()).isEqualTo(200);
        Map<String, Object> after = sub(s);
        assertThat(after.get("cancel_at_period_end")).isEqualTo(true);
        assertThat(after.get("cancel_source")).isEqualTo("admin");
        assertThat(after.get("state")).isEqualTo("active");
        String payload = pg.queryForObject("SELECT payload::text FROM billing_notices WHERE tenant_id = ? "
                + "AND kind = 'cancel_scheduled'", String.class, s.tenant());
        assertThat(payload).contains("\"source\": \"admin\"");

        AdminHttp.Res u = run("cancel_undo", s, Map.of(), "");
        assertThat(u.status()).as(u.raw()).isEqualTo(200);
        after = sub(s);
        assertThat(after.get("cancel_at_period_end")).isEqualTo(false);
        assertThat(after.get("cancel_source")).isNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_notices WHERE tenant_id = ? AND kind = 'cancel_undone'",
                Integer.class, s.tenant())).isEqualTo(1);
        assertThat(preview("cancel_undo", s, "").get("refusal").get("code").asText()).isEqualTo("NOTHING_TO_UNDO");
    }

    @Test
    void d1_downgradeAtPeriodEnd_only() throws Exception {
        Shop s = active("pro", "month", "test", 12);
        assertThat(preview("plan_downgrade", s, "&planCode=max&interval=month").get("refusal").get("code").asText())
                .isEqualTo("UPGRADES_NOT_ALLOWED");
        assertThat(create("plan_downgrade", s, Map.of("planCode", "free", "interval", "month")).status()).isEqualTo(400);
        AdminHttp.Res r = run("plan_downgrade", s, Map.of("planCode", "plus", "interval", "month"), "");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        Map<String, Object> after = sub(s);
        assertThat(after.get("plan_code")).isEqualTo("pro");
        assertThat(after.get("scheduled_plan_code")).isEqualTo("plus");
        assertThat(adminLedger(s, r.body().get("id").asText())).extracting(m -> m.get("type"))
                .containsExactly("plan_change_scheduled");
    }

    @Test
    void d2_planChangesDryRun_refused_nothingWritten() throws Exception {
        Shop s = active("pro", "month", "test", 12);
        doReturn(true).when(planSettings).dryRun();
        assertThat(preview("cancel_at_period_end", s, "").get("refusal").get("code").asText())
                .isEqualTo("PLAN_CHANGES_DRY_RUN");
        assertThat(create("cancel_at_period_end", s, Map.of()).status()).isEqualTo(409);
        assertThat(sub(s).get("cancel_at_period_end")).isEqualTo(false);
    }

    // ── receipt copy ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void r1_receiptCopy_toOwner_subjectCopy_sendStatusUntouched() throws Exception {
        Shop s = active("plus", "month", "test", 12);
        UUID attempt = UUID.randomUUID();
        pg.update("INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, "
                + "plan_code, interval, plan_version) VALUES (?, ?, 'first', ?, 99900, 'test', 'succeeded', 'plus', 'month', 1)",
                attempt, s.tenant(), "ref-a5b-" + attempt.toString().substring(0, 8));
        UUID receipt = pg.queryForObject("""
                INSERT INTO billing_receipts (tenant_id, attempt_id, mode, series, seq, receipt_number, kind, paid_at,
                    plan_code, interval, amount_minor, currency, card_brand, card_last4, payment_reference, billed_to,
                    send_status, sent_at)
                VALUES (?, ?, 'test', 'test-2026', 77, 'TRC-TEST-2026-000077', 'first', now(), 'plus', 'month', 99900,
                    'EGP', 'Visa', '1019', 'PAYREF', 'Billed', 'sent', now()) RETURNING id""", UUID.class, s.tenant(), attempt);
        AdminHttp.Res r = run("receipt_copy", s, Map.of("receiptId", receipt.toString()), "");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.body().get("result").get("outcome").asText()).isEqualTo("receipt_copy_sent");
        ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(emailGateway, atLeast(1)).send(to.capture(), subject.capture(), anyString());
        int i = subject.getAllValues().indexOf(subject.getAllValues().stream().filter(x -> x.contains("Copy")).findFirst()
                .orElseThrow());
        assertThat(to.getAllValues().get(i)).endsWith("@merchant.test");
        assertThat(subject.getAllValues().get(i)).contains("TRC-TEST-2026-000077").startsWith("[TEST] ");
        assertThat(pg.queryForObject("SELECT send_status FROM billing_receipts WHERE id = ?", String.class, receipt))
                .isEqualTo("sent");
        assertThat(adminLedger(s, r.body().get("id").asText())).extracting(m -> m.get("type"))
                .containsExactly("receipt_copy_requested", "receipt_copy_sent");
    }

    // ── retry ────────────────────────────────────────────────────────────────────────────────────────────────────

    Shop pastDue() {
        Shop s = active("plus", "month", "test", 0);
        Map<String, Object> sub = sub(s);
        Timestamp end = (Timestamp) sub.get("current_period_end");
        pg.update("UPDATE billing_subscriptions SET state = 'past_due', past_due_since = now(), "
                + "current_period_end = now() - interval '1 day' WHERE tenant_id = ?", s.tenant());
        end = (Timestamp) sub(s).get("current_period_end");
        UUID period = pg.queryForObject("""
                INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, plan_code, interval,
                    plan_version, amount_minor, status) VALUES (?, ?, ?, ?::timestamptz + interval '1 month', 'plus', 'month', 1, 99900,
                    'open') RETURNING id""", UUID.class, s.tenant(), s.sub(), end, end);
        pg.update("INSERT INTO billing_charge_attempts (tenant_id, period_id, kind, merchant_order_id, amount_minor, mode, "
                + "status, plan_code, interval, plan_version, send_started_at, settled_at, settled_by) VALUES (?, ?, 'renewal', ?, 99900, "
                + "'test', 'declined', 'plus', 'month', 1, now() - interval '1 day', now() - interval '1 day', 'system')",
                s.tenant(), period, "decl-" + UUID.randomUUID().toString().substring(0, 8));
        return s;
    }

    @Test
    void p1_retry_refusedWhileRenewalsOff_thenChargesOnce() throws Exception {
        Shop s = pastDue();
        assertThat(preview("retry_charge", s, "").get("refusal").get("code").asText()).isEqualTo("RENEWALS_OFF");
        doReturn(true).when(renewalSettings).enabled();
        assertThat(preview("retry_charge", s, "").get("refusal").get("code").asText()).isEqualTo("RENEWALS_DRY_RUN");
        doReturn(false).when(renewalSettings).dryRun();
        JsonNode pv = preview("retry_charge", s, "");
        assertThat(pv.has("refusal")).as(pv.toString()).isFalse();
        assertThat(pv.get("after").get("chargeAmountMinor").asLong()).isEqualTo(99_900L);
        assertThat(pv.get("after").get("triesToday").asInt()).isZero();

        AdminHttp.Res r = run("retry_charge", s, Map.of(), "");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.body().get("result").get("outcome").asText()).isEqualTo("charge_succeeded");
        verify(kashier).pay(anyString(), any(), any(), anyString());
        assertThat(sub(s).get("state")).isEqualTo("active");
        Map<String, Object> a = pg.queryForMap("SELECT created_by, status FROM billing_charge_attempts WHERE tenant_id = ? "
                + "AND status = 'succeeded'", s.tenant());
        assertThat(a.get("created_by")).as("never a merchant user id").isNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND type = 'pay_now_claimed' "
                + "AND actor_type = 'admin' AND actor_id = ?", Integer.class, s.tenant(), adminId)).isEqualTo(1);
    }

    @Test
    void p2_retry_countsTowardDailyCap() throws Exception {
        doReturn(true).when(renewalSettings).enabled();
        doReturn(false).when(renewalSettings).dryRun();
        Shop s = pastDue();
        doAnswer(inv -> new PaymentResult(Outcome.DECLINED, 200, "FAILURE", "51", null, null))
                .when(kashier).pay(anyString(), any(), any(), anyString());
        doAnswer(inv -> new OrderLookup(LookupOutcome.NOT_FOUND, null)).when(kashier).orderByReference(anyString());
        assertThat(run("retry_charge", s, Map.of(), "").status()).isEqualTo(200);
        assertThat(preview("retry_charge", s, "").get("after").get("triesToday").asInt()).isEqualTo(1);
    }

    // ── guards ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void g1_billingActionsNeedAFreshPasskey() throws Exception {
        Shop s = trialing();
        AdminHttp.Res d = create("trial_extend", s, Map.of("days", 2));
        pg.update("UPDATE admin_sessions SET step_up_at = NULL WHERE admin_user_id = ? AND revoked_at IS NULL", adminId);
        AdminHttp.Res c = confirm(d.body().get("id").asText(), "");
        assertThat(c.status()).isEqualTo(403);
        assertThat(c.body().get("code").asText()).isEqualTo("STEP_UP_REQUIRED");
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?::uuid", String.class,
                d.body().get("id").asText())).isEqualTo("draft");
        assertThat(sub(s).get("trial_extension_days")).isEqualTo(0);
        http.post("/admin-api/actions/" + d.body().get("id").asText() + "/cancel", Map.of(), cookie, ip);
    }

    @Test
    void g2_stateChangedAfterDryRun_refused_nothingApplied() throws Exception {
        Shop s = active("pro", "month", "test", 12);
        AdminHttp.Res d = create("cancel_at_period_end", s, Map.of());
        pg.update("UPDATE billing_subscriptions SET scheduled_plan_code = 'plus', scheduled_interval = 'month', "
                + "scheduled_plan_version = 1, scheduled_at = now() WHERE tenant_id = ?", s.tenant());
        stepUp();
        AdminHttp.Res c = confirm(d.body().get("id").asText(), s.name());
        assertThat(c.status()).as(c.raw()).isEqualTo(409);
        assertThat(c.body().get("code").asText()).isEqualTo("A4A_DRY_RUN_CHANGED");
        assertThat(sub(s).get("cancel_at_period_end")).isEqualTo(false);
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?::uuid", String.class,
                d.body().get("id").asText())).isEqualTo("failed");
    }

    @Test
    void g3_guard_billingKindsOnly_hatch20RefusesBillingKinds() throws Exception {
        Shop s = trialing();
        // A billing run: traced_admin may move it confirmed → executing → done.
        UUID billing = draftAs("trial_extend", s);
        adminDb.update("UPDATE admin_action_runs SET status = 'confirmed', confirmed_by = created_by, confirmed_at = now(), "
                + "confirm_credential_id = 'x', confirm_session_id = (SELECT id FROM admin_sessions WHERE admin_user_id = created_by ORDER BY created_at DESC LIMIT 1) WHERE id = ?", billing);
        // Hatch #20 refuses a billing kind / a billing run, before any write.
        assertThat(sqlError(() -> adminDb.queryForList("SELECT admin_purge_preview(?, 'trial_extend')", s.tenant())))
                .contains("A4A_WRONG_KIND");
        assertThat(sqlError(() -> adminDb.queryForList("SELECT admin_purge_execute(?, ?, 'purge')", billing, s.tenant())))
                .contains("A4A_WRONG_KIND");
        assertThat(sqlError(() -> adminDb.queryForList("SELECT admin_purge_execute(?, ?, 'trial_extend')", billing,
                s.tenant()))).contains("A4A_");
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?", String.class, billing))
                .isEqualTo("confirmed");
        assertThat(sub(s).get("trial_extension_days")).isEqualTo(0);
        adminDb.update("UPDATE admin_action_runs SET status = 'executing' WHERE id = ?", billing);
        adminDb.update("UPDATE admin_action_runs SET status = 'done', executed_at = now(), ended_at = now(), "
                + "result = '{}'::jsonb WHERE id = ?", billing);

        // A sign_out run: traced_admin can NOT set executing / done / result itself.
        Shop other = trialing();
        UUID signOut = adminDb.queryForObject("""
                INSERT INTO admin_action_runs (kind, tenant_id, tenant_label, params, created_by, dry_run, dry_run_hash)
                VALUES ('sign_out', ?, 'x', '{}'::jsonb, ?, '{}'::jsonb, repeat('a', 64)) RETURNING id""", UUID.class, other.tenant(),
                adminId);
        adminDb.update("UPDATE admin_action_runs SET status = 'confirmed', confirmed_by = created_by, confirmed_at = now(), "
                + "confirm_credential_id = 'x', confirm_session_id = (SELECT id FROM admin_sessions WHERE admin_user_id = created_by ORDER BY created_at DESC LIMIT 1) WHERE id = ?", signOut);
        assertThat(sqlError(() -> adminDb.update("UPDATE admin_action_runs SET status = 'executing' WHERE id = ?", signOut)))
                .isNotNull();
        assertThat(sqlError(() -> adminDb.update("UPDATE admin_action_runs SET result = '{}'::jsonb WHERE id = ?", signOut)))
                .isNotNull();
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?", String.class, signOut))
                .isEqualTo("confirmed");
        adminDb.update("UPDATE admin_action_runs SET status = 'cancelled', ended_at = now() WHERE id = ?", signOut);
    }

    @Test
    void g4_sweepSettlesStuckBillingRuns() throws Exception {
        Shop applied = trialing();
        UUID run1 = draftAs("trial_extend", applied);
        adminDb.update("UPDATE admin_action_runs SET status = 'confirmed', confirmed_by = created_by, "
                + "confirmed_at = now() - interval '20 minutes', confirm_credential_id = 'x', confirm_session_id = (SELECT id FROM admin_sessions WHERE admin_user_id = created_by ORDER BY created_at DESC LIMIT 1) WHERE id = ?", run1);
        adminDb.update("UPDATE admin_action_runs SET status = 'executing' WHERE id = ?", run1);
        pg.update("INSERT INTO billing_events (tenant_id, type, actor_type, actor_id, details) VALUES (?, 'trial_extended', "
                + "'admin', ?, jsonb_build_object('admin_run_id', ?::text))", applied.tenant(), adminId, run1.toString());
        Shop notApplied = trialing();
        UUID run2 = draftAs("trial_extend", notApplied);
        adminDb.update("UPDATE admin_action_runs SET status = 'confirmed', confirmed_by = created_by, "
                + "confirmed_at = now() - interval '20 minutes', confirm_credential_id = 'x', confirm_session_id = (SELECT id FROM admin_sessions WHERE admin_user_id = created_by ORDER BY created_at DESC LIMIT 1) WHERE id = ?", run2);
        adminDb.update("UPDATE admin_action_runs SET status = 'executing' WHERE id = ?", run2);
        assertThat(actions.settleStuckBillingRuns()).isGreaterThanOrEqualTo(2);
        assertThat(pg.queryForObject("SELECT status FROM admin_action_runs WHERE id = ?", String.class, run1)).isEqualTo("done");
        assertThat(pg.queryForObject("SELECT status || ':' || error FROM admin_action_runs WHERE id = ?", String.class, run2))
                .isEqualTo("failed:A5B_NOT_APPLIED");
    }

    @Test
    void g5_adminActorConstraint_needsRunId() {
        Shop s = trialing();
        assertThat(sqlError(() -> pg.update("INSERT INTO billing_events (tenant_id, type, actor_type, actor_id, details) "
                + "VALUES (?, 'x', 'admin', ?, '{}'::jsonb)", s.tenant(), adminId))).contains("billing_events_admin_actor");
    }

    UUID draftAs(String kind, Shop s) {
        return adminDb.queryForObject("""
                INSERT INTO admin_action_runs (kind, tenant_id, tenant_label, params, created_by, dry_run, dry_run_hash)
                VALUES (?, ?, 'x', '{}'::jsonb, ?, '{}'::jsonb, repeat('a', 64)) RETURNING id""", UUID.class, kind, s.tenant(), adminId);
    }

    static String sqlError(Runnable r) {
        try {
            r.run();
            return null;
        } catch (RuntimeException e) {
            Throwable t = e;
            StringBuilder sb = new StringBuilder();
            while (t != null) {
                sb.append(t.getMessage()).append(' ');
                t = t.getCause();
            }
            return sb.toString();
        }
    }
}
