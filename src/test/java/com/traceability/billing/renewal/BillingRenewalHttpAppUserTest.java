package com.traceability.billing.renewal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierClient.LookupOutcome;
import com.traceability.billing.kashier.KashierClient.OrderInfo;
import com.traceability.billing.kashier.KashierClient.OrderLookup;
import com.traceability.billing.kashier.KashierClient.OrderTransaction;
import com.traceability.billing.kashier.KashierClient.Outcome;
import com.traceability.billing.kashier.KashierClient.PaymentResult;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.KashierTestClients;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.billing.webhook.KashierWebhookVerifier;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.jobs.lambdas.IocJobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kashier S5 — the renewal engine end to end with the WHOLE app running as app_user (RLS on, real jobs called directly,
 * real HTTP for the ops endpoints). Kashier is the {@link BillingRenewalKashier} seam (every call records whether a DB
 * transaction was open); z1 swaps in a REAL {@link KashierClient} against a local stub server whose answers carry the
 * Payment API key, the card token and the agreement id, and scans logs + DB for them.
 *
 * Revert checks (docs/PROGRESS.md, Kashier S5): one-sender guard removed → c1 / c2 red; an ambiguous attempt re-sent →
 * a2 red; DUE_SQL without mode → d1 red; the catalog's latest price charged → r2 red; settle without the transaction-id
 * match → s2 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class BillingRenewalHttpAppUserTest {

    static final String TOKEN = "fake-card-token-s5-4417";
    static final String AGREEMENT = "fake-agreement-s5-9902";
    static final String PAY_KEY = "test-payment-api-key-fixture";
    static final String OPS = "ops-secret-s5-test";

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
        r.add("traced.billing.enabled", () -> "true");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> PAY_KEY);
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test" + KashierConfig.WEBHOOK_PATH);
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("traced.billing.renewals.enabled", () -> "true");
        r.add("traced.billing.renewals.dry-run", () -> "false");
        r.add("traced.billing.renewals.pending-check-after-seconds", () -> "0");
        r.add("traced.billing.alert-emails", () -> "ops@test.local");
        r.add("traced.ops-secret", () -> OPS);
        r.add("logging.level.com.traceability.billing.kashier.KashierClient", () -> "DEBUG");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired BillingRenewalService service;
    @Autowired BillingRenewalChargeJob chargeJob;
    @Autowired BillingRenewalSettleJob settleJob;
    @Autowired BillingRenewalSettings settings;
    @Autowired BillingRenewalAlerter alerter;
    @Autowired JdbcTemplate appJdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    /** The recurring jobs exist only with the JobRunr server on (off in tests) — built here like Spring would. */
    BillingRenewalJob dailyJob;
    BillingRenewalReconcileJob reconcileJob;
    BillingRenewalReviewReminderJob reminderJob;
    @Autowired KashierWebhookVerifier verifier;
    @Autowired KashierProvider kashierProvider;
    @Autowired BillingCardCipher cipher;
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

    record Call(String ref, long amountMinor, String token, String agreement, String customerRef, boolean txOpen) {}

    final List<Call> calls = new CopyOnWriteArrayList<>();
    /** ref → amount Kashier "captured" (default lookup = what was paid). */
    final Map<String, Long> captured = new ConcurrentHashMap<>();

    record Fixture(UUID tenant, UUID sub, UUID pm, OffsetDateTime periodStart, OffsetDateTime periodEnd) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        dailyJob = new BillingRenewalJob(kashierProvider, settings, service, owner, jobScheduler);
        reconcileJob = new BillingRenewalReconcileJob(kashierProvider, service, settings, owner, appJdbc, txm);
        reminderJob = new BillingRenewalReviewReminderJob(kashierProvider, alerter, owner);
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup, sessions, email);
        calls.clear();
        captured.clear();
        // Leftovers of earlier tests must not be charged / settled by this test's daily run or reconciler.
        pg.update("UPDATE billing_subscriptions SET state = 'free', mode = NULL WHERE state = 'active'");
        pg.update("UPDATE billing_charge_attempts SET status = 'failed', settled_at = now(), settled_by = 'ops' "
            + "WHERE status IN ('pending', 'failed_ambiguous', 'needs_review')");
        succeedPays();
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            Long amount = captured.get(ref);
            return amount == null ? new OrderLookup(LookupOutcome.NOT_FOUND, null) : capturedOrder(ref, "TX-" + ref, amount);
        }).when(kashier).orderByReference(anyString());
    }

    void succeedPays() {
        doAnswer(inv -> {
            Call c = record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
            captured.put(c.ref(), c.amountMinor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + c.ref(), "TX-" + c.ref());
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    void answerPays(PaymentResult result) {
        doAnswer(inv -> {
            record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
            return result;
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    Call record(String ref, KashierAmount amount, KashierClient.CardCredentials card, String customerRef) {
        Call c = new Call(ref, amount.minor(), card.cardToken(), card.agreementId(), customerRef,
            TransactionSynchronizationManager.isActualTransactionActive());
        calls.add(c);
        return c;
    }

    // ── the happy path ──────────────────────────────────────────────────────────

    @Test
    void r1_dueSubscription_chargedOnce_outsideAnyTransaction_periodPaid_subscriptionAdvanced(CapturedOutput out) {
        Fixture f = dueSubscription("plus", "month", 1);
        assertThat(dailyJob.due(Instant.now())).extracting(BillingRenewalJob.Due::id).contains(f.sub());

        chargeJob.charge(f.tenant(), f.sub());

        assertThat(calls).hasSize(1);
        Call c = calls.get(0);
        assertThat(c.txOpen()).as("payWithToken with no DB transaction open").isFalse();
        assertThat(c.amountMinor()).isEqualTo(99_900L);
        assertThat(c.token()).isEqualTo(TOKEN);
        assertThat(c.agreement()).isEqualTo(AGREEMENT);
        assertThat(c.customerRef()).isEqualTo(CustomerReferences.forTenant(f.tenant()));
        MerchantOrderIds.Ref ref = MerchantOrderIds.parse(c.ref()).orElseThrow();
        assertThat(ref.tenantId()).isEqualTo(f.tenant());

        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", ref.attemptId());
        assertThat(a.get("kind")).isEqualTo("renewal");
        assertThat(a.get("status")).isEqualTo("succeeded");
        assertThat(a.get("mode")).isEqualTo("test");
        assertThat(a.get("transaction_id")).isEqualTo("TX-" + c.ref());
        assertThat(a.get("payment_method_id")).isEqualTo(f.pm());
        assertThat(a.get("send_started_at")).isNotNull();
        Map<String, Object> p = pg.queryForMap("SELECT * FROM billing_periods WHERE id = ?", a.get("period_id"));
        assertThat(p.get("status")).isEqualTo("paid");
        assertThat(ts(p.get("period_start"))).isEqualTo(f.periodEnd().toInstant());
        OffsetDateTime expectedEnd = BillingPeriods.nextBoundary(f.periodStart(), "month", f.periodEnd());
        assertThat(ts(p.get("period_end"))).isEqualTo(expectedEnd.toInstant());
        Map<String, Object> s = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE id = ?", f.sub());
        assertThat(s.get("state")).isEqualTo("active");
        assertThat(ts(s.get("current_period_start"))).isEqualTo(f.periodEnd().toInstant());
        assertThat(ts(s.get("current_period_end"))).isEqualTo(expectedEnd.toInstant());
        assertThat(ts(s.get("anchor_at"))).isEqualTo(f.periodStart().toInstant());
        // S6a (H, approved): the receipt is recorded in the ledger, inside the settle's savepoint.
        assertThat(ledgerTypes(f.tenant())).containsExactly("renewal_claimed", "receipt_issued", "renewal_succeeded");

        // Not due any more: a second run (same day) charges nothing.
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).hasSize(1);
        assertNoSecrets(f.tenant(), out);
    }

    @Test
    void r2_priceIsTheSubscriptionsPlanVersion_neverTheCatalogsLatest() {
        pg.update("INSERT INTO billing_plans (code, interval, version, amount_minor, limits, features) VALUES "
            + "('pro', 'month', 2, 159900, '{\"pieces\": 5000, \"users\": 5, \"locations\": 3}', "
            + "'{\"analytics\": true, \"bazar_pos\": true, \"returns_portal\": true}') ON CONFLICT DO NOTHING");
        Fixture f = dueSubscription("pro", "month", 1);
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).amountMinor()).as("v1 price (1,199 EGP), not v2's 1,599").isEqualTo(119_900L);
        assertThat(pg.queryForObject("SELECT plan_version FROM billing_periods WHERE subscription_id = ? "
            + "ORDER BY period_start DESC LIMIT 1", Integer.class, f.sub())).isEqualTo(1);
    }

    @Test
    void r3_monthEndAnchor_31Jan_28Feb_31Mar() {
        OffsetDateTime anchor = cairo("2026-01-31T10:00");
        OffsetDateTime febEnd = BillingPeriods.boundary(anchor, "month", 1);
        assertThat(local(febEnd)).isEqualTo("2026-02-28T10:00");
        Fixture f = subscription("plus", "month", 1, febEnd.minusMonths(1), febEnd, anchor, "test");
        assertThat(service.renew(f.tenant(), f.sub(), null, "test", false)).isEqualTo(BillingRenewalService.Outcome.SUCCEEDED);
        OffsetDateTime end = pg.queryForObject("SELECT current_period_end FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub());
        assertThat(local(end)).isEqualTo("2026-03-31T10:00");
    }

    // ── never twice ─────────────────────────────────────────────────────────────

    @Test
    void c1_twoRunsAtOnce_oneCharge() throws Exception {
        Fixture f = dueSubscription("plus", "month", 1);
        CountDownLatch inPay = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            Call c = record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
            captured.put(c.ref(), c.amountMinor());
            inPay.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + c.ref(), "TX-" + c.ref());
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> one = pool.submit(() -> chargeJob.charge(f.tenant(), f.sub()));
            assertThat(inPay.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> two = pool.submit(() -> chargeJob.charge(f.tenant(), f.sub()));
            two.get(20, TimeUnit.SECONDS);   // the second run finishes while the first is still inside payWithToken
            release.countDown();
            one.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(calls).hasSize(1);
        assertThat(attempts(f.tenant())).containsExactly("succeeded");
    }

    @Test
    void c2_crashAfterTheSend_jobRerun_noSecondCall_reconcilerSettles() {
        Fixture f = dueSubscription("plus", "month", 1);
        doAnswer(inv -> {
            Call c = record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
            captured.put(c.ref(), c.amountMinor());   // Kashier took the money …
            throw new SimulatedCrash();               // … and the JVM "died" before the result was recorded
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        assertThatThrownBy(() -> chargeJob.charge(f.tenant(), f.sub())).isInstanceOf(SimulatedCrash.class);
        assertThat(attempts(f.tenant())).containsExactly("pending");

        succeedPays();
        chargeJob.charge(f.tenant(), f.sub());   // what a JobRunr retry would do — must never reach payWithToken
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).as("zero extra Kashier calls after a crash post-send").hasSize(1);

        reconcileJob.reconcile();
        assertThat(attempts(f.tenant())).containsExactly("succeeded");
        assertThat(subState(f.tenant())).isEqualTo("active");
        assertThat(calls).hasSize(1);
    }

    @Test
    void c3_chargeJob_isNeverRetriedByJobRunr() throws Exception {
        org.jobrunr.jobs.annotations.Job job = BillingRenewalChargeJob.class
            .getMethod("charge", UUID.class, UUID.class).getAnnotation(org.jobrunr.jobs.annotations.Job.class);
        assertThat(job.retries()).isZero();
    }

    // ── ambiguous / not found ───────────────────────────────────────────────────

    @Test
    void a1_ambiguous_neverResent_reconcilerSettlesByReference() {
        Fixture f = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 0, null, null, null, null));
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("failed_ambiguous");

        reconcileJob.reconcile();   // NOT_FOUND (inside the 24 h window) → still waiting
        assertThat(attempts(f.tenant())).containsExactly("failed_ambiguous");
        assertThat(pg.queryForObject("SELECT reconcile_checks FROM billing_charge_attempts WHERE tenant_id = ?",
            Integer.class, f.tenant())).isEqualTo(1);

        captured.put(calls.get(0).ref(), 99_900L);   // Kashier did take it
        reconcileJob.reconcile();
        assertThat(attempts(f.tenant())).containsExactly("succeeded");
        assertThat(calls).hasSize(1);
    }

    @Test
    void a2_ambiguous_nextDailyRun_neverChargesAgain() {
        Fixture f = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 503, null, "server_error", null, null));
        chargeJob.charge(f.tenant(), f.sub());
        chargeJob.charge(f.tenant(), f.sub());
        dailyJob.runAt(Instant.now());
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).as("never re-sent after an ambiguous result").hasSize(1);
        assertThat(attempts(f.tenant())).containsExactly("failed_ambiguous");
    }

    @Test
    void a3_notFoundFor24h_needsReview_alerted_subscriptionStaysActive() {
        Fixture f = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 0, null, null, null, null));
        chargeJob.charge(f.tenant(), f.sub());
        pg.update("UPDATE billing_charge_attempts SET send_started_at = now() - interval '25 hours' WHERE tenant_id = ?",
            f.tenant());
        reconcileJob.reconcile();
        assertThat(attempts(f.tenant())).containsExactly("needs_review");
        assertThat(subState(f.tenant())).isEqualTo("active");
        verify(email, atLeastOnce()).send(org.mockito.ArgumentMatchers.eq("ops@test.local"),
            org.mockito.ArgumentMatchers.contains("needs review"), anyString());
        // Blocked: never charged again automatically.
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).hasSize(1);
        // Daily reminder while it exists.
        reset(email);
        assertThat(reminderJob.remind()).isGreaterThanOrEqualTo(1);
        verify(email).send(org.mockito.ArgumentMatchers.eq("ops@test.local"),
            org.mockito.ArgumentMatchers.contains("still need review"), org.mockito.ArgumentMatchers.contains(f.tenant().toString()));
    }

    @Test
    void a4_claimedButNeverSent_failedNotSent_noCall() {
        Fixture f = dueSubscription("plus", "month", 1);
        UUID period = pg.queryForObject("""
            INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, plan_code, interval,
                plan_version, amount_minor) VALUES (?, ?, ?, ?, 'plus', 'month', 1, 99900) RETURNING id
            """, UUID.class, f.tenant(), f.sub(), f.periodEnd(), f.periodEnd().plusMonths(1));
        UUID attempt = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, period_id, kind, merchant_order_id, amount_minor, mode,
                status, plan_code, interval, plan_version, payment_method_id, created_at)
            VALUES (?, ?, ?, 'renewal', ?, 99900, 'test', 'pending', 'plus', 'month', 1, ?, now() - interval '1 hour')
            """, attempt, f.tenant(), period, MerchantOrderIds.generate(f.tenant(), attempt), f.pm());
        reconcileJob.reconcile();
        assertThat(pg.queryForObject("SELECT status || '/' || response_code FROM billing_charge_attempts WHERE id = ?",
            String.class, attempt)).isEqualTo("failed/not_sent:never_sent");
        assertThat(calls).isEmpty();
        // Provably not sent → the next daily run tries again with a NEW reference.
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).ref()).isNotEqualTo(MerchantOrderIds.generate(f.tenant(), attempt));
        assertThat(attempts(f.tenant())).containsExactlyInAnyOrder("failed", "succeeded");
    }

    // ── declines and rejections ─────────────────────────────────────────────────

    @Test
    void d1_cardDecline_pastDue_neverPickedAgain() {
        Fixture f = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.DECLINED, 200, "FAILURE", "51", "kord-x", "TX-x"));
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("declined");
        Map<String, Object> s = pg.queryForMap("SELECT state, past_due_since FROM billing_subscriptions WHERE id = ?", f.sub());
        assertThat(s.get("state")).isEqualTo("past_due");
        assertThat(s.get("past_due_since")).isNotNull();
        assertThat(dailyJob.due(Instant.now())).extracting(BillingRenewalJob.Due::id).doesNotContain(f.sub());
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).as("no automatic retry of a declined card").hasSize(1);
        verify(email, never()).send(anyString(), anyString(), anyString());
    }

    @Test
    void d2_invalidCard_isACardProblem_pastDue() {
        Fixture f = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.DECLINED, 400, "FAILURE", "invalid_card", null, null));
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("declined");
        assertThat(subState(f.tenant())).isEqualTo("past_due");
    }

    @Test
    void d3_rejectedOnOurSide_failedAlerted_subscriptionUntouched_threeInARow_needsReview() {
        Fixture f = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.DECLINED, 403, null, "not_authorized", null, null));
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("failed");
        assertThat(subState(f.tenant())).isEqualTo("active");
        verify(email).send(org.mockito.ArgumentMatchers.eq("ops@test.local"),
            org.mockito.ArgumentMatchers.contains("rejected"), anyString());

        answerPays(new PaymentResult(Outcome.NOT_SENT, 0, null, null, null, null));
        chargeJob.charge(f.tenant(), f.sub());   // "tomorrow": a new reference
        chargeJob.charge(f.tenant(), f.sub());   // third non-charging failure in a row → needs_review
        assertThat(calls).extracting(Call::ref).doesNotHaveDuplicates().hasSize(3);
        assertThat(attempts(f.tenant())).containsExactlyInAnyOrder("failed", "failed", "needs_review");
        assertThat(subState(f.tenant())).isEqualTo("active");
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).as("blocked once in review").hasSize(3);
    }

    // ── settle: transaction id + amount + currency + reference ──────────────────

    @Test
    void s1_webhookSettlesFirst_responseThenNoOps_oneLedgerRow() {
        Fixture f = dueSubscription("plus", "month", 1);
        doAnswer(inv -> {
            Call c = record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
            captured.put(c.ref(), c.amountMinor());
            // Kashier's webhook arrives (and is verified) before the HTTP response is read.
            UUID attempt = MerchantOrderIds.parse(c.ref()).orElseThrow().attemptId();
            UUID event = storeWebhook(f.tenant(), c.ref(), "TX-" + c.ref(), c.amountMinor());
            when(webhookLookup.byReference(c.ref())).thenReturn(capturedOrder(c.ref(), "TX-" + c.ref(), c.amountMinor()));
            verifier.verify(event, f.tenant());
            @SuppressWarnings({"unchecked", "rawtypes"})
            ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
            verify(jobScheduler, atLeastOnce()).enqueue(job.capture());
            for (IocJobLambda<?> j : job.getAllValues()) {
                try {
                    @SuppressWarnings("unchecked") IocJobLambda<BillingRenewalSettleJob> s = (IocJobLambda<BillingRenewalSettleJob>) j;
                    s.accept(settleJob);
                } catch (ClassCastException ignored) { /* another job type */ }
            }
            assertThat(pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE id = ?", String.class, attempt))
                .isEqualTo("succeeded");
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + c.ref(), "TX-" + c.ref());
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(calls).hasSize(1);
        assertThat(attempts(f.tenant())).containsExactly("succeeded");
        assertThat(ledgerTypes(f.tenant()).stream().filter("renewal_succeeded"::equals)).hasSize(1);
        verify(email, never()).send(anyString(), anyString(), anyString());
    }

    @Test
    void s2_replayedSuccessWithAnotherTransactionId_needsReview_notAdvanced() {
        Fixture f = dueSubscription("plus", "month", 1);
        doAnswer(inv -> {
            Call c = record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
            captured.put(c.ref(), c.amountMinor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + c.ref(), "TX-OTHER-1");
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("needs_review");
        assertThat(pg.queryForObject("SELECT current_period_end FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub()).toInstant()).isEqualTo(f.periodEnd().toInstant());
    }

    @Test
    void s3_amountOrCurrencyDiffers_needsReview() {
        Fixture f = dueSubscription("plus", "month", 1);
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", 1L, "USD", 1L, 0L,
                List.of(new OrderTransaction("pay", "SUCCESS", "00", "TX-" + ref, 1L))));
        }).when(kashier).orderByReference(anyString());
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("needs_review");
        assertThat(pg.queryForObject("SELECT details FROM billing_events WHERE tenant_id = ? AND type = "
            + "'renewal_needs_review'", String.class, f.tenant())).contains("amount").contains("currency");
    }

    @Test
    void s4_failedOrderAtKashier_reconcilerDeclines() {
        Fixture f = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 0, null, null, null, null));
        chargeJob.charge(f.tenant(), f.sub());
        doAnswer(inv -> new OrderLookup(LookupOutcome.FOUND,
            new OrderInfo(inv.getArgument(0), "kord", "FAILED", 99_900L, "EGP", 0L, 0L,
                List.of(new OrderTransaction("pay", "FAILURE", "05", "TX-f", 99_900L))))).when(kashier).orderByReference(anyString());
        reconcileJob.reconcile();
        assertThat(attempts(f.tenant())).containsExactly("declined");
        assertThat(subState(f.tenant())).isEqualTo("past_due");
    }

    // ── skips, dry run, mode ────────────────────────────────────────────────────

    @Test
    void k1_skipRules_noCall_oneLedgerRowPerReason() {
        Fixture cancel = dueSubscription("plus", "month", 1);
        pg.update("UPDATE billing_subscriptions SET cancel_at_period_end = true, cancel_requested_at = now(), "
            + "cancel_source = 'owner' WHERE id = ?", cancel.sub());
        // S7a (V268): a scheduled change names its frozen version and is never charged before current_period_end —
        // a period that hasn't ended yet answers NOT_DUE (no skip row). That the change IS charged once the period
        // has ended is proven in BillingPlanChangeHttpAppUserTest.
        Fixture scheduled = dueSubscription("plus", "month", 1);
        pg.update("UPDATE billing_subscriptions SET scheduled_plan_code = 'pro', scheduled_interval = 'month', "
            + "scheduled_plan_version = 1, scheduled_at = now(), current_period_end = now() + interval '1 day' "
            + "WHERE id = ?", scheduled.sub());
        Fixture noCard = dueSubscription("plus", "month", 1);
        pg.update("UPDATE billing_payment_methods SET status = 'deleted', deleted_at = now() WHERE id = ?", noCard.pm());
        Fixture live = subscription("plus", "month", 1, OffsetDateTime.now().minusMonths(1).minusHours(2),
            OffsetDateTime.now().minusHours(2), null, "live");
        for (int i = 0; i < 2; i++) {
            assertThat(service.renew(cancel.tenant(), cancel.sub(), null, "daily", false)).isEqualTo(BillingRenewalService.Outcome.SKIPPED);
            assertThat(service.renew(scheduled.tenant(), scheduled.sub(), null, "daily", false)).isEqualTo(BillingRenewalService.Outcome.NOT_DUE);
            assertThat(service.renew(noCard.tenant(), noCard.sub(), null, "daily", false)).isEqualTo(BillingRenewalService.Outcome.SKIPPED);
            assertThat(service.renew(live.tenant(), live.sub(), null, "daily", false)).isEqualTo(BillingRenewalService.Outcome.SKIPPED);
        }
        assertThat(calls).isEmpty();
        assertThat(skipReasons(cancel.tenant())).containsExactly("cancel_at_period_end");
        assertThat(skipReasons(scheduled.tenant())).isEmpty();
        assertThat(skipReasons(noCard.tenant())).containsExactly("no_payment_method");
        assertThat(skipReasons(live.tenant())).containsExactly("mode_mismatch");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id IN (?, ?, ?, ?)",
            Integer.class, cancel.tenant(), scheduled.tenant(), noCard.tenant(), live.tenant())).isZero();
    }

    @Test
    void k2_dryRun_writesNothing_callsNothing(CapturedOutput out) {
        Fixture f = dueSubscription("plus", "month", 1);
        long before = rows();
        assertThat(service.renew(f.tenant(), f.sub(), BillingPeriods.dueCutoff(Instant.now()), "daily", true))
            .isEqualTo(BillingRenewalService.Outcome.DRY_RUN);
        assertThat(rows()).isEqualTo(before);
        assertThat(calls).isEmpty();
        assertThat(out.getAll()).contains("DRY RUN tenant=" + f.tenant()).contains("amount_minor=99900");
    }

    @Test
    void k3_dueSelection_runningModeOnly_activeOnly_endsBeforeTomorrowCairo() {
        Fixture test = dueSubscription("plus", "month", 1);
        Fixture live = subscription("plus", "month", 1, OffsetDateTime.now().minusMonths(1).minusHours(2),
            OffsetDateTime.now().minusHours(2), null, "live");
        Fixture pastDue = dueSubscription("plus", "month", 1);
        pg.update("UPDATE billing_subscriptions SET state = 'past_due', past_due_since = now() WHERE id = ?", pastDue.sub());
        OffsetDateTime dayAfterTomorrow = BillingPeriods.dueCutoff(Instant.now()).plusDays(1);
        Fixture later = subscription("plus", "month", 1, dayAfterTomorrow.minusMonths(1), dayAfterTomorrow, null, "test");
        List<UUID> due = dailyJob.due(Instant.now()).stream().map(BillingRenewalJob.Due::id).toList();
        assertThat(due).contains(test.sub()).doesNotContain(live.sub(), pastDue.sub(), later.sub());
    }

    // ── tenant isolation (app_user) ─────────────────────────────────────────────

    @Test
    void i1_anotherTenantCannotSettleOrRenewIt() {
        Fixture a = dueSubscription("plus", "month", 1);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 0, null, null, null, null));
        chargeJob.charge(a.tenant(), a.sub());
        UUID attempt = pg.queryForObject("SELECT id FROM billing_charge_attempts WHERE tenant_id = ?", UUID.class, a.tenant());
        Fixture b = dueSubscription("plus", "month", 1);
        captured.put(MerchantOrderIds.generate(a.tenant(), attempt), 99_900L);
        assertThat(service.settleByLookup(b.tenant(), attempt, null, "test")).isEqualTo(BillingRenewalService.Outcome.NOTHING);
        assertThat(service.renew(b.tenant(), a.sub(), null, "test", false)).isEqualTo(BillingRenewalService.Outcome.NOTHING);
        assertThat(attempts(a.tenant())).containsExactly("failed_ambiguous");
        assertThat(service.settleByLookup(a.tenant(), attempt, null, "test")).isEqualTo(BillingRenewalService.Outcome.SUCCEEDED);
    }

    // ── ops ─────────────────────────────────────────────────────────────────────

    @Test
    void o1_renewNow_testMode_chargesTheNextPeriodEarly() {
        OffsetDateTime end = OffsetDateTime.now().plusDays(20);
        Fixture f = subscription("plus", "month", 1, end.minusMonths(1), end, null, "test");
        assertThat(send(HttpMethod.POST, "/api/v1/ops/billing/renew-now", null, "{\"tenantId\":\"" + f.tenant() + "\"}")
            .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/ops/billing/renew-now", OPS,
            "{\"tenantId\":\"" + f.tenant() + "\"}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(res);
        assertThat(body.path("outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(body.path("attemptStatus").asText()).isEqualTo("succeeded");
        assertThat(calls).hasSize(1);
        assertThat(pg.queryForList("SELECT actor_type FROM billing_events WHERE tenant_id = ? AND type LIKE 'renewal_%'",
            String.class, f.tenant())).containsOnly("ops");
    }

    @Test
    void o2_renewNow_refusesALiveModeSubscription() {
        Fixture f = subscription("plus", "month", 1, OffsetDateTime.now().minusMonths(1),
            OffsetDateTime.now().plusDays(1), null, "live");
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/ops/billing/renew-now", OPS,
            "{\"tenantId\":\"" + f.tenant() + "\"}");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("code").asText()).isEqualTo("LIVE_SUBSCRIPTION_REFUSED");
        assertThat(calls).isEmpty();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
            f.tenant())).isZero();
    }

    @Test
    void o3_cardExpiryBackfill_dryRunThenApply() {
        Fixture f = dueSubscription("plus", "month", 1);
        when(sessions.sessionPayment(anyString())).thenReturn(new KashierClient.SessionPayment("PAID", 99_900L, "r",
            "k", "t", "Visa", "1019", null, 6, 2027));
        JsonNode dry = json(send(HttpMethod.POST, "/api/v1/ops/billing/card-expiry-backfill", OPS, "{}"));
        assertThat(dry.path("apply").asBoolean()).isFalse();
        assertThat(dry.path("wouldFill").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(pg.queryForObject("SELECT exp_month FROM billing_payment_methods WHERE id = ?", Integer.class, f.pm())).isNull();
        JsonNode applied = json(send(HttpMethod.POST, "/api/v1/ops/billing/card-expiry-backfill", OPS, "{\"apply\":true}"));
        assertThat(applied.path("filled").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(pg.queryForMap("SELECT exp_month, exp_year FROM billing_payment_methods WHERE id = ?", f.pm()))
            .containsEntry("exp_month", 6).containsEntry("exp_year", 2027);
    }

    // ── secrets never logged / stored (real KashierClient, sanitizer) ───────────

    @Test
    void z1_realClient_responsesCarryTheKeyAndCard_neverInLogsOrDb(CapturedOutput out) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String ref;
            String json;
            if ("POST".equals(ex.getRequestMethod())) {
                ref = M.readTree(reqBody).path("order").path("reference").asText();
                json = payJson(ref);
            } else {
                String q = ex.getRequestURI().getRawQuery();
                ref = URLDecoder.decode(q.replaceAll(".*search=([^&]*).*", "$1"), StandardCharsets.UTF_8);
                json = ordersJson(ref);
            }
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            ex.close();
        });
        server.start();
        try {
            KashierClient real = KashierTestClients.against(kashierProvider.config(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            doAnswer(inv -> {
                record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
                return real.payWithToken(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
            }).when(kashier).pay(anyString(), any(), any(), anyString());
            doAnswer(inv -> real.getOrderByReference(inv.getArgument(0))).when(kashier).orderByReference(anyString());
            Fixture f = dueSubscription("plus", "month", 1);
            chargeJob.charge(f.tenant(), f.sub());
            assertThat(attempts(f.tenant())).containsExactly("succeeded");
            assertThat(out.getAll()).as("the sanitized debug body ran").contains("Kashier payWithToken HTTP 200 body")
                .contains("Kashier getOrderByReference HTTP 200 body");
            assertNoSecrets(f.tenant(), out);
        } finally {
            server.stop(0);
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    static class SimulatedCrash extends Error {}

    static String payJson(String ref) {
        return """
            {"status":"SUCCESS","apiKey":"%2$s","merchantDetails":{"apiKey":"%2$s"},
             "response":{"result":"SUCCESS","status":"CAPTURED","transactionResponseCode":"00","orderId":"kord-z1",
               "transactionId":"TX-Z1","amount":999,"currency":"EGP","merchantOrderId":"%1$s",
               "order":{"reference":"%1$s","amount":999,"currency":"EGP"},
               "paymentMethod":{"type":"CARD","card":{"cardToken":"%3$s","agreement":{"id":"%4$s"}}}}}
            """.formatted(ref, PAY_KEY, TOKEN, AGREEMENT);
    }

    static String ordersJson(String ref) {
        return """
            {"status":"SUCCESS","message":"ok","pagination":{"total":1},"data":[{"merchantOrderId":"%1$s",
              "orderId":"kord-z1","status":"CAPTURED","totalCapturedAmount":999,"totalRefundedAmount":0,
              "order":{"amount":999,"currency":"EGP"},"merchantDetails":{"apiKey":"%2$s"},
              "sourceOfFunds":{"cardInfo":{"cardDataToken":"%3$s","agreement":{"id":"%4$s"}}},
              "transactions":[{"operation":"pay","status":"SUCCESS","transactionResponseCode":"00",
                "transactionId":"TX-Z1","amount":999}]}]}
            """.formatted(ref, PAY_KEY, TOKEN, AGREEMENT);
    }

    void assertNoSecrets(UUID tenant, CapturedOutput out) {
        assertThat(out.getAll()).doesNotContain(TOKEN).doesNotContain(AGREEMENT).doesNotContain(PAY_KEY);
        String db = pg.queryForObject("SELECT coalesce(string_agg(e::text, ' '), '') FROM billing_events e WHERE tenant_id = ?",
            String.class, tenant)
            + pg.queryForObject("SELECT coalesce(string_agg(a::text, ' '), '') FROM billing_charge_attempts a WHERE tenant_id = ?",
            String.class, tenant)
            + pg.queryForObject("SELECT coalesce(string_agg(p::text, ' '), '') FROM billing_periods p WHERE tenant_id = ?",
            String.class, tenant);
        assertThat(db).doesNotContain(TOKEN).doesNotContain(AGREEMENT).doesNotContain(PAY_KEY);
        String cards = pg.queryForObject("SELECT string_agg(card_token_encrypted || agreement_id_encrypted, '') "
            + "FROM billing_payment_methods WHERE tenant_id = ?", String.class, tenant);
        assertThat(cards).doesNotContain(TOKEN).doesNotContain(AGREEMENT).startsWith("v2:");
    }

    Fixture dueSubscription(String plan, String interval, int version) {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        OffsetDateTime start = "year".equals(interval) ? end.minusYears(1) : end.minusMonths(1);
        return subscription(plan, interval, version, start, end, start, "test");
    }

    Fixture subscription(String plan, String interval, int version, OffsetDateTime start, OffsetDateTime end,
                         OffsetDateTime anchor, String mode) {
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "S5 " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, ?, ?)", tenant, mode,
            CustomerReferences.forTenant(tenant));
        UUID pm = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4,
                brand, kashier_session_id) VALUES (?, ?, ?, ?, ?, '1019', 'Visa', ?)
            """, pm, tenant, mode, cipher.encryptCardToken(tenant, pm, mode, TOKEN),
            cipher.encryptAgreementId(tenant, pm, mode, AGREEMENT), "sess" + pm.toString().replace("-", "").substring(0, 20));
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', ?, ?, ?, ?, ?, ?, ?) RETURNING id
            """, UUID.class, tenant, plan, interval, version, mode, start, end, anchor);
        return new Fixture(tenant, sub, pm, start, end);
    }

    UUID storeWebhook(UUID tenant, String ref, String tx, long amountMinor) {
        return pg.queryForObject("""
            INSERT INTO billing_webhook_events (tenant_id, mode, status, transaction_id, merchant_order_id,
                kashier_order_id, amount_minor, currency, response_code)
            VALUES (?, 'test', 'SUCCESS', ?, ?, ?, ?, 'EGP', '00') RETURNING id
            """, UUID.class, tenant, tx, ref, "kord-" + ref, amountMinor);
    }

    static OrderLookup capturedOrder(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", amountMinor, "EGP",
            amountMinor, 0L, List.of(new OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    List<String> attempts(UUID tenant) {
        return pg.queryForList("SELECT status FROM billing_charge_attempts WHERE tenant_id = ? ORDER BY created_at",
            String.class, tenant);
    }

    List<String> ledgerTypes(UUID tenant) {
        return pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ? ORDER BY created_at", String.class, tenant);
    }

    List<String> skipReasons(UUID tenant) {
        return pg.queryForList("SELECT details->>'reason' FROM billing_events WHERE tenant_id = ? AND type = 'renewal_skipped'",
            String.class, tenant);
    }

    String subState(UUID tenant) {
        return pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class, tenant);
    }

    long rows() {
        return pg.queryForObject("SELECT (SELECT count(*) FROM billing_periods) + (SELECT count(*) FROM billing_charge_attempts) "
            + "+ (SELECT count(*) FROM billing_events)", Long.class);
    }

    static Instant ts(Object v) {
        if (v instanceof java.sql.Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        throw new IllegalArgumentException(String.valueOf(v));
    }

    static OffsetDateTime cairo(String local) {
        return LocalDateTime.parse(local).atZone(BillingPeriods.CAIRO).toOffsetDateTime();
    }

    static String local(OffsetDateTime t) {
        return t.atZoneSameInstant(BillingPeriods.CAIRO).toLocalDateTime().toString();
    }

    ResponseEntity<String> send(HttpMethod method, String path, String opsSecret, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (opsSecret != null) h.set("X-Ops-Secret", opsSecret);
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
