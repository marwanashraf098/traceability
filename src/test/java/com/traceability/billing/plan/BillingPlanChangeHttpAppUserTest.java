package com.traceability.billing.plan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingCardCipher;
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
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.renewal.BillingRenewalChargeJob;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.renewal.BillingRenewalReconcileJob;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.billing.renewal.BillingRenewalSettings;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.billing.webhook.KashierWebhookVerifier;
import org.jobrunr.jobs.lambdas.IocJobLambda;
import org.mockito.ArgumentCaptor;
import com.traceability.identity.JwtService;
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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kashier S7a — plan changes end to end with the WHOLE app running as app_user (RLS on), real HTTP for the owner and
 * ops endpoints, Kashier behind the {@link BillingRenewalKashier} seam (every pay records whether a DB transaction was
 * open). Owner tokens are real JWTs.
 *
 * Revert checks (docs/PROGRESS.md, S7a): the plan switched at claim time instead of on success → u2 red; the one-sender
 * guard / the one-proration-in-flight index removed → u3 red; the renewal's "scheduled change waits for the period end"
 * removed → s1 red; the renewal charging the catalog's latest instead of the frozen version → s2 red; the hourly job
 * ending a cancel before current_period_end → c1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingPlanChangeHttpAppUserTest {

    static final String TOKEN = "fake-card-token-s7a-5521";
    static final String AGREEMENT = "fake-agreement-s7a-7781";
    static final String OPS = "ops-secret-s7a-test";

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
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test" + KashierConfig.WEBHOOK_PATH);
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("traced.billing.renewals.enabled", () -> "true");
        r.add("traced.billing.renewals.dry-run", () -> "false");
        r.add("traced.billing.renewals.pending-check-after-seconds", () -> "0");
        r.add("traced.billing.plan-changes.enabled", () -> "true");
        r.add("traced.billing.plan-changes.dry-run", () -> "false");
        r.add("traced.billing.plan-changes.uninstall-cancel-enabled", () -> "true");
        r.add("traced.billing.alert-emails", () -> "ops@test.local");
        r.add("traced.ops-secret", () -> OPS);
    }

    @Autowired TestRestTemplate rest;
    @Autowired BillingPlanChangeService service;
    @Autowired BillingLifecycle lifecycle;
    @Autowired PlanChangeSettings settings;
    @Autowired BillingRenewalService renewals;
    @Autowired BillingRenewalChargeJob chargeJob;
    @Autowired BillingRenewalSettings renewalSettings;
    @Autowired KashierWebhookVerifier verifier;
    @Autowired BillingProrationSettleJob settleJob;
    @Autowired KashierProvider kashierProvider;
    @Autowired BillingCardCipher cipher;
    @Autowired JwtService jwt;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlatformTransactionManager txm;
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
    BillingRenewalReconcileJob reconcileJob;
    BillingScheduledChangeJob hourlyJob;

    record Call(String ref, long amountMinor, boolean txOpen) {}

    final List<Call> calls = new CopyOnWriteArrayList<>();
    final Map<String, Long> captured = new ConcurrentHashMap<>();

    record Fixture(UUID tenant, UUID owner, UUID sub, UUID pm, OffsetDateTime periodStart, OffsetDateTime periodEnd) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        reconcileJob = new BillingRenewalReconcileJob(kashierProvider, renewals, renewalSettings, owner, appJdbc, txm);
        reconcileJob.setPlanChanges(service);
        hourlyJob = new BillingScheduledChangeJob(kashierProvider, settings, jobScheduler, owner, appJdbc, txm);
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup, sessions, email);
        calls.clear();
        captured.clear();
        pg.update("UPDATE billing_subscriptions SET state = 'free', mode = NULL, cancel_at_period_end = false, "
            + "cancel_requested_at = NULL, cancel_source = NULL, scheduled_plan_code = NULL, scheduled_interval = NULL, "
            + "scheduled_plan_version = NULL, scheduled_at = NULL WHERE state = 'active'");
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
            Call c = record(inv.getArgument(0), inv.getArgument(1));
            captured.put(c.ref(), c.amountMinor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + c.ref(), "TX-" + c.ref());
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    void answerPays(PaymentResult result) {
        doAnswer(inv -> {
            record(inv.getArgument(0), inv.getArgument(1));
            return result;
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    Call record(String ref, KashierAmount amount) {
        Call c = new Call(ref, amount.minor(), TransactionSynchronizationManager.isActualTransactionActive());
        calls.add(c);
        return c;
    }

    // ── U: immediate upgrades ───────────────────────────────────────────────────

    @Test
    void u1_upgrade_quoteThenCharge_oncenoTx_planSwitchesOnSuccess_receiptProration() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        JsonNode q = json(get(f, "/api/v1/billing/plan-change/quote?plan=max&interval=month"));
        assertThat(q.get("kind").asText()).isEqualTo("upgrade");
        assertThat(q.get("chargeMinor").asLong()).as("(2,499 − 1,199) × 16 / 30 = 693.33 → 693 EGP").isEqualTo(69_300L);
        assertThat(q.get("daysLeft").asInt()).isEqualTo(16);
        assertThat(q.get("daysTotal").asInt()).isEqualTo(30);

        ResponseEntity<String> r = post(f, "/api/v1/billing/upgrade", "{\"planCode\":\"max\",\"interval\":\"month\",\"expectedAmountMinor\":69300}");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(json(r).get("status").asText()).isEqualTo("upgraded");

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).txOpen()).as("payWithToken with no DB transaction open").isFalse();
        assertThat(calls.get(0).amountMinor()).isEqualTo(69_300L);
        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE tenant_id = ?", f.tenant());
        assertThat(a.get("kind")).isEqualTo("proration");
        assertThat(a.get("status")).isEqualTo("succeeded");
        assertThat(a.get("period_id")).isNull();
        assertThat(a.get("from_plan_code")).isEqualTo("pro");
        assertThat(a.get("plan_code")).isEqualTo("max");
        assertThat(a.get("send_started_at")).isNotNull();
        Map<String, Object> s = sub(f);
        assertThat(s.get("plan_code")).isEqualTo("max");
        assertThat(s.get("state")).isEqualTo("active");
        assertThat(ts(s.get("current_period_end"))).as("same period").isEqualTo(f.periodEnd().toInstant());
        assertThat(ts(s.get("anchor_at"))).as("same anchor").isEqualTo(f.periodStart().toInstant());
        Map<String, Object> receipt = pg.queryForMap("SELECT * FROM billing_receipts WHERE attempt_id = ?", a.get("id"));
        assertThat(receipt.get("kind")).isEqualTo("proration");
        assertThat(receipt.get("amount_minor")).isEqualTo(69_300L);
        assertThat(ts(receipt.get("period_end"))).isEqualTo(f.periodEnd().toInstant());
        assertThat(ledgerTypes(f.tenant())).containsSubsequence("proration_claimed", "receipt_issued",
            "proration_succeeded", "plan_upgraded");
        // payment history shows it
        JsonNode h = json(get(f, "/api/v1/billing/payments"));
        assertThat(h.get("payments").get(0).get("kind").asText()).isEqualTo("proration");
        assertThat(h.get("payments").get(0).get("status").asText()).isEqualTo("paid");
    }

    @Test
    void u2_planNeverSwitchesWithoutPayment_declinedAndAmbiguous() {
        Fixture declined = midPeriod("pro", "month", 14, 16);
        answerPays(new PaymentResult(Outcome.DECLINED, 200, "FAILURE", "51", null, null));
        assertThat(json(post(declined, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300))).get("status").asText())
            .isEqualTo("declined");
        assertThat(sub(declined).get("plan_code")).isEqualTo("pro");
        assertThat(sub(declined).get("state")).as("a declined upgrade never makes the subscription past_due").isEqualTo("active");
        assertThat(attempts(declined.tenant())).containsExactly("declined");

        Fixture ambiguous = midPeriod("pro", "month", 14, 16);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 504, null, null, null, null));
        assertThat(json(post(ambiguous, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300))).get("status").asText())
            .isEqualTo("checking");
        assertThat(sub(ambiguous).get("plan_code")).as("money not confirmed → plan unchanged").isEqualTo("pro");
        assertThat(attempts(ambiguous.tenant())).containsExactly("failed_ambiguous");
        assertThat(json(get(ambiguous, "/api/v1/billing/plan-change")).get("upgrade").get("status").asText())
            .isEqualTo("checking");

        // Kashier's order shows it captured → the reconciler (lookup only) switches the plan.
        String ref = calls.get(calls.size() - 1).ref();
        captured.put(ref, 69_300L);
        reconcileJob.reconcile();
        assertThat(sub(ambiguous).get("plan_code")).isEqualTo("max");
        assertThat(attempts(ambiguous.tenant())).containsExactly("succeeded");
        assertThat(calls).as("the reconciler never re-sends").hasSize(2);
    }

    @Test
    void u3_neverChargedTwice_retryAndConcurrent() throws Exception {
        Fixture f = midPeriod("pro", "month", 14, 16);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 504, null, null, null, null));
        post(f, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300));
        ResponseEntity<String> again = post(f, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300));
        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(json(again).get("code").asText()).isEqualTo("PAYMENT_IN_PROGRESS");
        reconcileJob.reconcile();   // NOT_FOUND → waits, never re-sent
        reconcileJob.reconcile();
        assertThat(calls).hasSize(1);

        // two clicks at once: one charge
        Fixture g = midPeriod("pro", "month", 14, 16);
        CountDownLatch inPay = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            Call c = record(inv.getArgument(0), inv.getArgument(1));
            captured.put(c.ref(), c.amountMinor());
            inPay.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + c.ref(), "TX-" + c.ref());
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<String>> one = pool.submit(() -> post(g, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300)));
            assertThat(inPay.await(10, TimeUnit.SECONDS)).isTrue();
            Future<ResponseEntity<String>> two = pool.submit(() -> post(g, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300)));
            assertThat(two.get(10, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(409);
            release.countDown();
            assertThat(one.get(10, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(calls.stream().filter(c -> MerchantOrderIds.parse(c.ref()).orElseThrow().tenantId().equals(g.tenant())))
            .hasSize(1);
        assertThat(sub(g).get("plan_code")).isEqualTo("max");
    }

    @Test
    void u4_quoteChanged_orNotAnUpgrade_refusedBeforeAnything() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        ResponseEntity<String> r = post(f, "/api/v1/billing/upgrade", upgradeBody("max", "month", 50000));
        assertThat(r.getStatusCode().value()).isEqualTo(409);
        assertThat(json(r).get("code").asText()).isEqualTo("QUOTE_CHANGED");
        ResponseEntity<String> down = post(f, "/api/v1/billing/upgrade", upgradeBody("plus", "month", 0));
        assertThat(json(down).get("code").asText()).isEqualTo("NOT_AN_UPGRADE");
        assertThat(calls).isEmpty();
        assertThat(attempts(f.tenant())).isEmpty();
        assertThat(sub(f).get("plan_code")).isEqualTo("pro");
    }

    @Test
    void u5_monthlyToYearly_newYearlyCycleNow_creditNeverCash() {
        Fixture f = midPeriod("plus", "month", 10, 21);   // 21 of 31 days left
        JsonNode q = json(get(f, "/api/v1/billing/plan-change/quote?plan=plus&interval=year"));
        assertThat(q.get("chargeMinor").asLong()).as("9,990 − 999 × 21 / 31 = 9,313.26 → 9,313").isEqualTo(931_300L);
        assertThat(q.get("newCycle").asBoolean()).isTrue();
        assertThat(json(post(f, "/api/v1/billing/upgrade", upgradeBody("plus", "year", 931300))).get("status").asText())
            .isEqualTo("upgraded");
        Map<String, Object> s = sub(f);
        assertThat(s.get("interval")).isEqualTo("year");
        Instant start = ts(s.get("current_period_start"));
        assertThat(ts(s.get("anchor_at"))).isEqualTo(start);
        assertThat(start).isAfter(f.periodStart().toInstant());
        assertThat(ts(s.get("current_period_end"))).isAfter(start.plus(364, ChronoUnit.DAYS));
        Map<String, Object> p = pg.queryForMap("SELECT * FROM billing_periods WHERE subscription_id = ? AND interval = 'year'",
            f.sub());
        assertThat(p.get("status")).isEqualTo("paid");
        assertThat(p.get("amount_minor")).isEqualTo(931_300L);
        assertThat(pg.queryForObject("SELECT credit_minor FROM billing_charge_attempts WHERE tenant_id = ?", Long.class,
            f.tenant())).isEqualTo(67_674L);
    }

    @Test
    void u6_under5Egp_switchesFree_noCharge_ledgerRow() {
        Fixture f = midPeriod("plus", "month", 98, 1);   // 1 day of 99 → 200 / 99 = 2 EGP
        JsonNode q = json(get(f, "/api/v1/billing/plan-change/quote?plan=pro&interval=month"));
        assertThat(q.get("free").asBoolean()).isTrue();
        assertThat(q.get("chargeMinor").asLong()).isZero();
        assertThat(json(post(f, "/api/v1/billing/upgrade", upgradeBody("pro", "month", 0))).get("status").asText())
            .isEqualTo("upgraded");
        assertThat(calls).isEmpty();
        assertThat(attempts(f.tenant())).isEmpty();
        assertThat(sub(f).get("plan_code")).isEqualTo("pro");
        assertThat(pg.queryForObject("SELECT details->>'reason' FROM billing_events WHERE tenant_id = ? AND type = 'plan_upgraded'",
            String.class, f.tenant())).isEqualTo("under_minimum");
    }

    @Test
    void u7_renewalHeldWhileAnUpgradeChargeIsInFlight() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 504, null, null, null, null));
        post(f, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300));
        calls.clear();
        pg.update("UPDATE billing_subscriptions SET current_period_end = now() - interval '1 hour' WHERE id = ?", f.sub());
        assertThat(renewals.renew(f.tenant(), f.sub(), null, "test", false)).isEqualTo(BillingRenewalService.Outcome.IN_FLIGHT);
        assertThat(calls).isEmpty();
    }

    @Test
    void u8_ambiguousUpgrade_settledByTheVerifiedWebhook_oneSwitch() throws Exception {
        Fixture f = midPeriod("pro", "month", 14, 16);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 504, null, null, null, null));
        post(f, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300));
        String ref = calls.get(0).ref();
        reset(jobScheduler);
        UUID event = pg.queryForObject("""
            INSERT INTO billing_webhook_events (tenant_id, mode, status, transaction_id, merchant_order_id,
                kashier_order_id, amount_minor, currency, response_code)
            VALUES (?, 'test', 'SUCCESS', ?, ?, ?, 69300, 'EGP', '00') RETURNING id
            """, UUID.class, f.tenant(), "TX-" + ref, ref, "kord-" + ref);
        captured.put(ref, 69_300L);
        when(webhookLookup.byReference(ref)).thenReturn(capturedOrder(ref, "TX-" + ref, 69_300L));
        verifier.verify(event, f.tenant());
        assertThat(sub(f).get("plan_code")).as("the hook only enqueues").isEqualTo("pro");
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, atLeastOnce()).enqueue(job.capture());
        int ran = 0;
        for (IocJobLambda<?> j : job.getAllValues()) {
            try {
                @SuppressWarnings("unchecked") IocJobLambda<BillingProrationSettleJob> s = (IocJobLambda<BillingProrationSettleJob>) j;
                s.accept(settleJob);
                s.accept(settleJob);   // a second delivery changes nothing
                ran++;
            } catch (ClassCastException ignored) { /* another job type */ }
        }
        assertThat(ran).isEqualTo(1);
        assertThat(sub(f).get("plan_code")).isEqualTo("max");
        assertThat(attempts(f.tenant())).containsExactly("succeeded");
        assertThat(ledgerTypes(f.tenant()).stream().filter("plan_upgraded"::equals)).hasSize(1);
        assertThat(calls).hasSize(1);
    }

    // ── S: scheduled downgrade ──────────────────────────────────────────────────

    @Test
    void s1_downgrade_waitsForThePeriodEnd_thenRenewsOnTheNewPlan() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        JsonNode r = json(post(f, "/api/v1/billing/scheduled-change", "{\"planCode\":\"plus\",\"interval\":\"month\"}"));
        assertThat(r.get("status").asText()).isEqualTo("scheduled");
        Map<String, Object> s = sub(f);
        assertThat(s.get("plan_code")).as("never mid-period").isEqualTo("pro");
        assertThat(s.get("scheduled_plan_code")).isEqualTo("plus");
        assertThat(s.get("scheduled_plan_version")).isEqualTo(1);
        assertThat(calls).isEmpty();

        // the period hasn't ended: neither the renewal nor the hourly job does anything
        assertThat(renewals.renew(f.tenant(), f.sub(), null, "test", false)).isEqualTo(BillingRenewalService.Outcome.NOT_DUE);
        hourlyJob.runOnce();
        assertThat(calls).isEmpty();
        assertThat(sub(f).get("plan_code")).isEqualTo("pro");

        // the period ended → the renewal charges Plus's price and the subscription becomes Plus
        pg.update("UPDATE billing_subscriptions SET current_period_end = now() - interval '1 minute' WHERE id = ?", f.sub());
        OffsetDateTime end = pg.queryForObject("SELECT current_period_end FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub());
        assertThat(renewals.renew(f.tenant(), f.sub(), null, "test", false)).isEqualTo(BillingRenewalService.Outcome.SUCCEEDED);
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).amountMinor()).isEqualTo(99_900L);
        Map<String, Object> after = sub(f);
        assertThat(after.get("plan_code")).isEqualTo("plus");
        assertThat(after.get("scheduled_plan_code")).isNull();
        assertThat(ts(after.get("current_period_start"))).isEqualTo(end.toInstant());
        assertThat(ledgerTypes(f.tenant())).contains("plan_change_scheduled", "renewal_succeeded", "scheduled_change_applied");
    }

    @Test
    void s2_renewalChargesTheFrozenScheduledVersion_notTheCatalogsLatest() {
        Fixture f = midPeriod("max", "year", 200, 165);
        post(f, "/api/v1/billing/scheduled-change", "{\"planCode\":\"pro\",\"interval\":\"year\"}");
        assertThat(sub(f).get("scheduled_plan_version")).isEqualTo(1);
        pg.update("INSERT INTO billing_plans (code, interval, version, amount_minor, limits, features) VALUES "
            + "('pro', 'year', 2, 1599000, '{\"pieces\": 5000, \"users\": 5, \"locations\": 3}', "
            + "'{\"analytics\": true, \"bazar_pos\": true, \"returns_portal\": true}') ON CONFLICT DO NOTHING");
        pg.update("UPDATE billing_subscriptions SET current_period_end = now() - interval '1 minute' WHERE id = ?", f.sub());
        assertThat(renewals.renew(f.tenant(), f.sub(), null, "test", false)).isEqualTo(BillingRenewalService.Outcome.SUCCEEDED);
        assertThat(calls.get(0).amountMinor()).as("v1 (11,990 EGP) frozen at scheduling, not v2").isEqualTo(1_199_000L);
        assertThat(sub(f).get("plan_version")).isEqualTo(1);
    }

    @Test
    void s3_yearlyToMonthly_scheduled_newCycleAnchorAtTheBoundary() {
        Fixture f = midPeriod("pro", "year", 300, 65);
        JsonNode q = json(get(f, "/api/v1/billing/plan-change/quote?plan=pro&interval=month"));
        assertThat(q.get("kind").asText()).isEqualTo("scheduled");
        post(f, "/api/v1/billing/scheduled-change", "{\"planCode\":\"pro\",\"interval\":\"month\"}");
        pg.update("UPDATE billing_subscriptions SET current_period_end = now() - interval '1 minute' WHERE id = ?", f.sub());
        OffsetDateTime boundary = pg.queryForObject("SELECT current_period_end FROM billing_subscriptions WHERE id = ?",
            OffsetDateTime.class, f.sub());
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        assertThat(calls.get(0).amountMinor()).isEqualTo(119_900L);
        Map<String, Object> s = sub(f);
        assertThat(s.get("interval")).isEqualTo("month");
        assertThat(ts(s.get("anchor_at"))).isEqualTo(boundary.toInstant());
    }

    // ── C: cancel / undo ────────────────────────────────────────────────────────

    @Test
    void c1_cancel_noCharge_freeOnlyAfterThePeriodEnd() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        JsonNode r = json(post(f, "/api/v1/billing/cancel", ""));
        assertThat(r.get("status").asText()).isEqualTo("scheduled");
        assertThat(sub(f).get("cancel_at_period_end")).isEqualTo(true);
        assertThat(sub(f).get("cancel_source")).isEqualTo("owner");

        hourlyJob.runOnce();
        assertThat(sub(f).get("state")).as("never before the period end").isEqualTo("active");

        pg.update("UPDATE billing_subscriptions SET current_period_end = now() - interval '1 minute' WHERE id = ?", f.sub());
        assertThat(renewals.renew(f.tenant(), f.sub(), null, "test", false)).isEqualTo(BillingRenewalService.Outcome.SKIPPED);
        hourlyJob.runOnce();
        Map<String, Object> s = sub(f);
        assertThat(s.get("state")).isEqualTo("free");
        assertThat(s.get("plan_code")).isEqualTo("free");
        assertThat(s.get("cancel_at_period_end")).isEqualTo(false);
        assertThat(calls).as("cancel charges nothing").isEmpty();
        assertThat(attempts(f.tenant())).isEmpty();
        assertThat(ledgerTypes(f.tenant())).contains("cancel_scheduled", "subscription_ended");
    }

    @Test
    void c2_undo_cancelAndScheduledChange_renewsAsBefore() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        post(f, "/api/v1/billing/cancel", "");
        JsonNode st = json(get(f, "/api/v1/billing/plan-change"));
        assertThat(st.get("cancel").get("source").asText()).isEqualTo("owner");
        assertThat(send(f, HttpMethod.DELETE, "/api/v1/billing/scheduled-change", null).getStatusCode().value()).isEqualTo(200);
        assertThat(sub(f).get("cancel_at_period_end")).isEqualTo(false);

        post(f, "/api/v1/billing/scheduled-change", "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(json(get(f, "/api/v1/billing/plan-change")).get("scheduled").get("planCode").asText()).isEqualTo("plus");
        send(f, HttpMethod.DELETE, "/api/v1/billing/scheduled-change", null);
        assertThat(sub(f).get("scheduled_plan_code")).isNull();
        ResponseEntity<String> nothing = send(f, HttpMethod.DELETE, "/api/v1/billing/scheduled-change", null);
        assertThat(json(nothing).get("code").asText()).isEqualTo("NOTHING_SCHEDULED");

        pg.update("UPDATE billing_subscriptions SET current_period_end = now() - interval '1 minute' WHERE id = ?", f.sub());
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        assertThat(calls.get(0).amountMinor()).isEqualTo(119_900L);
        assertThat(sub(f).get("plan_code")).isEqualTo("pro");
    }

    @Test
    void c3_upgradeClearsAScheduledCancel() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        post(f, "/api/v1/billing/cancel", "");
        post(f, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300));
        Map<String, Object> s = sub(f);
        assertThat(s.get("plan_code")).isEqualTo("max");
        assertThat(s.get("cancel_at_period_end")).isEqualTo(false);
    }

    // ── L: Shopify uninstall, close billing ─────────────────────────────────────

    @Test
    void l1_uninstall_onlyTheOAuthAppCancels() {
        Fixture custom = midPeriod("pro", "month", 14, 16);
        lifecycle.onShopUninstalled(custom.tenant(), "shop-a.myshopify.com", "custom_app");
        lifecycle.onShopUninstalled(custom.tenant(), "shop-a.myshopify.com", null);
        assertThat(sub(custom).get("cancel_at_period_end")).isEqualTo(false);

        Fixture oauth = midPeriod("pro", "month", 14, 16);
        lifecycle.onShopUninstalled(oauth.tenant(), "shop-b.myshopify.com", "oauth");
        Map<String, Object> s = sub(oauth);
        assertThat(s.get("cancel_at_period_end")).isEqualTo(true);
        assertThat(s.get("cancel_source")).isEqualTo("shopify_uninstall");
        assertThat(s.get("state")).as("still paid until the period end").isEqualTo("active");
        assertThat(calls).isEmpty();
    }

    @Test
    void l2_closeBilling_dryRunThenApply_freeNow_cardsDeleted_refusedInFlight() {
        Fixture f = midPeriod("pro", "month", 14, 16);
        ResponseEntity<String> dry = ops("/api/v1/ops/billing/tenants/" + f.tenant() + "/close", "{}");
        assertThat(dry.getStatusCode().value()).isEqualTo(200);
        assertThat(json(dry).get("applied").asBoolean()).isFalse();
        assertThat(json(dry).get("cardsDeleted").asInt()).isEqualTo(1);
        assertThat(sub(f).get("state")).isEqualTo("active");

        ResponseEntity<String> applied = ops("/api/v1/ops/billing/tenants/" + f.tenant() + "/close", "{\"apply\":true}");
        assertThat(json(applied).get("applied").asBoolean()).isTrue();
        assertThat(sub(f).get("state")).isEqualTo("free");
        Map<String, Object> pm = pg.queryForMap("SELECT status, kashier_delete_requested_at FROM billing_payment_methods WHERE id = ?", f.pm());
        assertThat(pm.get("status")).isEqualTo("deleted");
        assertThat(pm.get("kashier_delete_requested_at")).isNotNull();
        assertThat(ledgerTypes(f.tenant())).contains("billing_closed");
        assertThat(calls).as("no refund, no charge").isEmpty();

        Fixture busy = midPeriod("pro", "month", 14, 16);
        answerPays(new PaymentResult(Outcome.AMBIGUOUS, 504, null, null, null, null));
        post(busy, "/api/v1/billing/upgrade", upgradeBody("max", "month", 69300));
        ResponseEntity<String> refused = ops("/api/v1/ops/billing/tenants/" + busy.tenant() + "/close", "{\"apply\":true}");
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(sub(busy).get("state")).isEqualTo("active");
        assertThat(ops("/api/v1/ops/billing/tenants/" + busy.tenant() + "/close", "{}").getStatusCode().value()).isEqualTo(409);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        assertThat(rest.exchange("/api/v1/ops/billing/tenants/" + f.tenant() + "/close", HttpMethod.POST,
            new HttpEntity<>("{}", h), String.class).getStatusCode().value()).as("no ops secret").isEqualTo(403);
    }

    // ── I: isolation + roles ────────────────────────────────────────────────────

    @Test
    void i1_ownerOnly_ownTenantOnly() {
        Fixture a = midPeriod("pro", "month", 14, 16);
        Fixture b = midPeriod("plus", "month", 14, 16);
        post(b, "/api/v1/billing/cancel", "");
        // A sees only A: no cancel of B's leaks into A's status
        JsonNode st = json(get(a, "/api/v1/billing/plan-change"));
        assertThat(st.has("cancel")).isFalse();
        // quotes read the caller's own subscription: A is on pro (pro → pro is no change), B on plus (plus → pro upgrades)
        assertThat(json(get(a, "/api/v1/billing/plan-change/quote?plan=max&interval=month")).get("chargeMinor").asLong())
            .isEqualTo(69_300L);
        assertThat(json(get(a, "/api/v1/billing/plan-change/quote?plan=pro&interval=month")).path("code").asText())
            .isEqualTo("NO_CHANGE");
        assertThat(json(get(b, "/api/v1/billing/plan-change/quote?plan=pro&interval=month")).get("kind").asText())
            .isEqualTo("upgrade");
        // A's cancel touches only A
        post(a, "/api/v1/billing/cancel", "");
        assertThat(sub(b).get("cancel_source")).isEqualTo("owner");
        assertThat(sub(a).get("cancel_at_period_end")).isEqualTo(true);

        UUID manager = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'mgr', ?, 'h', 'manager'::user_role, true)", manager, a.tenant(), "mgr-" + manager + "@test.local");
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt.issueAccessToken(manager, a.tenant(), "manager"));
        h.setContentType(MediaType.APPLICATION_JSON);
        assertThat(rest.exchange("/api/v1/billing/upgrade", HttpMethod.POST,
            new HttpEntity<>(upgradeBody("max", "month", 69300), h), String.class).getStatusCode().value()).isEqualTo(403);
        for (String path : List.of("/api/v1/billing/plan-change", "/api/v1/billing/plan-change/quote?plan=max&interval=month")) {
            assertThat(rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class).getStatusCode().value())
                .as("manager GET %s", path).isEqualTo(403);
        }
        assertThat(calls).isEmpty();
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    /** An active subscription {@code daysIn} days into its period with {@code daysLeft} days left. */
    Fixture midPeriod(String plan, String interval, int daysIn, int daysLeft) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        OffsetDateTime start = now.minusDays(daysIn);
        OffsetDateTime end = now.plusDays(daysLeft).minusMinutes(5);
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "S7a " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)", tenant,
            CustomerReferences.forTenant(tenant));
        UUID pm = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4,
                brand, kashier_session_id) VALUES (?, ?, 'test', ?, ?, '1019', 'Visa', ?)
            """, pm, tenant, cipher.encryptCardToken(tenant, pm, "test", TOKEN),
            cipher.encryptAgreementId(tenant, pm, "test", AGREEMENT), "sess" + pm.toString().replace("-", "").substring(0, 20));
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', ?, ?, 1, 'test', ?, ?, ?) RETURNING id
            """, UUID.class, tenant, plan, interval, start, end, start);
        return new Fixture(tenant, owner, sub, pm, start, end);
    }

    static String upgradeBody(String plan, String interval, long amount) {
        return "{\"planCode\":\"" + plan + "\",\"interval\":\"" + interval + "\",\"expectedAmountMinor\":" + amount + "}";
    }

    ResponseEntity<String> get(Fixture f, String path) {
        return send(f, HttpMethod.GET, path, null);
    }

    ResponseEntity<String> post(Fixture f, String path, String body) {
        return send(f, HttpMethod.POST, path, body);
    }

    ResponseEntity<String> send(Fixture f, HttpMethod method, String path, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt.issueAccessToken(f.owner(), f.tenant(), "owner"));
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, method, new HttpEntity<>(body, h), String.class);
    }

    ResponseEntity<String> ops(String path, String body) {
        HttpHeaders h = new HttpHeaders();
        h.set("X-Ops-Secret", OPS);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> r) {
        try {
            return M.readTree(r.getBody());
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + r.getStatusCode() + " " + r.getBody(), e);
        }
    }

    Map<String, Object> sub(Fixture f) {
        return pg.queryForMap("SELECT * FROM billing_subscriptions WHERE id = ?", f.sub());
    }

    List<String> attempts(UUID tenant) {
        return pg.queryForList("SELECT status FROM billing_charge_attempts WHERE tenant_id = ? ORDER BY created_at",
            String.class, tenant);
    }

    List<String> ledgerTypes(UUID tenant) {
        return pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ? ORDER BY created_at", String.class, tenant);
    }

    static OrderLookup capturedOrder(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", amountMinor, "EGP",
            amountMinor, 0L, List.of(new OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    static Instant ts(Object v) {
        if (v instanceof java.sql.Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        throw new IllegalArgumentException(String.valueOf(v));
    }
}
