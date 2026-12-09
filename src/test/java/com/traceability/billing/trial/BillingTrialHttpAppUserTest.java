package com.traceability.billing.trial;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.EntitlementSettings;
import com.traceability.identity.AuthService;
import com.traceability.identity.JwtService;
import com.traceability.identity.model.SignupRequest;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOAuthService;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S8 — the free trial end to end with the WHOLE app running as app_user (RLS on): the trial row at signup (web
 * and embedded) ending at {@link BillingLaunch#trialEndsAt}; the switch off → nothing; the Shopify domain claim (first
 * link claims, a domain another tenant claimed forfeits the trial, re-linking your own changes nothing, demo / review
 * never claim); Entitlements (trial → Max until the end, Free right after it even before the job; the
 * before-paid-start promise only for a tenant with no row); the end job (dry run, apply, ledger, keep step 7 days later,
 * the email once, billing off still moved without an email, demo / review untouched, a row-less tenant past its date →
 * Free row); reminders (threshold, once); /me (owner with "Choose a plan", manager without, worker nothing, the
 * announcement left out, dismiss); GET /billing's trial keys; the ops backfill.
 *
 * Revert checks (docs/PROGRESS.md, Kashier S8): the onTenantCreated hook removed → s1 red; the claim's forfeit removed →
 * c2 red; Entitlements' trial end check removed → en2 red; rule 5 back to "any free tenant" → en4 red; the end job's
 * dry-run check removed → j1 red; the includedTenant check removed from the end job → j5 red; the announcement
 * suppression removed → m1 red; the reminder threshold "≥ days left" turned into "== days left" → rm1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class BillingTrialHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final List<UUID> BILLED = IntStream.range(0, 40).mapToObj(i -> UUID.randomUUID()).toList();
    static final AtomicInteger NEXT = new AtomicInteger();
    static final String OPS = "ops-secret-s8-test";
    static final String SCOPES = "read_orders,read_products";

    static {
        POSTGRES.start();
        try (var c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.billing.enabled", () -> "false");
        r.add("traced.billing.tenants", () -> BILLED.stream().map(UUID::toString).collect(Collectors.joining(",")));
        r.add("traced.billing.announcement-enabled", () -> "true");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("traced.ops-secret", () -> OPS);
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired AuthService auth;
    @Autowired ShopifyOAuthService oauth;
    @Autowired BillingTrials trials;
    @Autowired BillingTrialSettings trialSettings;
    @Autowired BillingTrialEndService endService;
    @Autowired BillingTrialReminderService reminders;
    @Autowired Entitlements entitlements;
    @Autowired EntitlementSettings entitlementSettings;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;

    record T(UUID tenant, UUID owner) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void on() {
        trialSettings.setForTest(true, false, true);
        entitlementSettings.setForTest(true, false, false);
    }

    @AfterEach
    void off() {
        trialSettings.setForTest(false, true, false);
        entitlementSettings.setForTest(false, true, false);
        trials.setClock(Clock.systemUTC());
        reminders.setClock(Clock.systemUTC());
        entitlements.setClock(Clock.systemUTC());
    }

    // ── start ───────────────────────────────────────────────────────────────────

    @Test
    void s1_webSignup_startsTheTrial_endingAtTrialEndsAt_noLedgerRow() {
        UUID tenant = signup("s1");
        Map<String, Object> sub = pg.queryForMap("SELECT state, plan_code, trial_ends_at, trial_started_at "
            + "FROM billing_subscriptions WHERE tenant_id = ?", tenant);
        Timestamp created = pg.queryForObject("SELECT created_at FROM tenants WHERE id = ?", Timestamp.class, tenant);
        assertThat(sub.get("state")).isEqualTo("trialing");
        assertThat(sub.get("plan_code")).isEqualTo("max");
        assertThat(sub.get("trial_started_at")).isNotNull();
        assertThat(((Timestamp) sub.get("trial_ends_at")).toInstant())
            .isEqualTo(BillingLaunch.trialEndsAt(created.toInstant()));
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ?", Integer.class, tenant))
            .isZero();
    }

    @Test
    void s2_switchOff_signupWritesNoRow() {
        trialSettings.setForTest(false, true, false);
        UUID tenant = signup("s2");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_subscriptions WHERE tenant_id = ?", Integer.class,
            tenant)).isZero();
    }

    // ── claims ──────────────────────────────────────────────────────────────────

    @Test
    void c1_embeddedSignup_claimsTheShop_andKeepsTheTrial() {
        String shop = shop("c1");
        UUID tenant = embeddedSignup("c1", shop);
        assertThat(claimOwner(shop)).isEqualTo(tenant);
        assertThat(state(tenant)).isEqualTo("trialing");
    }

    @Test
    void c2_aShopAlreadyClaimed_forfeitsTheTrial_ledgerRow() {
        String shop = shop("c2");
        UUID first = embeddedSignup("c2a", shop);
        // The first tenant's store row goes (review reset / ops store switch); its claim stays forever.
        pg.update("DELETE FROM stores WHERE tenant_id = ?", first);
        UUID second = embeddedSignup("c2b", shop);
        assertThat(claimOwner(shop)).isEqualTo(first);
        Map<String, Object> sub = pg.queryForMap("SELECT state, trial_end_reason, trial_ended_at, trial_ends_at "
            + "FROM billing_subscriptions WHERE tenant_id = ?", second);
        assertThat(sub.get("state")).isEqualTo("free");
        assertThat(sub.get("trial_end_reason")).isEqualTo("shop_already_claimed");
        assertThat(sub.get("trial_ended_at")).isNotNull();
        assertThat(sub.get("trial_ends_at")).isNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND type = 'trial_forfeited'",
            Integer.class, second)).isEqualTo(1);
        assertThat(state(first)).isEqualTo("trialing");
    }

    @Test
    void c3_pendingLink_ofAnotherTenantsClaimedShop_forfeits_ownReclaimChangesNothing() {
        String shop = shop("c3");
        UUID first = embeddedSignup("c3a", shop);
        pg.update("DELETE FROM stores WHERE tenant_id = ?", first);
        UUID second = signup("c3b");
        oauth.linkPendingShop(second, shop, tokens());
        assertThat(state(second)).isEqualTo("free");

        // The first tenant re-links its own shop (a reinstall): nothing changes, no second claim, trial unchanged.
        pg.update("DELETE FROM stores WHERE tenant_id = ?", second);
        Timestamp end = pg.queryForObject("SELECT trial_ends_at FROM billing_subscriptions WHERE tenant_id = ?",
            Timestamp.class, first);
        oauth.linkPendingShop(first, shop, tokens());
        assertThat(state(first)).isEqualTo("trialing");
        assertThat(pg.queryForObject("SELECT trial_ends_at FROM billing_subscriptions WHERE tenant_id = ?",
            Timestamp.class, first)).isEqualTo(end);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_trial_claims WHERE shop_domain = ?", Integer.class,
            shop)).isEqualTo(1);
    }

    @Test
    void c4_demoAndReview_neverClaim() {
        T review = tenant(null);
        pg.update("INSERT INTO tenant_courier_simulation (tenant_id) VALUES (?)", review.tenant());
        assertThat(asTenant(review.tenant(), () -> trials.claimShop(review.tenant(), shop("c4r"))))
            .isEqualTo(BillingTrials.Claim.SKIPPED);
        T demo = tenant(null);
        pg.update("UPDATE tenants SET is_demo = true WHERE id = ?", demo.tenant());
        assertThat(asTenant(demo.tenant(), () -> trials.claimShop(demo.tenant(), shop("c4d"))))
            .isEqualTo(BillingTrials.Claim.SKIPPED);
        pg.update("UPDATE tenants SET is_demo = false WHERE id = ?", demo.tenant());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_trial_claims WHERE tenant_id IN (?, ?)",
            Integer.class, review.tenant(), demo.tenant())).isZero();
    }

    @Test
    void c5_anotherTenantsClaim_isInvisibleUnderRls() {
        String shop = shop("c5");
        UUID first = embeddedSignup("c5", shop);
        T other = tenant(null);
        assertThat(asTenant(other.tenant(), () -> appJdbc.queryForObject(
            "SELECT count(*) FROM billing_trial_claims WHERE shop_domain = ?", Integer.class, shop))).isZero();
        assertThat(asTenant(first, () -> appJdbc.queryForObject(
            "SELECT count(*) FROM billing_trial_claims WHERE shop_domain = ?", Integer.class, shop))).isEqualTo(1);
    }

    // ── entitlements ────────────────────────────────────────────────────────────

    @Test
    void en1_trialRunning_isMax() {
        T t = tenant("now() + interval '5 days'");
        assertThat(effective(t).source()).isEqualTo("trial");
    }

    @Test
    void en2_trialPastItsEnd_isFree_beforeTheJobRan() {
        T t = tenant("now() - interval '1 minute'");
        Entitlements.Effective e = effective(t);
        assertThat(e.source()).isEqualTo("free");
        assertThat(e.planCode()).isEqualTo("free");
        assertThat(state(t.tenant())).isEqualTo("trialing");
    }

    @Test
    void en3_noRow_beforePaidStart_unlimited_afterIt_free() {
        T t = tenant(null);   // created 2026-11-01 → paid start 2026-12-10
        entitlements.setClock(Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), BillingLaunch.CAIRO));
        assertThat(effective(t).source()).isEqualTo("before_paid_start");
        // paid-start day (2026-12-09): the whole of 10 Dec stays unlimited; Free from 11 Dec 03:00 Cairo (01:00 UTC)
        entitlements.setClock(Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), BillingLaunch.CAIRO));
        assertThat(effective(t).source()).isEqualTo("before_paid_start");
        entitlements.setClock(Clock.fixed(Instant.parse("2026-12-11T01:00:00Z"), BillingLaunch.CAIRO));
        assertThat(effective(t).source()).isEqualTo("free");
    }

    @Test
    void en4_aFreeRow_neverGetsTheBeforePaidStartPromise() {
        T t = tenant(null);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ended_at, "
            + "trial_end_reason) VALUES (?, 'free', 'free', 'month', 1, now(), 'shop_already_claimed')", t.tenant());
        entitlements.setClock(Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), BillingLaunch.CAIRO));
        assertThat(effective(t).source()).isEqualTo("free");
    }

    // ── the end job ─────────────────────────────────────────────────────────────

    @Test
    void j1_dryRun_logsAndWritesNothing(CapturedOutput out) {
        trialSettings.setForTest(true, true, true);
        T t = tenant("now() - interval '2 hours'");
        endService.runAt(Instant.now(), "test");
        assertThat(out.getAll()).contains("trial end WOULD MOVE tenant=" + t.tenant());
        assertThat(state(t.tenant())).isEqualTo("trialing");
        assertThat(events(t.tenant(), "trial_ended")).isZero();
    }

    @Test
    void j2_apply_movesToFree_ledger_keepStep7DaysLater_emailOnce() {
        T t = tenant("now() - interval '2 hours'");
        Timestamp end = pg.queryForObject("SELECT trial_ends_at FROM billing_subscriptions WHERE tenant_id = ?",
            Timestamp.class, t.tenant());
        endService.runAt(Instant.now(), "test");
        Map<String, Object> sub = pg.queryForMap("SELECT state, plan_code, trial_end_reason, trial_ends_at "
            + "FROM billing_subscriptions WHERE tenant_id = ?", t.tenant());
        assertThat(sub.get("state")).isEqualTo("free");
        assertThat(sub.get("trial_end_reason")).isEqualTo("expired");
        assertThat(sub.get("trial_ends_at")).isNull();
        assertThat(events(t.tenant(), "trial_ended")).isEqualTo(1);
        Map<String, Object> run = pg.queryForMap("SELECT trigger, status, due_at FROM billing_keep_runs WHERE tenant_id = ?",
            t.tenant());
        assertThat(run.get("trigger")).isEqualTo("trial_end");
        assertThat(run.get("status")).isEqualTo("pending");
        assertThat(((Timestamp) run.get("due_at")).toInstant()).isEqualTo(end.toInstant().plus(Duration.ofDays(7)));
        assertThat(notices(t.tenant(), "trial_ended")).isEqualTo(1);

        endService.runAt(Instant.now(), "test");   // a second run changes nothing
        assertThat(events(t.tenant(), "trial_ended")).isEqualTo(1);
        assertThat(notices(t.tenant(), "trial_ended")).isEqualTo(1);
    }

    @Test
    void j3_billingOffForTheTenant_stillMoved_noEmail() {
        T t = tenantWithId(UUID.randomUUID(), "now() - interval '2 hours'");   // not in BILLED
        endService.runAt(Instant.now(), "test");
        assertThat(state(t.tenant())).isEqualTo("free");
        assertThat(notices(t.tenant(), "trial_ended")).isZero();
    }

    @Test
    void j4_notEndedYet_orAlreadyPaid_untouched() {
        T running = tenant("now() + interval '1 hour'");
        T paid = tenant(null);
        pg.update("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', 'plus', 'month', 1, 'test', now() - interval '1 day', now() + interval '29 days',
                now() - interval '1 day')
            """, paid.tenant());
        endService.runAt(Instant.now(), "test");
        assertThat(state(running.tenant())).isEqualTo("trialing");
        assertThat(state(paid.tenant())).isEqualTo("active");
    }

    @Test
    void j5_demoAndReview_neverMoved() {
        T review = tenant("now() - interval '2 hours'");
        pg.update("INSERT INTO tenant_courier_simulation (tenant_id) VALUES (?)", review.tenant());
        T demo = tenant("now() - interval '2 hours'");
        pg.update("UPDATE tenants SET is_demo = true WHERE id = ?", demo.tenant());
        endService.runAt(Instant.now(), "test");
        pg.update("UPDATE tenants SET is_demo = false WHERE id = ?", demo.tenant());
        assertThat(state(review.tenant())).isEqualTo("trialing");
        assertThat(state(demo.tenant())).isEqualTo("trialing");
    }

    @Test
    void j6_rowlessTenant_pastItsPaidStart_getsAFreeRow_keepStep_noEmail() {
        T t = tenant(null);   // created 2026-11-01 → paid start 2026-12-10 → moved at 11 Dec 03:00 Cairo (paid-start day)
        endService.runAt(Instant.parse("2026-12-11T01:00:00Z"), "test");
        Map<String, Object> sub = pg.queryForMap("SELECT state, plan_code, trial_end_reason FROM billing_subscriptions "
            + "WHERE tenant_id = ?", t.tenant());
        assertThat(sub.get("state")).isEqualTo("free");
        assertThat(sub.get("trial_end_reason")).isNull();
        assertThat(events(t.tenant(), "moved_to_free_at_paid_start")).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT trigger FROM billing_keep_runs WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("trial_end");
        assertThat(notices(t.tenant(), "trial_ended")).isZero();
    }

    @Test
    void j7_switchOff_nothing() {
        trialSettings.setForTest(false, false, true);
        T t = tenant("now() - interval '2 hours'");
        assertThat(endService.runAt(Instant.now(), "test").candidates()).isZero();
        assertThat(state(t.tenant())).isEqualTo("trialing");
    }

    // ── reminders ───────────────────────────────────────────────────────────────

    @Test
    void rm1_twoDaysLeft_sendsThe3DayReminder_once() {
        T t = tenant(null);
        Instant end = LocalDate.now(BillingLaunch.CAIRO).plusDays(2).atStartOfDay(BillingLaunch.CAIRO).toInstant();
        trialRow(t, end);
        reminders.run();
        reminders.run();
        List<String> keys = pg.queryForList("SELECT notice_key FROM billing_notices WHERE tenant_id = ? "
            + "AND kind = 'trial_reminder'", String.class, t.tenant());
        assertThat(keys).containsExactly("T3:" + end.atZone(BillingLaunch.CAIRO).toLocalDate());
    }

    @Test
    void rm2_tenDaysLeft_noReminder_andNoticesOff_noReminder() {
        T far = tenant(null);
        trialRow(far, LocalDate.now(BillingLaunch.CAIRO).plusDays(10).atStartOfDay(BillingLaunch.CAIRO).toInstant());
        T off = tenant(null);
        trialRow(off, LocalDate.now(BillingLaunch.CAIRO).plusDays(1).atStartOfDay(BillingLaunch.CAIRO).toInstant());
        trialSettings.setForTest(true, false, false);
        reminders.run();
        trialSettings.setForTest(true, false, true);
        assertThat(notices(off.tenant(), "trial_reminder")).isZero();
        reminders.run();
        assertThat(notices(far.tenant(), "trial_reminder")).isZero();
        assertThat(notices(off.tenant(), "trial_reminder")).isEqualTo(1);
    }

    // ── /me and the bar ─────────────────────────────────────────────────────────

    @Test
    void m1_owner_seesTheTrialBar_withChoosePlan_andNoAnnouncement() {
        T t = tenant("now() + interval '6 days'");
        // Signed up today → the announcement would be on (its date is ahead) — the trial bar replaces it.
        pg.update("UPDATE tenants SET created_at = now() WHERE id = ?", t.tenant());
        JsonNode me = me(owner(t));
        assertThat(me.path("billingTrial").path("canChoosePlan").asBoolean()).isTrue();
        assertThat(me.path("billingTrial").path("showBar").asBoolean()).isTrue();
        assertThat(me.has("paidPlansAnnouncement")).isFalse();
    }

    @Test
    void m2_manager_withoutChoosePlan_worker_nothing() {
        T t = tenant("now() + interval '6 days'");
        UUID manager = user(t, "manager");
        UUID worker = user(t, "worker");
        JsonNode m = me(jwt.issueAccessToken(manager, t.tenant(), "manager"));
        assertThat(m.path("billingTrial").path("canChoosePlan").asBoolean()).isFalse();
        JsonNode w = me(jwt.issueAccessToken(worker, t.tenant(), "worker"));
        assertThat(w.has("billingTrial")).isFalse();
        assertThat(w.has("paidPlansAnnouncement")).isFalse();
        assertThat(send(HttpMethod.POST, "/api/v1/me/billing-trial", jwt.issueAccessToken(worker, t.tenant(), "worker"),
            "{\"action\":\"bar_dismissed\"}").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void m3_dismiss_hidesTheBar_forThatUserOnly() {
        T t = tenant("now() + interval '12 days'");
        UUID manager = user(t, "manager");
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/me/billing-trial", owner(t),
            "{\"action\":\"bar_dismissed\"}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(res).path("showBar").asBoolean()).isFalse();
        assertThat(me(owner(t)).path("billingTrial").path("showBar").asBoolean()).isFalse();
        assertThat(me(jwt.issueAccessToken(manager, t.tenant(), "manager")).path("billingTrial").path("showBar")
            .asBoolean()).isTrue();
        assertThat(send(HttpMethod.POST, "/api/v1/me/billing-trial", owner(t), "{\"action\":\"other\"}")
            .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void m4_switchOff_noBar_announcementBack() {
        T t = tenant("now() + interval '6 days'");
        trialSettings.setForTest(false, true, false);
        JsonNode me = me(owner(t));
        assertThat(me.has("billingTrial")).isFalse();
        assertThat(send(HttpMethod.POST, "/api/v1/me/billing-trial", owner(t), "{\"action\":\"bar_dismissed\"}")
            .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── GET /billing ────────────────────────────────────────────────────────────

    @Test
    void b1_billingPage_trialKeys_noTrial_beforePaidStart() {
        T trial = tenant("now() + interval '6 days'");
        JsonNode a = json(send(HttpMethod.GET, "/api/v1/billing", owner(trial), null));
        assertThat(a.path("trial").path("daysLeft").asInt()).isBetween(5, 7);
        assertThat(a.path("trial").path("lastDay").asText())
            .isEqualTo(LocalDate.parse(a.path("trial").path("paidStartDate").asText()).minusDays(1).toString());

        T claimed = tenant(null);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ended_at, "
            + "trial_end_reason) VALUES (?, 'free', 'free', 'month', 1, now(), 'shop_already_claimed')", claimed.tenant());
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", owner(claimed), null)).path("noTrial").asText())
            .isEqualTo("shop_already_claimed");

        T legacy = tenant(null);
        pg.update("UPDATE tenants SET created_at = now() WHERE id = ?", legacy.tenant());
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", owner(legacy), null)).has("beforePaidStart")).isTrue();

        trialSettings.setForTest(false, true, false);
        JsonNode offPage = json(send(HttpMethod.GET, "/api/v1/billing", owner(trial), null));
        assertThat(offPage.has("trial")).isFalse();
        assertThat(offPage.has("beforePaidStart")).isFalse();
    }

    // ── ops backfill ────────────────────────────────────────────────────────────

    @Test
    void o1_backfill_dryRunListsOnlyFromThe27th_applyWrites_rerunWritesNothing() {
        T early = tenant(null);   // 2026-11-01
        T late = tenant(null);
        pg.update("UPDATE tenants SET created_at = now() - interval '1 day' WHERE id = ?", late.tenant());

        ResponseEntity<String> dry = ops("{}");
        assertThat(dry.getStatusCode()).as(dry.getBody()).isEqualTo(HttpStatus.OK);
        String ids = json(dry).path("tenants").toString();
        assertThat(ids).contains(late.tenant().toString()).doesNotContain(early.tenant().toString());
        assertThat(state(late.tenant())).isNull();

        assertThat(json(ops("{\"apply\":true}")).path("created").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(state(late.tenant())).isEqualTo("trialing");
        assertThat(state(early.tenant())).isNull();
        Timestamp created = pg.queryForObject("SELECT created_at FROM tenants WHERE id = ?", Timestamp.class, late.tenant());
        assertThat(pg.queryForObject("SELECT trial_ends_at FROM billing_subscriptions WHERE tenant_id = ?",
            Timestamp.class, late.tenant()).toInstant()).isEqualTo(BillingLaunch.trialEndsAt(created.toInstant()));
        assertThat(json(ops("{\"apply\":true}")).path("tenants").toString()).doesNotContain(late.tenant().toString());

        trialSettings.setForTest(false, true, false);
        assertThat(ops("{}").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        assertThat(rest.exchange("http://localhost:" + port + "/api/v1/ops/billing/trial-backfill", HttpMethod.POST,
            new HttpEntity<>("{}", h), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    UUID signup(String tag) {
        String email = "s8-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6) + "@test.local";
        auth.signup(new SignupRequest("S8 " + tag, "Owner", email, "01012345678", "password123", true));
        return pg.queryForObject("SELECT tenant_id FROM users WHERE email = ?", UUID.class, email);
    }

    UUID embeddedSignup(String tag, String shop) {
        String email = "s8-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6) + "@test.local";
        AuthService.CreatedAccount a = auth.createAccount(
            new SignupRequest("S8 " + tag, "Owner", email, "01012345678", "password123", true), "+201012345678",
            null, null, tid -> oauth.insertStoreInCurrentTransaction(tid, shop, tokens()));
        return a.tenantId();
    }

    static ShopifyGateway.TokenResponse tokens() {
        return new ShopifyGateway.TokenResponse("shpat_s8", "shprt_s8", 3600L, 7776000L, SCOPES);
    }

    static String shop(String tag) {
        return "s8-" + tag + "-" + UUID.randomUUID().toString().substring(0, 8) + ".myshopify.com";
    }

    /** A billed tenant created 2026-11-01; {@code trialEndsSql} non-null → a trialing row ending then. */
    T tenant(String trialEndsSql) {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), trialEndsSql);
    }

    T tenantWithId(UUID tenant, String trialEndsSql) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, '2026-11-01T10:00:00Z')", tenant,
            "S8 " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (gen_random_uuid(), ?, 'Main Warehouse', true, true)", tenant);
        if (trialEndsSql != null) {
            pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, "
                + "trial_started_at, trial_ends_at) VALUES (?, 'trialing', 'max', 'month', 1, now(), " + trialEndsSql + ")",
                tenant);
        }
        return new T(tenant, owner);
    }

    void trialRow(T t, Instant end) {
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, "
            + "trial_started_at, trial_ends_at) VALUES (?, 'trialing', 'max', 'month', 1, now(), ?)", t.tenant(),
            Timestamp.from(end));
    }

    UUID user(T t, String role) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, pin_code) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true, 'x')", id, t.tenant(), role, role + "-" + id + "@test.local",
            role);
        return id;
    }

    String state(UUID tenant) {
        List<String> s = pg.queryForList("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class,
            tenant);
        return s.isEmpty() ? null : s.get(0);
    }

    UUID claimOwner(String shop) {
        List<UUID> s = pg.queryForList("SELECT tenant_id FROM billing_trial_claims WHERE shop_domain = ?", UUID.class,
            shop);
        return s.isEmpty() ? null : s.get(0);
    }

    int events(UUID tenant, String type) {
        return pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND type = ?", Integer.class,
            tenant, type);
    }

    int notices(UUID tenant, String kind) {
        return pg.queryForObject("SELECT count(*) FROM billing_notices WHERE tenant_id = ? AND kind = ?", Integer.class,
            tenant, kind);
    }

    Entitlements.Effective effective(T t) {
        return asTenant(t.tenant(), () -> entitlements.effective(t.tenant()));
    }

    <R> R asTenant(UUID tenant, java.util.function.Supplier<R> s) {
        TransactionTemplate tx = new TransactionTemplate(txm);
        return TenantContext.runAs(tenant, () -> tx.execute(st -> s.get()));
    }

    String owner(T t) {
        return jwt.issueAccessToken(t.owner(), t.tenant(), "owner");
    }

    JsonNode me(String bearer) {
        ResponseEntity<String> res = send(HttpMethod.GET, "/api/v1/me", bearer, null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        return json(res);
    }

    ResponseEntity<String> ops(String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Ops-Secret", OPS);
        return rest.exchange("http://localhost:" + port + "/api/v1/ops/billing/trial-backfill", HttpMethod.POST,
            new HttpEntity<>(body, h), String.class);
    }

    ResponseEntity<String> send(HttpMethod method, String path, String bearer, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) h.setBearerAuth(bearer);
        return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> res) {
        try {
            return M.readTree(res.getBody() == null ? "{}" : res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
