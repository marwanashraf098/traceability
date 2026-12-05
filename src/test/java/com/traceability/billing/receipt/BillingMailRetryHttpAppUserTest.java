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
 * 2026-12-05 (prod): Resend's free daily quota ran out at ~23:20 Cairo; every billing email failed with
 * last_send_error "RuntimeException" and the 5 linear retries (10 min × attempts) would have run out in under two
 * hours. Whole app as app_user (RLS on), email a mock gateway, both sweeps built here (JobRunr off in tests):
 * <ul>
 *   <li>m1: a quota refusal is stored with its SMTP code + Resend's words (receipt ≤ 200, notice ≤ 100), and operators
 *       get ONE "quota reached" alert for several failures the same day.</li>
 *   <li>m2: backoff — retry-after × 2^(attempts − 1), capped at 12 h, at least 1 h after a quota refusal; none after
 *       the last attempt.</li>
 *   <li>m3: the two prod rows' shape (failed, 1 attempt, "RuntimeException", 23:20 / 23:27) are resent by the sweeps
 *       after deploy — no ops call needed.</li>
 *   <li>m4: the default schedule spans at least 48 h.</li>
 * </ul>
 * Revert checks: sweep SQL back to "retry-after × attempts" → m2 red; drop the quota floor → m2 red; sender back to
 * getClass().getSimpleName() → m1 red; drop the once-a-day guard → m1 red (two quota alerts).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class BillingMailRetryHttpAppUserTest {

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
    @Autowired com.traceability.billing.recovery.BillingRecoverySettings recoverySettings;
    @Autowired com.traceability.billing.recovery.BillingNoticeSender noticeSender;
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
    com.traceability.billing.recovery.BillingRecoverySweepJob noticeSweep;

    final List<String> refs = new CopyOnWriteArrayList<>();
    final Map<String, Long> captured = new ConcurrentHashMap<>();

    record Fixture(UUID tenant, UUID sub, UUID pm, UUID owner, String ownerEmail, OffsetDateTime periodStart,
                   OffsetDateTime periodEnd) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        sweep = new BillingReceiptSweepJob(receipts, settings, alerter, owner, appJdbc, txm, jobScheduler);
        noticeSweep = new com.traceability.billing.recovery.BillingRecoverySweepJob(recoverySettings, alerter, owner,
            appJdbc, txm, jobScheduler);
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
        pg.update("UPDATE billing_notices SET send_status = 'unknown' WHERE send_status IN ('queued', 'failed', 'sending')");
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

    static RuntimeException quota() {
        return com.traceability.notifications.EmailSendException.classify(new RuntimeException(
            "550 5.7.1 daily_quota_exceeded: You have reached your daily email sending quota"));
    }

    UUID receiptFor(Fixture f) {
        renewals.renew(f.tenant(), f.sub(), null, "test", false);
        return onlyReceiptId(f.tenant());
    }

    UUID notice(UUID tenant) {
        return pg.queryForObject("""
            INSERT INTO billing_notices (tenant_id, kind, notice_key, mode, payload)
            VALUES (?, 'payment_failed', ?, 'test', ?::jsonb) RETURNING id
            """, UUID.class, tenant, "chargeback:" + UUID.randomUUID(),
            "{\"reason\":\"chargeback\",\"plan_code\":\"plus\",\"interval\":\"month\",\"amount_minor\":99900,"
                + "\"downgrade_at\":\"2026-12-06T01:00:00Z\",\"card_brand\":\"Visa\",\"card_last4\":\"1019\"}");
    }

    void failedAgo(String table, UUID id, int attempts, String error, String ago) {
        pg.update("UPDATE " + table + " SET send_status = 'failed', send_attempts = ?, last_send_error = ?, "
            + "send_started_at = now() - ?::interval WHERE id = ?", attempts, error, ago, id);
    }

    // ── m1: the reason is kept, one quota alert a day ───────────────────────────

    @Test
    void m1_quota_reasonStored_receiptAndNotice_oneOpsAlertForAll() {
        Fixture a = dueSubscription();
        Fixture b = dueSubscription();
        UUID receipt = receiptFor(a);
        UUID notice = notice(b.tenant());
        doThrow(quota()).when(email).send(eq(a.ownerEmail()), anyString(), anyString());
        doThrow(quota()).when(email).send(eq(b.ownerEmail()), anyString(), anyString());

        assertThat(sender.send(a.tenant(), receipt)).isEqualTo(BillingReceiptSender.Outcome.FAILED);
        assertThat(noticeSender.send(b.tenant(), notice))
            .isEqualTo(com.traceability.billing.recovery.BillingNoticeSender.Outcome.FAILED);

        String rErr = (String) onlyReceipt(a.tenant()).get("last_send_error");
        assertThat(rErr).startsWith("quota smtp 550: ").contains("daily_quota_exceeded");
        assertThat(rErr.length()).isLessThanOrEqualTo(200);
        String nErr = pg.queryForObject("SELECT last_send_error FROM billing_notices WHERE id = ?", String.class, notice);
        assertThat(nErr).startsWith("quota smtp 550: ");
        assertThat(nErr.length()).isLessThanOrEqualTo(100);

        // a third quota failure the same day → still ONE quota alert
        Fixture c = dueSubscription();
        UUID receipt2 = receiptFor(c);
        doThrow(quota()).when(email).send(eq(c.ownerEmail()), anyString(), anyString());
        sender.send(c.tenant(), receipt2);
        verify(email, times(1)).send(eq(OPS), contains("Email sending quota reached"), anyString());
    }

    // ── m2: backoff ─────────────────────────────────────────────────────────────

    @Test
    void m2_backoff_exponential_cappedAt12h_quotaWaitsAnHour_noneAfterTheLastAttempt() {
        Fixture f = dueSubscription();
        UUID id = receiptFor(f);
        int max = settings.maxAttempts();

        failedAgo("billing_receipts", id, 1, "quota smtp 550: daily_quota_exceeded", "30 minutes");
        assertThat(sweep.resendUnsent()).isZero();              // quota: not before 1 h
        failedAgo("billing_receipts", id, 1, "quota smtp 550: daily_quota_exceeded", "61 minutes");
        assertThat(sweep.resendUnsent()).isEqualTo(1);

        failedAgo("billing_receipts", id, 3, "rate_limited smtp 421: x", "30 minutes");
        assertThat(sweep.resendUnsent()).isZero();              // 10 min × 2² = 40 min
        failedAgo("billing_receipts", id, 3, "rate_limited smtp 421: x", "41 minutes");
        assertThat(sweep.resendUnsent()).isEqualTo(1);

        failedAgo("billing_receipts", id, max - 1, "refused smtp 554: x", "11 hours 59 minutes");
        assertThat(sweep.resendUnsent()).isZero();              // capped at 12 h, not 10 min × 2⁹
        failedAgo("billing_receipts", id, max - 1, "refused smtp 554: x", "12 hours 1 minute");
        assertThat(sweep.resendUnsent()).isEqualTo(1);

        failedAgo("billing_receipts", id, max, "refused smtp 554: x", "30 days");
        assertThat(sweep.resendUnsent()).isZero();              // the last attempt was used
    }

    // ── m3: the two failed prod rows are resent after deploy ────────────────────

    @Test
    void m3_prodShapedFailedRows_resentBySweeps_noOpsCall() {
        Fixture a = dueSubscription();
        Fixture b = dueSubscription();
        UUID receipt = receiptFor(a);
        UUID notice = notice(b.tenant());
        failedAgo("billing_receipts", receipt, 1, "RuntimeException", "1 hour");
        failedAgo("billing_notices", notice, 1, "RuntimeException", "1 hour");
        reset(jobScheduler);
        assertThat(sweep.resendUnsent()).isEqualTo(1);
        assertThat(noticeSweep.sweep().resent()).isEqualTo(1);
        verify(jobScheduler, times(2)).enqueue(any(IocJobLambda.class));

        // …and the resend itself goes through once the quota is back
        assertThat(sender.send(a.tenant(), receipt)).isEqualTo(BillingReceiptSender.Outcome.SENT);
        assertThat(noticeSender.send(b.tenant(), notice))
            .isEqualTo(com.traceability.billing.recovery.BillingNoticeSender.Outcome.SENT);
        verify(email).send(eq(b.ownerEmail()), contains("We couldn't collect your Traced payment"), anyString());
    }

    // ── m4: the schedule spans ≥ 48 h ───────────────────────────────────────────

    @Test
    void m4_defaultSchedule_spansAtLeast48h_bothKinds() {
        long receiptSpan = span(settings.retryAfter().toSeconds(), settings.retryCap().toSeconds(), settings.maxAttempts());
        long noticeSpan = span(recoverySettings.noticeRetryAfter().toSeconds(), recoverySettings.noticeRetryCap().toSeconds(),
            recoverySettings.noticeMaxAttempts());
        assertThat(receiptSpan).isGreaterThanOrEqualTo(48 * 3600L);
        assertThat(noticeSpan).isGreaterThanOrEqualTo(48 * 3600L);
        assertThat(settings.quotaRetry().toSeconds()).isGreaterThanOrEqualTo(3600);
        assertThat(recoverySettings.noticeQuotaRetry().toSeconds()).isGreaterThanOrEqualTo(3600);
    }

    static long span(long base, long cap, int maxAttempts) {
        long total = 0;
        for (int n = 1; n < maxAttempts; n++) total += Math.min(base * (1L << (n - 1)), cap);
        return total;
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

}
