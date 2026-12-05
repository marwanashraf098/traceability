package com.traceability.billing.testtools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.recovery.BillingDowngrade;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Billing test tools X1–X4 with the WHOLE app running as app_user (RLS on), Kashier in TEST mode, billing on only for
 * the tenants listed in {@code traced.billing.tenants} (the prod shape). Live-mode and switch-off refusals: the
 * database-free {@link BillingTestToolsLiveGuardTest}.
 *
 * Revert checks (docs/PROGRESS.md): drop the rollout check from {@link BillingTestTools#gate} → r1 red; drop the
 * live-row check → r2 red; a dry run that writes → d1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingTestToolsHttpAppUserTest {

    static final String TOKEN = "fake-card-token-tools-4410";
    static final String AGREEMENT = "fake-agreement-tools-9921";
    static final String OPS = "ops-secret-tools-test";

    /** Rollout tenants (fixed: the list is read at startup). */
    static final List<UUID> ROLLOUT = new ArrayList<>();
    static {
        for (int i = 0; i < 24; i++) ROLLOUT.add(UUID.randomUUID());
    }
    int nextRollout = 0;

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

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
        r.add("traced.billing.tenants", () -> String.join(",", ROLLOUT.stream().map(UUID::toString).toList()));
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test" + KashierConfig.WEBHOOK_PATH);
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("traced.billing.test-tools.enabled", () -> "true");
        r.add("traced.billing.notices.enabled", () -> "true");
        r.add("traced.billing.trial.enabled", () -> "true");
        r.add("traced.billing.trial.notices-enabled", () -> "true");
        r.add("traced.ops-secret", () -> OPS);
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired BillingCardCipher cipher;
    @Autowired BillingRecoverySettings recovery;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean KashierOrderLookup webhookLookup;
    @MockBean BillingKashier sessions;
    @MockBean BillingRenewalKashier kashier;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;

    record Fixture(UUID tenant, UUID sub, UUID pm) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void resetMocks() {
        reset(sessions, kashier, jobScheduler, email);
    }

    // ── refusals ────────────────────────────────────────────────────────────────

    /** Every tool and every variant, for one tenant. */
    List<Map<String, Object>> everyCall(UUID tenant, boolean apply) {
        List<Map<String, Object>> calls = new ArrayList<>();
        calls.add(call("delete-card-token", tenant, apply, Map.of()));
        calls.add(call("end-period-now", tenant, apply, Map.of()));
        for (String what : BillingTestTools.BACKDATE) calls.add(call("backdate", tenant, apply, Map.of("what", what)));
        for (String job : BillingTestTools.JOBS) calls.add(call("run-daily", tenant, apply, Map.of("job", job)));
        return calls;
    }

    @Test
    void r1_tenantNotInTheRollout_everyTool_409_nothingChanged_noKashierCall() {
        Fixture f = activeSubscription(UUID.randomUUID(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        String before = snapshot(f.tenant());
        for (Map<String, Object> c : everyCall(f.tenant(), true)) {
            ResponseEntity<Map> res = post(c);
            assertThat(res.getStatusCode()).as(c.toString()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(res.getBody()).as(c.toString()).containsEntry("code", "NOT_IN_ROLLOUT");
        }
        assertThat(snapshot(f.tenant())).isEqualTo(before);
        verify(sessions, never()).deleteToken(anyString(), anyString());
    }

    @Test
    void r2_rolloutTenant_withALiveModeRow_everyTool_409_nothingChanged() {
        Fixture f = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'live', ?)",
            f.tenant(), "live-" + CustomerReferences.forTenant(f.tenant()));
        String before = snapshot(f.tenant());
        for (Map<String, Object> c : everyCall(f.tenant(), true)) {
            ResponseEntity<Map> res = post(c);
            assertThat(res.getStatusCode()).as(c.toString()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(res.getBody()).as(c.toString()).containsEntry("code", "LIVE_SUBSCRIPTION_REFUSED");
        }
        assertThat(snapshot(f.tenant())).isEqualTo(before);
        verify(sessions, never()).deleteToken(anyString(), anyString());
    }

    @Test
    void o1_noOrWrongOpsSecret_refused() {
        Fixture f = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> none = rest.postForEntity(url("end-period-now"),
            new HttpEntity<>(Map.of("tenantId", f.tenant().toString(), "apply", true), h), Map.class);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        h.set("X-Ops-Secret", "wrong");
        ResponseEntity<Map> wrong = rest.postForEntity(url("end-period-now"),
            new HttpEntity<>(Map.of("tenantId", f.tenant().toString(), "apply", true), h), Map.class);
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ledger(f.tenant())).isEmpty();
    }

    // ── dry run ─────────────────────────────────────────────────────────────────

    @Test
    void d1_dryRun_everyTool_answers_writesNothing_callsNoKashier() {
        UUID tenant = rolloutTenant();
        Fixture f = activeSubscription(tenant, OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        String before = snapshot(tenant);
        int ok = 0;
        for (Map<String, Object> c : everyCall(tenant, false)) {
            ResponseEntity<Map> res = post(c);
            if (res.getStatusCode() == HttpStatus.OK) {
                ok++;
                assertThat(res.getBody()).containsEntry("apply", false);
            }
        }
        assertThat(ok).as("delete-card-token, end-period-now, card_expiry and the three jobs").isEqualTo(6);
        // past_due_since / trial_ends_at need another state — their dry runs on the right state:
        Fixture pd = pastDue(rolloutTenant());
        Fixture tr = trialing(rolloutTenant(), Instant.now().plus(Duration.ofDays(5)));
        String pdBefore = snapshot(pd.tenant()), trBefore = snapshot(tr.tenant());
        assertThat(post(call("backdate", pd.tenant(), false, Map.of("what", "past_due_since"))).getStatusCode())
            .isEqualTo(HttpStatus.OK);
        assertThat(post(call("backdate", tr.tenant(), false, Map.of("what", "trial_ends_at", "days", 3)))
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(snapshot(tenant)).isEqualTo(before);
        assertThat(snapshot(pd.tenant())).isEqualTo(pdBefore);
        assertThat(snapshot(tr.tenant())).isEqualTo(trBefore);
        verify(sessions, never()).deleteToken(anyString(), anyString());
        assertThat(f).isNotNull();
    }

    // ── X1 ──────────────────────────────────────────────────────────────────────

    @Test
    void x1_deleteCardToken_oneKashierCall_noTransactionOpen_cardStaysActive_oneLedgerRow_noToken() {
        Fixture f = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        AtomicBoolean txOpen = new AtomicBoolean(true);
        doAnswer(inv -> {
            txOpen.set(TransactionSynchronizationManager.isActualTransactionActive());
            return new KashierClient.DeleteResult(KashierClient.DeleteOutcome.DELETED, 200, null);
        }).when(sessions).deleteToken(anyString(), anyString());

        ResponseEntity<Map> res = post(call("delete-card-token", f.tenant(), true, Map.of()));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).containsEntry("outcome", "DELETED");
        verify(sessions, times(1)).deleteToken(TOKEN, CustomerReferences.forTenant(f.tenant()));
        assertThat(txOpen.get()).as("Kashier called with no DB transaction open").isFalse();
        assertThat(pg.queryForObject("SELECT status FROM billing_payment_methods WHERE id = ?", String.class, f.pm()))
            .isEqualTo("active");
        List<Map<String, Object>> l = ledger(f.tenant());
        assertThat(l).hasSize(1);
        assertThat(l.get(0)).containsEntry("type", "test_tool_delete_card_token").containsEntry("actor_type", "ops");
        assertThat(l.get(0).get("details").toString()).doesNotContain(TOKEN).doesNotContain(AGREEMENT);
        assertThat(M.valueToTree(res.getBody()).toString()).doesNotContain(TOKEN);
    }

    @Test
    void x1b_attemptInFlight_refused_noKashierCall() {
        Fixture f = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        inFlightAttempt(f);
        ResponseEntity<Map> res = post(call("delete-card-token", f.tenant(), true, Map.of()));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(res.getBody()).containsEntry("code", "ATTEMPT_IN_FLIGHT");
        verify(sessions, never()).deleteToken(anyString(), anyString());
    }

    @Test
    void x1c_kashierRefuses_502_cardStaysActive_ledgerRecordsTheOutcome() {
        Fixture f = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        doAnswer(inv -> new KashierClient.DeleteResult(KashierClient.DeleteOutcome.REJECTED, 400, "invalid_card"))
            .when(sessions).deleteToken(anyString(), anyString());
        ResponseEntity<Map> res = post(call("delete-card-token", f.tenant(), true, Map.of()));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(res.getBody()).containsEntry("code", "KASHIER_DELETE_FAILED").containsEntry("outcome", "REJECTED");
        assertThat(ledger(f.tenant())).hasSize(1);
    }

    // ── X2 ──────────────────────────────────────────────────────────────────────

    @Test
    void x2_endPeriodNow_reanchors_nextBoundaryOneMonthLater_otherTenantUntouched() {
        Fixture f = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(20));
        Fixture other = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(20));
        String otherBefore = snapshot(other.tenant());
        Instant before = Instant.now();

        ResponseEntity<Map> res = post(call("end-period-now", f.tenant(), true, Map.of()));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> s = pg.queryForMap("SELECT state, anchor_at, current_period_start, current_period_end "
            + "FROM billing_subscriptions WHERE id = ?", f.sub());
        OffsetDateTime end = odt(s.get("current_period_end"));
        assertThat(end.toInstant()).isBefore(Instant.now()).isAfter(before.minus(Duration.ofMinutes(2)));
        assertThat(odt(s.get("anchor_at"))).isEqualTo(end);
        assertThat(odt(s.get("current_period_start"))).isEqualTo(BillingTestTools.previousBoundary(end, "month"));
        assertThat(s.get("state")).isEqualTo("active");
        // The renewal's next period: [end, end + 1 calendar month in Cairo].
        assertThat(BillingPeriods.nextBoundary(end, "month", end)).isEqualTo(BillingPeriods.boundary(end, "month", 1));
        assertThat(ledger(f.tenant())).extracting(m -> m.get("type")).containsExactly("test_tool_end_period_now");
        assertThat(snapshot(other.tenant())).isEqualTo(otherBefore);

        ResponseEntity<Map> in10 = post(call("end-period-now", other.tenant(), true, Map.of("inDays", 10)));
        assertThat(in10.getStatusCode()).isEqualTo(HttpStatus.OK);
        OffsetDateTime end10 = pg.queryForObject("SELECT current_period_end FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, other.sub());
        assertThat(Duration.between(Instant.now(), end10.toInstant()).toHours()).isBetween(239L, 240L);
    }

    @Test
    void x2b_refusals_notActive_inFlight_openPeriod_badDays() {
        Fixture tr = trialing(rolloutTenant(), Instant.now().plus(Duration.ofDays(5)));
        assertThat(post(call("end-period-now", tr.tenant(), true, Map.of())).getBody()).containsEntry("code", "NOT_ACTIVE");

        Fixture f = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        assertThat(post(call("end-period-now", f.tenant(), true, Map.of("inDays", 61))).getBody())
            .containsEntry("code", "BAD_DAYS");
        UUID period = openPeriod(f);
        String before = snapshot(f.tenant());
        assertThat(post(call("end-period-now", f.tenant(), true, Map.of())).getBody()).containsEntry("code", "OPEN_PERIOD");
        inFlightAttempt(f, period);
        assertThat(post(call("end-period-now", f.tenant(), true, Map.of())).getBody())
            .containsEntry("code", "ATTEMPT_IN_FLIGHT");
        assertThat(ledger(f.tenant())).isEmpty();
        assertThat(before).isNotNull();
    }

    // ── X3 ──────────────────────────────────────────────────────────────────────

    @Test
    void x3a_pastDueSince_downgradeTimeAlreadyPassed() {
        Fixture f = pastDue(rolloutTenant());
        ResponseEntity<Map> res = post(call("backdate", f.tenant(), true, Map.of("what", "past_due_since")));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        OffsetDateTime since = pg.queryForObject("SELECT past_due_since FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub());
        assertThat(BillingDowngrade.downgradeAt(since.toInstant(), recovery.downgradeMinGrace())).isBefore(Instant.now());
        assertThat(pg.queryForObject("SELECT state FROM billing_subscriptions WHERE id = ?", String.class, f.sub()))
            .isEqualTo("past_due");
        assertThat(ledger(f.tenant())).extracting(m -> m.get("type")).containsExactly("test_tool_backdate");
        // Not past_due → refused.
        Fixture a = activeSubscription(rolloutTenant(), OffsetDateTime.now(ZoneOffset.UTC).plusDays(10));
        assertThat(post(call("backdate", a.tenant(), true, Map.of("what", "past_due_since"))).getBody())
            .containsEntry("code", "NOT_PAST_DUE");
    }

    @Test
    void x3b_trialEnd_daysAhead_thenNow() {
        Fixture f = trialing(rolloutTenant(), Instant.now().plus(Duration.ofDays(14)));
        assertThat(post(call("backdate", f.tenant(), true, Map.of("what", "trial_ends_at", "days", 3)))
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        OffsetDateTime e3 = pg.queryForObject("SELECT trial_ends_at FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub());
        assertThat(Duration.between(Instant.now(), e3.toInstant()).toHours()).isBetween(71L, 72L);
        assertThat(post(call("backdate", f.tenant(), true, Map.of("what", "trial_ends_at", "days", 0)))
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        OffsetDateTime e0 = pg.queryForObject("SELECT trial_ends_at FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub());
        assertThat(e0.toInstant()).isBefore(Instant.now());
        assertThat(pg.queryForObject("SELECT state FROM billing_subscriptions WHERE id = ?", String.class, f.sub()))
            .isEqualTo("trialing");
        assertThat(ledger(f.tenant())).hasSize(2);
    }

    @Test
    void x3c_cardExpiry_monthBeforeTheRenewal_thenX4_queuesTheNotice() {
        OffsetDateTime renewal = OffsetDateTime.now(ZoneOffset.UTC).plusDays(10);
        Fixture f = activeSubscription(rolloutTenant(), renewal);
        assertThat(post(call("backdate", f.tenant(), true, Map.of("what", "card_expiry"))).getStatusCode())
            .isEqualTo(HttpStatus.OK);
        YearMonth want = YearMonth.from(renewal.atZoneSameInstant(BillingPeriods.CAIRO)).minusMonths(1);
        Map<String, Object> pm = pg.queryForMap("SELECT exp_month, exp_year FROM billing_payment_methods WHERE id = ?",
            f.pm());
        assertThat(((Number) pm.get("exp_month")).intValue()).isEqualTo(want.getMonthValue());
        assertThat(((Number) pm.get("exp_year")).intValue()).isEqualTo(want.getYear());

        ResponseEntity<Map> run = post(call("run-daily", f.tenant(), true, Map.of("job", "card-expiry")));
        assertThat(run.getStatusCode()).as(String.valueOf(run.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(run.getBody()).containsEntry("queued", 1);
        assertThat(pg.queryForList("SELECT kind FROM billing_notices WHERE tenant_id = ?", String.class, f.tenant()))
            .containsExactly("card_expiring");
        // The same notice key: a second run queues nothing.
        assertThat(post(call("run-daily", f.tenant(), true, Map.of("job", "card-expiry"))).getBody())
            .containsEntry("queued", 0);
        // Explicit month / year (restore).
        assertThat(post(call("backdate", f.tenant(), true, Map.of("what", "card_expiry", "month", 6, "year", 2027)))
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT exp_year FROM billing_payment_methods WHERE id = ?", Integer.class, f.pm()))
            .isEqualTo(2027);
    }

    // ── X4 ──────────────────────────────────────────────────────────────────────

    @Test
    void x4_trialReminders_threeDaysLeft_T3_once() {
        Fixture f = trialing(rolloutTenant(), Instant.now().plus(Duration.ofDays(14)));
        addOwner(f.tenant());
        post(call("backdate", f.tenant(), true, Map.of("what", "trial_ends_at", "days", 3)));
        ResponseEntity<Map> res = post(call("run-daily", f.tenant(), true, Map.of("job", "trial-reminders")));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).containsEntry("queued", 1);
        List<String> keys = pg.queryForList("SELECT notice_key FROM billing_notices WHERE tenant_id = ? "
            + "AND kind = 'trial_reminder'", String.class, f.tenant());
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0)).startsWith("T3:");
        assertThat(post(call("run-daily", f.tenant(), true, Map.of("job", "trial-reminders"))).getBody())
            .containsEntry("queued", 0);
        assertThat(post(call("run-daily", f.tenant(), true, Map.of("job", "nope"))).getBody())
            .containsEntry("code", "BAD_JOB");
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    UUID rolloutTenant() {
        return ROLLOUT.get(nextRollout++);
    }

    Fixture activeSubscription(UUID tenant, OffsetDateTime end) {
        newTenant(tenant);
        UUID pm = card(tenant);
        OffsetDateTime start = end.minusMonths(1);
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', 'plus', 'month', 1, 'test', ?, ?, ?) RETURNING id
            """, UUID.class, tenant, start, end, start);
        return new Fixture(tenant, sub, pm);
    }

    Fixture pastDue(UUID tenant) {
        Fixture f = activeSubscription(tenant, OffsetDateTime.now(ZoneOffset.UTC).minusHours(1));
        pg.update("UPDATE billing_subscriptions SET state = 'past_due', past_due_since = now() - interval '1 hour' "
            + "WHERE id = ?", f.sub());
        return f;
    }

    Fixture trialing(UUID tenant, Instant ends) {
        newTenant(tenant);
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_started_at,
                trial_ends_at) VALUES (?, 'trialing', 'max', 'month', 1, now(), ?) RETURNING id
            """, UUID.class, tenant, java.sql.Timestamp.from(ends));
        return new Fixture(tenant, sub, null);
    }

    void newTenant(UUID tenant) {
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tools " + tenant.toString().substring(0, 6));
    }

    UUID card(UUID tenant) {
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)", tenant,
            CustomerReferences.forTenant(tenant));
        UUID pm = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4,
                brand, kashier_session_id) VALUES (?, ?, 'test', ?, ?, '1019', 'Visa', ?)
            """, pm, tenant, cipher.encryptCardToken(tenant, pm, "test", TOKEN),
            cipher.encryptAgreementId(tenant, pm, "test", AGREEMENT), "sess" + pm.toString().replace("-", "").substring(0, 20));
        return pm;
    }

    void addOwner(UUID tenant) {
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
    }

    UUID openPeriod(Fixture f) {
        OffsetDateTime end = pg.queryForObject("SELECT current_period_end FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub());
        return pg.queryForObject("""
            INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, status, plan_code, interval,
                plan_version, amount_minor) VALUES (?, ?, ?, ?, 'open', 'plus', 'month', 1, 99900) RETURNING id
            """, UUID.class, f.tenant(), f.sub(), end, end.plusMonths(1));
    }

    void inFlightAttempt(Fixture f) {
        inFlightAttempt(f, openPeriod(f));
    }

    void inFlightAttempt(Fixture f, UUID period) {
        UUID id = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, period_id, kind, status, mode, amount_minor, currency,
                merchant_order_id, payment_method_id)
            VALUES (?, ?, ?, 'renewal', 'failed_ambiguous', 'test', 99900, 'EGP', ?, ?)
            """, id, f.tenant(), period, com.traceability.billing.kashier.MerchantOrderIds.generate(f.tenant(), id), f.pm());
    }

    /** Every billing row of the tenant the tools could touch, as one string. */
    String snapshot(UUID tenant) {
        return pg.queryForObject("""
            SELECT concat_ws('|',
              (SELECT string_agg(t::text, ';' ORDER BY t.id) FROM billing_subscriptions t WHERE tenant_id = ?),
              (SELECT string_agg(t::text, ';' ORDER BY t.id) FROM billing_payment_methods t WHERE tenant_id = ?),
              (SELECT string_agg(t::text, ';' ORDER BY t.id) FROM billing_events t WHERE tenant_id = ?),
              (SELECT string_agg(t::text, ';' ORDER BY t.id) FROM billing_keep_runs t WHERE tenant_id = ?),
              (SELECT string_agg(t::text, ';' ORDER BY t.id) FROM billing_notices t WHERE tenant_id = ?),
              (SELECT string_agg(t::text, ';' ORDER BY t.id) FROM billing_periods t WHERE tenant_id = ?),
              (SELECT string_agg(t::text, ';' ORDER BY t.id) FROM billing_charge_attempts t WHERE tenant_id = ?))
            """, String.class, tenant, tenant, tenant, tenant, tenant, tenant, tenant);
    }

    List<Map<String, Object>> ledger(UUID tenant) {
        return pg.queryForList("SELECT type, actor_type, details::text AS details FROM billing_events "
            + "WHERE tenant_id = ? ORDER BY created_at", tenant);
    }

    Map<String, Object> call(String path, UUID tenant, boolean apply, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(extra);
        body.put("tenantId", tenant.toString());
        if (apply) body.put("apply", true);
        Map<String, Object> c = new HashMap<>();
        c.put("path", path);
        c.put("body", body);
        return c;
    }

    @SuppressWarnings("unchecked")
    ResponseEntity<Map> post(Map<String, Object> call) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Ops-Secret", OPS);
        return rest.postForEntity(url((String) call.get("path")), new HttpEntity<>(call.get("body"), h), Map.class);
    }

    String url(String path) {
        return "http://localhost:" + port + "/api/v1/ops/billing/test/" + path;
    }

    static OffsetDateTime odt(Object v) {
        if (v instanceof OffsetDateTime o) return o.withOffsetSameInstant(ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp t) return OffsetDateTime.ofInstant(t.toInstant(), ZoneOffset.UTC);
        throw new IllegalArgumentException();
    }
}
