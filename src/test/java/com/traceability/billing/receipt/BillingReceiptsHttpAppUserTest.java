package com.traceability.billing.receipt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.checkout.BillingActivationService;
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
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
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

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kashier S5b — payment receipts + payment history with the WHOLE app running as app_user (RLS on). Kashier is the
 * renewal / session seam; email is a mock gateway; the receipt sweep is built here (its JobRunr server is off in tests).
 *
 * Revert checks (docs/PROGRESS.md, Kashier S5b): the send claim's status guard removed → e1 / e2 red (two emails);
 * the card token put into the receipt (payment reference) → f1 red; the savepoint removed → a receipt failure blocks
 * the settle → g1 red; the counter trigger dropped → n2 red (a jump is accepted).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class BillingReceiptsHttpAppUserTest {

    static final String TOKEN = "fake-card-token-s5b-7731";
    static final String AGREEMENT = "fake-agreement-s5b-5520";
    static final String PAY_KEY = "test-payment-api-key-fixture";
    static final String OPS = "ops@test.local";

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
        r.add("traced.billing.alert-emails", () -> OPS);
        r.add("traced.billing.receipts.missing-after-seconds", () -> "0");
        r.add("traced.billing.receipts.queued-after-seconds", () -> "0");
        r.add("traced.billing.receipts.retry-after-seconds", () -> "0");
        r.add("traced.billing.receipts.stuck-after-seconds", () -> "600");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired BillingRenewalService renewals;
    @Autowired BillingActivationService activation;
    @Autowired BillingReceipts receipts;
    @Autowired BillingReceiptSender sender;
    @Autowired BillingReceiptSettings settings;
    @Autowired BillingRenewalAlerter alerter;
    @Autowired BillingCardCipher cipher;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired JwtService jwt;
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
    BillingReceiptSweepJob sweep;

    final List<String> refs = new CopyOnWriteArrayList<>();
    final Map<String, Long> captured = new ConcurrentHashMap<>();

    record Fixture(UUID tenant, UUID sub, UUID pm, UUID owner, String ownerEmail, OffsetDateTime periodStart,
                   OffsetDateTime periodEnd) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        sweep = new BillingReceiptSweepJob(receipts, settings, alerter, owner, appJdbc, txm, jobScheduler);
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup, sessions, email);
        refs.clear();
        captured.clear();
        pg.execute("DROP TRIGGER IF EXISTS s5b_test_fail ON billing_receipts");
        pg.update("UPDATE billing_subscriptions SET state = 'free', mode = NULL WHERE state = 'active'");
        pg.update("UPDATE billing_charge_attempts SET status = 'failed', settled_at = now(), settled_by = 'ops' "
            + "WHERE status IN ('pending', 'failed_ambiguous', 'needs_review')");
        // Earlier tests' receipts must not be swept / sent by this test.
        pg.update("UPDATE billing_receipts SET send_status = 'unknown' WHERE send_status IN ('queued', 'failed', 'sending')");
        succeedPays();
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            Long amount = captured.get(ref);
            return amount == null ? new OrderLookup(LookupOutcome.NOT_FOUND, null) : capturedOrder(ref, "TX-" + ref, amount);
        }).when(kashier).orderByReference(anyString());
    }

    void succeedPays() {
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            KashierAmount amount = inv.getArgument(1);
            refs.add(ref);
            captured.put(ref, amount.minor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + ref, "TX-" + ref);
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    // ── issued inside the settle, sent once ─────────────────────────────────────

    @Test
    void r1_renewal_receiptIssuedInTheSettle_snapshot_thenOneEmailToTheOldestOwner() {
        Fixture f = dueSubscription();
        UUID younger = user(f.tenant(), "owner");   // a second, newer owner never gets it
        assertThat(renewals.renew(f.tenant(), f.sub(), null, "test", false))
            .isEqualTo(BillingRenewalService.Outcome.SUCCEEDED);

        Map<String, Object> r = onlyReceipt(f.tenant());
        UUID attempt = (UUID) r.get("attempt_id");
        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", attempt);
        Map<String, Object> p = pg.queryForMap("SELECT * FROM billing_periods WHERE id = ?", a.get("period_id"));
        int year = ReceiptFormat.cairoDate(odt(a.get("settled_at"))).getYear();
        assertThat((String) r.get("receipt_number")).matches("TRC-TEST-" + year + "-\\d{6}");
        assertThat(r.get("series")).isEqualTo("test-" + year);
        assertThat(r.get("kind")).isEqualTo("renewal");
        assertThat(r.get("mode")).isEqualTo("test");
        assertThat(r.get("plan_code")).isEqualTo("plus");
        assertThat(r.get("interval")).isEqualTo("month");
        assertThat(odt(r.get("period_start")).toInstant()).isEqualTo(odt(p.get("period_start")).toInstant());
        assertThat(odt(r.get("period_end")).toInstant()).isEqualTo(odt(p.get("period_end")).toInstant());
        assertThat(odt(r.get("paid_at")).toInstant()).isEqualTo(odt(a.get("settled_at")).toInstant());
        assertThat(r.get("amount_minor")).isEqualTo(99_900L);
        assertThat(r.get("card_brand")).isEqualTo("Visa");
        assertThat(r.get("card_last4")).isEqualTo("1019");
        assertThat(r.get("payment_reference")).isEqualTo(a.get("transaction_id"));
        assertThat(r.get("billed_to")).isEqualTo(pg.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, f.tenant()));
        assertThat(r.get("send_status")).isEqualTo("queued");
        verify(jobScheduler, atLeastOnce()).enqueue(any(IocJobLambda.class));

        assertThat(sender.send(f.tenant(), (UUID) r.get("id"))).isEqualTo(BillingReceiptSender.Outcome.SENT);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(email, times(1)).send(eq(f.ownerEmail()), subject.capture(), body.capture());
        verify(email, never()).send(eq("owner-" + younger + "@test.local"), anyString(), anyString());
        assertThat(subject.getValue()).isEqualTo("[TEST] إيصال دفع / Payment receipt " + r.get("receipt_number") + " · Traced");
        assertThat(body.getValue()).contains((String) r.get("receipt_number")).contains("EGP 999.00")
            .contains("999.00 ج.م").contains("incl. VAT").contains("شاملة ضريبة القيمة المضافة")
            .contains("Visa •••• 1019").contains((String) a.get("transaction_id")).contains("[TEST]");
        assertThat(pg.queryForObject("SELECT send_status FROM billing_receipts WHERE id = ?", String.class, r.get("id")))
            .isEqualTo("sent");

        // Every later settle / send changes nothing: the attempt is settled, the receipt is sent.
        assertThat(renewals.settleByLookup(f.tenant(), attempt, null, "webhook"))
            .isEqualTo(BillingRenewalService.Outcome.NOTHING);
        assertThat(sender.send(f.tenant(), (UUID) r.get("id"))).isEqualTo(BillingReceiptSender.Outcome.NOT_CLAIMED);
        verify(email, times(1)).send(anyString(), anyString(), anyString());
        assertThat(receiptCount(f.tenant())).isEqualTo(1);
    }

    @Test
    void e1_everySettleSource_oneReceipt_twoSettlersAtOnce() throws Exception {
        Fixture f = dueSubscription();
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            refs.add(ref);
            captured.put(ref, ((KashierAmount) inv.getArgument(1)).minor());   // Kashier took it …
            return new PaymentResult(Outcome.AMBIGUOUS, 0, null, null, null, null);   // … the answer was lost
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        UUID attempt = pg.queryForObject("SELECT id FROM billing_charge_attempts WHERE tenant_id = ?", UUID.class, f.tenant());
        assertThat(receiptCount(f.tenant())).isZero();

        // The webhook settle and the reconciler at the same time.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> one = pool.submit(() -> renewals.settleByLookup(f.tenant(), attempt, null, "webhook"));
            Future<?> two = pool.submit(() -> renewals.settleByLookup(f.tenant(), attempt, null, "reconcile"));
            one.get(30, TimeUnit.SECONDS);
            two.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE id = ?", String.class, attempt))
            .isEqualTo("succeeded");
        // Then ops resolve and the sweep: nothing new.
        renewals.opsResolve(f.tenant(), attempt, true);
        sweep.issueMissing();
        assertThat(receiptCount(f.tenant())).isEqualTo(1);

        UUID receipt = onlyReceiptId(f.tenant());
        sender.send(f.tenant(), receipt);
        sender.send(f.tenant(), receipt);
        sweep.sweep();
        sender.send(f.tenant(), receipt);
        verify(email, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void e2_twoSendersAtOnce_oneEmail() throws Exception {
        Fixture f = dueSubscription();
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        UUID receipt = onlyReceiptId(f.tenant());
        CountDownLatch inSend = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            inSend.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).when(email).send(anyString(), anyString(), anyString());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<BillingReceiptSender.Outcome> one = pool.submit(() -> sender.send(f.tenant(), receipt));
            assertThat(inSend.await(10, TimeUnit.SECONDS)).isTrue();
            Future<BillingReceiptSender.Outcome> two = pool.submit(() -> sender.send(f.tenant(), receipt));
            assertThat(two.get(20, TimeUnit.SECONDS)).isEqualTo(BillingReceiptSender.Outcome.NOT_CLAIMED);
            release.countDown();
            assertThat(one.get(20, TimeUnit.SECONDS)).isEqualTo(BillingReceiptSender.Outcome.SENT);
        } finally {
            pool.shutdownNow();
        }
        verify(email, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void f1_firstPayment_receipt_noTokenOrAgreementAnywhere(CapturedOutput out) {
        Fixture f = freeTenant();
        UUID attempt = UUID.randomUUID();
        String ref = MerchantOrderIds.generate(f.tenant(), attempt);
        String session = "sess" + attempt.toString().replace("-", "").substring(0, 20);
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status,
                plan_code, interval, plan_version, kashier_session_id, session_url, session_expires_at)
            VALUES (?, ?, 'first', ?, 99900, 'test', 'pending', 'plus', 'month', 1, ?, 'https://payments.kashier.io/s',
                    now() + interval '30 minutes')
            """, attempt, f.tenant(), ref, session);
        when(sessions.sessionPayment(session)).thenReturn(new KashierClient.SessionPayment("PAID", 99_900L, ref,
            "kashier-order-1", "TX-FIRST-" + attempt.toString().substring(0, 8), "VISA", "4242",
            new KashierClient.CardCredentials(TOKEN, AGREEMENT)));

        assertThat(activation.settle(f.tenant(), attempt, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        Map<String, Object> r = onlyReceipt(f.tenant());
        assertThat(r.get("kind")).isEqualTo("first");
        assertThat(r.get("card_brand")).isEqualTo("VISA");
        assertThat(r.get("card_last4")).isEqualTo("4242");
        assertThat(r.get("payment_reference")).isEqualTo("TX-FIRST-" + attempt.toString().substring(0, 8));
        assertThat(pg.queryForObject("SELECT payment_method_id FROM billing_charge_attempts WHERE id = ?", UUID.class, attempt))
            .as("the first attempt names the card it saved").isNotNull();

        sender.send(f.tenant(), (UUID) r.get("id"));
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(email).send(eq(f.ownerEmail()), subject.capture(), body.capture());
        assertThat(body.getValue()).contains("first payment").contains("أول دفعة").contains("VISA •••• 4242");
        for (String s : List.of(subject.getValue(), body.getValue(), out.getAll(),
                pg.queryForObject("SELECT r::text FROM billing_receipts r WHERE id = ?", String.class, r.get("id")))) {
            assertThat(s).doesNotContain(TOKEN).doesNotContain(AGREEMENT).doesNotContain(PAY_KEY);
        }
    }

    // ── a receipt never blocks a payment ────────────────────────────────────────

    @Test
    void g1_receiptInsertFails_settleStillCommits_alerted_sweepIssuesExactlyOne_numberNotLost() {
        Fixture f = dueSubscription();
        String series = "test-" + ReceiptFormat.cairoDate(OffsetDateTime.now()).getYear();
        Long before = counter(series);
        failReceiptInserts();

        assertThat(renewals.renew(f.tenant(), f.sub(), null, "test", false))
            .isEqualTo(BillingRenewalService.Outcome.SUCCEEDED);
        assertThat(attemptStatuses(f.tenant())).containsExactly("succeeded");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_periods WHERE subscription_id = ? AND status = 'paid'",
            Integer.class, f.sub())).isEqualTo(1);
        assertThat(odt(pg.queryForObject("SELECT current_period_start FROM billing_subscriptions WHERE id = ?",
            Object.class, f.sub())).toInstant()).as("subscription advanced").isEqualTo(f.periodEnd().toInstant());
        assertThat(receiptCount(f.tenant())).isZero();
        assertThat(counter(series)).as("the number taken in the rolled-back savepoint is given back").isEqualTo(before);
        verify(email).send(eq(OPS), contains("Receipt not issued"), contains(f.tenant().toString()));

        pg.execute("DROP TRIGGER s5b_test_fail ON billing_receipts");
        assertThat(sweep.issueMissing()).isGreaterThanOrEqualTo(1);
        assertThat(sweep.issueMissing()).isZero();
        assertThat(receiptCount(f.tenant())).isEqualTo(1);
        Map<String, Object> r = onlyReceipt(f.tenant());
        assertThat(r.get("seq")).isEqualTo((before == null ? 0L : before) + 1);
        verify(jobScheduler, atLeastOnce()).enqueue(any(IocJobLambda.class));
    }

    @Test
    void g2_noBackfill_aChargeSettledBeforeReceiptsExisted_neverGetsOne() {
        Fixture f = dueSubscription();
        failReceiptInserts();
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        pg.execute("DROP TRIGGER s5b_test_fail ON billing_receipts");
        pg.update("UPDATE billing_charge_attempts SET settled_at = '2026-01-15T10:00:00Z' WHERE tenant_id = ?", f.tenant());
        sweep.issueMissing();
        assertThat(receiptCount(f.tenant())).isZero();
    }

    // ── numbers ─────────────────────────────────────────────────────────────────

    @Test
    void n1_concurrentSettles_contiguousNumbers_noGapNoDuplicate() throws Exception {
        List<Fixture> fs = new ArrayList<>();
        for (int i = 0; i < 8; i++) fs.add(dueSubscription());
        String series = "test-" + ReceiptFormat.cairoDate(OffsetDateTime.now()).getYear();
        long before = counter(series) == null ? 0 : counter(series);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> all = new ArrayList<>();
            for (Fixture f : fs) all.add(pool.submit(() -> renewals.renew(f.tenant(), f.sub(), null, "test", false)));
            for (Future<?> x : all) x.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        List<Long> seqs = new ArrayList<>();
        for (Fixture f : fs) seqs.add(pg.queryForObject("SELECT seq FROM billing_receipts WHERE tenant_id = ?", Long.class, f.tenant()));
        assertThat(seqs).containsExactlyInAnyOrderElementsOf(LongStream.rangeClosed(before + 1, before + 8).boxed().toList());
        assertThat(counter(series)).isEqualTo(before + 8);
    }

    @Test
    void n2_counter_onlyEverMovesUpByOne_neverDeleted() {
        TransactionTemplate tx = new TransactionTemplate(txm);
        String series = "live-2091";
        tx.executeWithoutResult(s -> appJdbc.update(
            "INSERT INTO billing_receipt_counters (series, last_number) VALUES (?, 1)", series));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> appJdbc.update(
            "UPDATE billing_receipt_counters SET last_number = last_number + 2 WHERE series = ?", series)))
            .as("a jump").hasMessageContaining("moves up by one");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> appJdbc.update(
            "UPDATE billing_receipt_counters SET last_number = last_number - 1 WHERE series = ?", series)))
            .as("a decrease").isInstanceOf(Exception.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> appJdbc.update(
            "INSERT INTO billing_receipt_counters (series, last_number) VALUES ('live-2092', 7)")))
            .as("a series starting past 1").hasMessageContaining("starts at 1");
        tx.executeWithoutResult(s -> appJdbc.update(
            "UPDATE billing_receipt_counters SET last_number = last_number + 1 WHERE series = ?", series));
        assertThat(counter(series)).isEqualTo(2L);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> appJdbc.update(
            "DELETE FROM billing_receipt_counters WHERE series = ?", series))).as("app_user: no DELETE").isInstanceOf(Exception.class);
        assertThatThrownBy(() -> pg.update("DELETE FROM billing_receipt_counters WHERE series = ?", series))
            .as("even the owner").hasMessageContaining("never deleted");
        assertThatThrownBy(() -> pg.update("UPDATE billing_receipt_counters SET last_number = 50 WHERE series = ?", series))
            .as("even the owner").hasMessageContaining("moves up by one");
        assertThat(counter(series)).isEqualTo(2L);
    }

    @Test
    void n3_receipt_isImmutable_exceptItsSendState() {
        Fixture f = dueSubscription();
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        UUID id = onlyReceiptId(f.tenant());
        assertThatThrownBy(() -> pg.update("UPDATE billing_receipts SET amount_minor = 1 WHERE id = ?", id))
            .hasMessageContaining("never changed");
        TransactionTemplate tx = new TransactionTemplate(txm);
        assertThatThrownBy(() -> TenantContext.runAs(f.tenant(), () -> tx.execute(s -> appJdbc.update(
            "UPDATE billing_receipts SET receipt_number = 'TRC-2026-999999' WHERE id = ?", id))))
            .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> TenantContext.runAs(f.tenant(), () -> tx.execute(s -> appJdbc.update(
            "DELETE FROM billing_receipts WHERE id = ?", id)))).isInstanceOf(Exception.class);
        assertThat(onlyReceipt(f.tenant()).get("amount_minor")).isEqualTo(99_900L);
    }

    // ── send failures, the sweep ────────────────────────────────────────────────

    @Test
    void s1_sendFailure_failed_resentBySweep_cappedWithAlert() {
        Fixture f = dueSubscription();
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        UUID id = onlyReceiptId(f.tenant());
        doThrow(new RuntimeException("smtp down")).when(email).send(eq(f.ownerEmail()), anyString(), anyString());
        assertThat(sender.send(f.tenant(), id)).isEqualTo(BillingReceiptSender.Outcome.FAILED);
        Map<String, Object> r = onlyReceipt(f.tenant());
        assertThat(r.get("send_status")).isEqualTo("failed");
        assertThat(r.get("send_attempts")).isEqualTo(1);
        assertThat(r.get("last_send_error")).isEqualTo("RuntimeException");

        reset(jobScheduler);
        assertThat(sweep.resendUnsent()).isGreaterThanOrEqualTo(1);
        verify(jobScheduler, atLeastOnce()).enqueue(any(IocJobLambda.class));

        // The last allowed attempt fails → operators alerted, never tried again.
        pg.update("UPDATE billing_receipts SET send_attempts = ? WHERE id = ?", settings.maxAttempts() - 1, id);
        assertThat(sender.send(f.tenant(), id)).isEqualTo(BillingReceiptSender.Outcome.FAILED);
        verify(email).send(eq(OPS), contains("Receipt email not sent"), contains(id.toString()));
        assertThat(sender.send(f.tenant(), id)).isEqualTo(BillingReceiptSender.Outcome.NOT_CLAIMED);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_receipts WHERE id = ? AND " + "send_status = 'failed'",
            Integer.class, id)).isEqualTo(1);
    }

    @Test
    void s2_stuckWhileSending_unknown_alerted_neverResent() {
        Fixture f = dueSubscription();
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        UUID id = onlyReceiptId(f.tenant());
        pg.update("UPDATE billing_receipts SET send_status = 'sending', send_attempts = 1, "
            + "send_started_at = now() - interval '1 hour' WHERE id = ?", id);
        assertThat(sweep.markStuck()).isGreaterThanOrEqualTo(1);
        assertThat(onlyReceipt(f.tenant()).get("send_status")).isEqualTo("unknown");
        verify(email).send(eq(OPS), contains("may not have been sent"), contains(f.tenant().toString()));
        reset(jobScheduler);
        sweep.resendUnsent();
        assertThat(sender.send(f.tenant(), id)).isEqualTo(BillingReceiptSender.Outcome.NOT_CLAIMED);
        verify(email, never()).send(eq(f.ownerEmail()), anyString(), anyString());
    }

    @Test
    void s3_noActiveOwnerEmail_failed_notSent() {
        Fixture f = dueSubscription();
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        pg.update("UPDATE users SET active = false WHERE tenant_id = ?", f.tenant());
        assertThat(sender.send(f.tenant(), onlyReceiptId(f.tenant()))).isEqualTo(BillingReceiptSender.Outcome.FAILED);
        assertThat(onlyReceipt(f.tenant()).get("last_send_error")).isEqualTo("no_owner_email");
        verify(email, never()).send(anyString(), anyString(), anyString());
    }

    @Test
    void s4_emailJob_isNeverRetriedByJobRunr() throws Exception {
        org.jobrunr.jobs.annotations.Job job = BillingReceiptEmailJob.class
            .getMethod("send", UUID.class, UUID.class).getAnnotation(org.jobrunr.jobs.annotations.Job.class);
        assertThat(job.retries()).isZero();
    }

    // ── payment history ─────────────────────────────────────────────────────────

    @Test
    void h1_history_ownerOnly_newestFirst_statuses_hidesAbandonedCheckouts_otherTenantSeesNothing() {
        Fixture f = dueSubscription();
        OffsetDateTime t0 = OffsetDateTime.now(ZoneOffset.UTC).minusDays(40);
        // An old first payment with no receipt (before receipts), an abandoned checkout (hidden), and renewal tries.
        UUID oldFirst = attemptRow(f, "first", "succeeded", t0, null);
        attemptRow(f, "first", "expired", t0.plusMinutes(5), null);
        UUID declined = attemptRow(f, "renewal", "declined", t0.plusDays(1), t0.plusDays(1));
        UUID failed = attemptRow(f, "renewal", "failed", t0.plusDays(2), t0.plusDays(2));
        UUID ambiguous = attemptRow(f, "renewal", "failed_ambiguous", t0.plusDays(3), t0.plusDays(3));
        renewals.renew(f.tenant(), f.sub(), null, "test", false);   // newest: paid, with a receipt
        String number = (String) onlyReceipt(f.tenant()).get("receipt_number");

        ResponseEntity<String> res = get("/api/v1/billing/payments", owner(f));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getHeaders().getCacheControl()).contains("no-store");
        JsonNode body = json(res);
        JsonNode rows = body.path("payments");
        assertThat(rows.size()).isEqualTo(5);
        assertThat(rows.get(0).path("status").asText()).isEqualTo("paid");
        assertThat(rows.get(0).path("receiptNumber").asText()).isEqualTo(number);
        assertThat(rows.get(0).path("card").path("brand").asText()).isEqualTo("Visa");
        assertThat(rows.get(0).path("card").path("last4").asText()).isEqualTo("1019");
        assertThat(rows.get(0).path("test").asBoolean()).isTrue();
        assertThat(rows.get(0).path("kind").asText()).isEqualTo("renewal");
        assertThat(rows.get(0).path("planCode").asText()).isEqualTo("plus");
        assertThat(rows.get(0).path("amountMinor").asLong()).isEqualTo(99_900L);
        assertThat(rows.get(0).has("periodFrom")).isTrue();
        assertThat(ids(rows)).containsExactly(rows.get(0).path("id").asText(), ambiguous.toString(), failed.toString(),
            declined.toString(), oldFirst.toString());
        assertThat(statuses(rows)).containsExactly("paid", "processing", "not_charged", "declined", "paid");
        assertThat(rows.get(4).has("receiptNumber")).as("paid before receipts existed").isFalse();
        assertThat(body.path("hasMore").asBoolean()).isFalse();
        assertThat(res.getBody()).doesNotContain(TOKEN).doesNotContain(AGREEMENT).doesNotContain("merchant")
            .doesNotContain("TX-");

        // Paging: 2 a page.
        JsonNode p0 = json(get("/api/v1/billing/payments?page=0&size=2", owner(f)));
        JsonNode p2 = json(get("/api/v1/billing/payments?page=2&size=2", owner(f)));
        assertThat(p0.path("payments").size()).isEqualTo(2);
        assertThat(p0.path("hasMore").asBoolean()).isTrue();
        assertThat(ids(p2.path("payments"))).containsExactly(oldFirst.toString());
        assertThat(p2.path("hasMore").asBoolean()).isFalse();
        assertThat(json(get("/api/v1/billing/payments?size=500", owner(f))).path("size").asInt()).isEqualTo(50);

        // Manager / worker: 403. Another tenant's owner: only their own (none).
        UUID manager = user(f.tenant(), "manager");
        assertThat(get("/api/v1/billing/payments", jwt.issueAccessToken(manager, f.tenant(), "manager")).getStatusCode())
            .isEqualTo(HttpStatus.FORBIDDEN);
        Fixture other = freeTenant();
        JsonNode theirs = json(get("/api/v1/billing/payments", owner(other)));
        assertThat(theirs.path("payments").size()).isZero();
        assertThat(get("/api/v1/billing/payments", null).getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }

    @Test
    void h2_appUser_withNoTenant_seesNoReceipts() {
        Fixture f = dueSubscription();
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        assertThat(receiptCount(f.tenant())).isEqualTo(1);
        TransactionTemplate tx = new TransactionTemplate(txm);
        Integer noTenant = tx.execute(s -> appJdbc.queryForObject("SELECT count(*) FROM billing_receipts", Integer.class));
        assertThat(noTenant).isZero();
        Fixture other = freeTenant();
        Integer otherTenant = TenantContext.runAs(other.tenant(), () -> tx.execute(s ->
            appJdbc.queryForObject("SELECT count(*) FROM billing_receipts", Integer.class)));
        assertThat(otherTenant).isZero();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    void failReceiptInserts() {
        pg.execute("""
            CREATE OR REPLACE FUNCTION s5b_test_fail() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 's5b test: receipt insert refused'; END; $$
            """);
        pg.execute("CREATE TRIGGER s5b_test_fail BEFORE INSERT ON billing_receipts FOR EACH ROW EXECUTE FUNCTION s5b_test_fail()");
    }

    UUID attemptRow(Fixture f, String kind, String status, OffsetDateTime createdAt, OffsetDateTime periodStart) {
        UUID id = UUID.randomUUID();
        UUID period = null;
        if (periodStart != null) {
            period = pg.queryForObject("""
                INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, plan_code, interval,
                    plan_version, amount_minor, status)
                VALUES (?, ?, ?, ?, 'plus', 'month', 1, 99900, 'open') RETURNING id
                """, UUID.class, f.tenant(), f.sub(), periodStart, periodStart.plusMonths(1));
        }
        boolean settled = !status.equals("failed_ambiguous");
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, period_id, kind, merchant_order_id, amount_minor, mode,
                status, plan_code, interval, plan_version, created_at, settled_at, settled_by, payment_method_id)
            VALUES (?, ?, ?, ?, ?, 99900, 'test', ?, 'plus', 'month', 1, ?, ?, ?, ?)
            """, id, f.tenant(), period, kind, MerchantOrderIds.generate(f.tenant(), id), status, createdAt,
            settled ? createdAt : null, settled ? "system" : null, "renewal".equals(kind) ? f.pm() : null);
        return id;
    }

    Fixture dueSubscription() {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        OffsetDateTime start = end.minusMonths(1);
        Fixture base = freeTenant();
        UUID pm = UUID.randomUUID();
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)",
            base.tenant(), CustomerReferences.forTenant(base.tenant()));
        pg.update("""
            INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4,
                brand, kashier_session_id) VALUES (?, ?, 'test', ?, ?, '1019', 'Visa', ?)
            """, pm, base.tenant(), cipher.encryptCardToken(base.tenant(), pm, "test", TOKEN),
            cipher.encryptAgreementId(base.tenant(), pm, "test", AGREEMENT), "sess" + pm.toString().replace("-", "").substring(0, 20));
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', 'plus', 'month', 1, 'test', ?, ?, ?) RETURNING id
            """, UUID.class, base.tenant(), start, end, start);
        return new Fixture(base.tenant(), sub, pm, base.owner(), base.ownerEmail(), start, end);
    }

    Fixture freeTenant() {
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "S5b " + tenant.toString().substring(0, 6));
        UUID owner = user(tenant, "owner");
        return new Fixture(tenant, null, null, owner, "owner-" + owner + "@test.local", null, null);
    }

    UUID user(UUID tenant, String role) {
        UUID u = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, created_at) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true, clock_timestamp())", u, tenant, role,
            role + "-" + u + "@test.local", role);
        return u;
    }

    String owner(Fixture f) {
        return jwt.issueAccessToken(f.owner(), f.tenant(), "owner");
    }

    static OrderLookup capturedOrder(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", amountMinor, "EGP",
            amountMinor, 0L, List.of(new OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    Map<String, Object> onlyReceipt(UUID tenant) {
        return pg.queryForMap("SELECT * FROM billing_receipts WHERE tenant_id = ?", tenant);
    }

    UUID onlyReceiptId(UUID tenant) {
        return pg.queryForObject("SELECT id FROM billing_receipts WHERE tenant_id = ?", UUID.class, tenant);
    }

    int receiptCount(UUID tenant) {
        return pg.queryForObject("SELECT count(*) FROM billing_receipts WHERE tenant_id = ?", Integer.class, tenant);
    }

    Long counter(String series) {
        List<Long> v = pg.queryForList("SELECT last_number FROM billing_receipt_counters WHERE series = ?", Long.class, series);
        return v.isEmpty() ? null : v.get(0);
    }

    List<String> attemptStatuses(UUID tenant) {
        return pg.queryForList("SELECT status FROM billing_charge_attempts WHERE tenant_id = ? ORDER BY created_at",
            String.class, tenant);
    }

    static OffsetDateTime odt(Object v) {
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(ZoneOffset.UTC);
        if (v instanceof OffsetDateTime o) return o;
        throw new IllegalArgumentException(String.valueOf(v));
    }

    static List<String> ids(JsonNode rows) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.path("id").asText()));
        return out;
    }

    static List<String> statuses(JsonNode rows) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.path("status").asText()));
        return out;
    }

    ResponseEntity<String> get(String path, String bearer) {
        HttpHeaders h = new HttpHeaders();
        if (bearer != null) h.setBearerAuth(bearer);
        return rest.exchange("http://localhost:" + port + path, HttpMethod.GET, new HttpEntity<>(null, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> res) {
        try {
            return M.readTree(res.getBody() == null ? "{}" : res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
