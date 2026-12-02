package com.traceability.billing.renewal;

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
import com.traceability.billing.kashier.KashierException;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

/**
 * Kashier S5.1 — {@code POST /api/v1/ops/billing/attempts/{id}/resolve}, the WHOLE app running as app_user (RLS on),
 * real HTTP. Kashier is the {@link BillingRenewalKashier} seam: {@code orderByReference} answers from {@link #orders}
 * (NOT_FOUND when absent); every {@code pay} is recorded so "never charged" is checked on the seam itself.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingOpsResolveHttpAppUserTest {

    static final String TOKEN = "fake-card-token-s51-1188";
    static final String AGREEMENT = "fake-agreement-s51-7731";
    static final String OPS = "ops-secret-s51-test";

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
        r.add("traced.billing.alert-emails", () -> "ops@test.local");
        r.add("traced.ops-secret", () -> OPS);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired BillingRenewalService service;
    @Autowired BillingRenewalChargeJob chargeJob;
    @Autowired BillingRenewalSettings settings;
    @Autowired JdbcTemplate appJdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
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
    BillingRenewalReconcileJob reconcileJob;

    /** Every payWithToken the engine made (ref). */
    final List<String> pays = new CopyOnWriteArrayList<>();
    /** ref → what Kashier's order lookup answers (absent = NOT_FOUND). */
    final Map<String, OrderLookup> orders = new ConcurrentHashMap<>();
    /** Every order lookup made (ref). */
    final List<String> lookups = new CopyOnWriteArrayList<>();

    record Fixture(UUID tenant, UUID sub, UUID pm, OffsetDateTime periodEnd) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        reconcileJob = new BillingRenewalReconcileJob(kashierProvider, service, settings, owner, appJdbc, txm);
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup, sessions, email);
        pays.clear();
        orders.clear();
        lookups.clear();
        pg.update("UPDATE billing_subscriptions SET state = 'free', mode = NULL WHERE state = 'active'");
        pg.update("UPDATE billing_charge_attempts SET status = 'failed', settled_at = now(), settled_by = 'ops' "
            + "WHERE status IN ('pending', 'failed_ambiguous', 'needs_review')");
        payAnswers(new PaymentResult(Outcome.AMBIGUOUS, 500, null, "server_error", null, null));
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            lookups.add(ref);
            OrderLookup l = orders.get(ref);
            return l == null ? new OrderLookup(LookupOutcome.NOT_FOUND, null) : l;
        }).when(kashier).orderByReference(anyString());
    }

    void payAnswers(PaymentResult r) {
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            pays.add(ref);
            if (r.outcome() == Outcome.SUCCEEDED) {
                KashierAmount a = inv.getArgument(1);
                orders.put(ref, captured(ref, "TX-" + ref, a.minor()));
            }
            return r;
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    // ── NOT_FOUND ───────────────────────────────────────────────────────────────

    @Test
    void n1_notFound_dryRunWritesNothing_applyFails_periodOpen_subscriptionUntouched_newAttemptAllowed() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        Map<String, Object> subBefore = sub(f.sub());
        long rowsBefore = rows();
        int paysBefore = pays.size();

        ResponseEntity<String> dry = resolve(attempt, null);   // no body = dry run
        assertThat(dry.getStatusCode().value()).isEqualTo(200);
        JsonNode d = json(dry);
        assertThat(d.path("apply").asBoolean()).isFalse();
        assertThat(d.path("statusBefore").asText()).isEqualTo("failed_ambiguous");
        assertThat(d.path("found").path("lookup").asText()).isEqualTo("NOT_FOUND");
        assertThat(d.path("wouldDo").asText()).isEqualTo("mark_failed_not_charged");
        assertThat(rows()).as("a dry run writes nothing").isEqualTo(rowsBefore);
        assertThat(status(attempt)).isEqualTo("failed_ambiguous");
        assertThat(lookups).as("a fresh lookup at call time").hasSize(1);

        ResponseEntity<String> res = resolve(attempt, "{\"apply\":true}");
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        JsonNode j = json(res);
        assertThat(j.path("action").asText()).isEqualTo("mark_failed_not_charged");
        assertThat(j.path("applied").asBoolean()).isTrue();
        assertThat(j.path("statusAfter").asText()).isEqualTo("failed");
        assertThat(lookups).as("apply looks Kashier up again").hasSize(2);

        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", attempt);
        assertThat(a.get("status")).isEqualTo("failed");
        assertThat(a.get("response_code")).isEqualTo("ops_resolved_not_charged");
        assertThat(a.get("settled_by")).isEqualTo("ops");
        assertThat(pg.queryForObject("SELECT status FROM billing_periods WHERE id = ?", String.class, a.get("period_id")))
            .isEqualTo("open");
        assertThat(sub(f.sub())).as("subscription untouched").isEqualTo(subBefore);
        Map<String, Object> ev = pg.queryForMap("SELECT type, actor_type, details FROM billing_events WHERE tenant_id = ? "
            + "ORDER BY created_at DESC LIMIT 1", f.tenant());
        assertThat(ev.get("type")).isEqualTo("renewal_ops_resolved");
        assertThat(ev.get("actor_type")).isEqualTo("ops");
        assertThat(ev.get("details").toString()).contains("ops_resolved_not_charged").contains("failed_ambiguous");
        verify(email, never()).send(anyString(), anyString(), anyString());
        assertThat(pays).as("a NOT_FOUND resolve never calls payWithToken").hasSize(paysBefore);

        // The in-flight slot is free: the next run claims the SAME period with a NEW reference.
        payAnswers(new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", null, null));
        pays.clear();
        orders.clear();
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(pays).hasSize(1);
        assertThat(pays.get(0)).isNotEqualTo(a.get("merchant_order_id"));
        List<Map<String, Object>> all = pg.queryForList("SELECT status, period_id FROM billing_charge_attempts "
            + "WHERE tenant_id = ? ORDER BY created_at", f.tenant());
        assertThat(all).extracting(m -> m.get("status")).containsExactly("failed", "succeeded");
        assertThat(all.get(1).get("period_id")).isEqualTo(all.get(0).get("period_id"));
    }

    @Test
    void n2_notFound_fromNeedsReview_resolvedAndUnblocked() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        pg.update("UPDATE billing_charge_attempts SET send_started_at = now() - interval '25 hours' WHERE id = ?", attempt);
        reconcileJob.reconcile();
        assertThat(status(attempt)).isEqualTo("needs_review");

        JsonNode j = json(resolve(attempt, "{\"apply\":true}"));
        assertThat(j.path("statusBefore").asText()).isEqualTo("needs_review");
        assertThat(j.path("statusAfter").asText()).isEqualTo("failed");
        assertThat(pg.queryForObject("SELECT response_code FROM billing_charge_attempts WHERE id = ?", String.class,
            attempt)).isEqualTo("ops_resolved_not_charged");
        assertThat(subState(f.tenant())).isEqualTo("active");

        payAnswers(new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", null, null));
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("failed", "succeeded");
    }

    // ── found at Kashier ───────────────────────────────────────────────────────

    @Test
    void c1_captured_settledThroughTheNormalSettle_periodPaid_subscriptionAdvanced() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        String ref = ref(attempt);
        orders.put(ref, captured(ref, "TX-late", 99_900L));   // Kashier did take it

        JsonNode dry = json(resolve(attempt, "{\"apply\":false}"));
        assertThat(dry.path("found").path("verdict").asText()).isEqualTo("CAPTURED");
        assertThat(dry.path("wouldDo").asText()).isEqualTo("settle_succeeded");
        assertThat(status(attempt)).isEqualTo("failed_ambiguous");

        JsonNode j = json(resolve(attempt, "{\"apply\":true}"));
        assertThat(j.path("action").asText()).isEqualTo("settle_succeeded");
        assertThat(j.path("statusAfter").asText()).isEqualTo("succeeded");
        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", attempt);
        assertThat(a.get("transaction_id")).isEqualTo("TX-late");
        assertThat(a.get("settled_by")).isEqualTo("ops");
        assertThat(pg.queryForObject("SELECT status FROM billing_periods WHERE id = ?", String.class, a.get("period_id")))
            .isEqualTo("paid");
        assertThat(pg.queryForObject("SELECT current_period_start = ? FROM billing_subscriptions WHERE id = ?",
            Boolean.class, f.periodEnd(), f.sub())).as("subscription advanced").isTrue();
        Map<String, Object> ev = pg.queryForMap("SELECT type, actor_type FROM billing_events WHERE tenant_id = ? "
            + "ORDER BY created_at DESC LIMIT 1", f.tenant());
        assertThat(ev).containsEntry("type", "renewal_succeeded").containsEntry("actor_type", "ops");
        assertThat(pays).hasSize(1);
    }

    @Test
    void c2_capturedButDiffers_onAnAttemptInReview_staysInReview_nothingWritten() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        pg.update("UPDATE billing_charge_attempts SET status = 'needs_review' WHERE id = ?", attempt);
        String ref = ref(attempt);
        orders.put(ref, captured(ref, "TX-odd", 50_000L));
        long rowsBefore = rows();

        JsonNode j = json(resolve(attempt, "{\"apply\":true}"));
        assertThat(j.path("found").path("verdict").asText()).isEqualTo("CAPTURED_MISMATCH");
        assertThat(j.path("found").path("differs").toString()).contains("amount");
        assertThat(j.path("action").asText()).isEqualTo("none_still_needs_review");
        assertThat(j.path("applied").asBoolean()).isFalse();
        assertThat(status(attempt)).isEqualTo("needs_review");
        assertThat(rows()).isEqualTo(rowsBefore);
    }

    @Test
    void f1_failedOrder_cardProblem_declined_pastDue() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        String ref = ref(attempt);
        orders.put(ref, failed(ref, "51"));

        JsonNode j = json(resolve(attempt, "{\"apply\":true}"));
        assertThat(j.path("found").path("verdict").asText()).isEqualTo("CARD_DECLINED");
        assertThat(j.path("action").asText()).isEqualTo("declined");
        assertThat(j.path("statusAfter").asText()).isEqualTo("declined");
        assertThat(subState(f.tenant())).isEqualTo("past_due");
        assertThat(pg.queryForObject("SELECT settled_by FROM billing_charge_attempts WHERE id = ?", String.class, attempt))
            .isEqualTo("ops");
    }

    @Test
    void f2_failedOrder_ourSide_failedRejected_subscriptionUntouched() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        String ref = ref(attempt);
        orders.put(ref, failed(ref, "INVALID_REQUEST"));

        JsonNode j = json(resolve(attempt, "{\"apply\":true}"));
        assertThat(j.path("action").asText()).isEqualTo("failed_rejected");
        assertThat(j.path("statusAfter").asText()).isEqualTo("failed");
        assertThat(pg.queryForObject("SELECT response_code FROM billing_charge_attempts WHERE id = ?", String.class,
            attempt)).isEqualTo("rejected:INVALID_REQUEST");
        assertThat(subState(f.tenant())).isEqualTo("active");
    }

    // ── refusals: nothing changes ──────────────────────────────────────────────

    @Test
    void a1_lookupAmbiguous_orFailed_orInProgress_refused_nothingChanged() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        String ref = ref(attempt);
        long rowsBefore = rows();

        orders.put(ref, new OrderLookup(LookupOutcome.AMBIGUOUS, null));
        ResponseEntity<String> amb = resolve(attempt, "{\"apply\":true}");
        assertThat(amb.getStatusCode().value()).isEqualTo(409);
        assertThat(json(amb).path("code").asText()).isEqualTo("LOOKUP_AMBIGUOUS");

        orders.put(ref, new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "PENDING", 99_900L,
            "EGP", 0L, 0L, List.of(new OrderTransaction("pay", "PENDING", null, "TX-p", 99_900L)))));
        ResponseEntity<String> pending = resolve(attempt, "{\"apply\":true}");
        assertThat(pending.getStatusCode().value()).isEqualTo(409);
        assertThat(json(pending).path("code").asText()).isEqualTo("ORDER_IN_PROGRESS");

        doAnswer(inv -> {
            throw new KashierException("getOrderByReference", KashierException.Kind.AMBIGUOUS, 503, null);
        }).when(kashier).orderByReference(anyString());
        ResponseEntity<String> down = resolve(attempt, "{\"apply\":true}");
        assertThat(down.getStatusCode().value()).isEqualTo(502);
        assertThat(json(down).path("code").asText()).isEqualTo("LOOKUP_FAILED");

        assertThat(status(attempt)).isEqualTo("failed_ambiguous");
        assertThat(rows()).isEqualTo(rowsBefore);
        assertThat(pg.queryForObject("SELECT reconcile_checks FROM billing_charge_attempts WHERE id = ?", Integer.class,
            attempt)).as("not even the reconcile bookkeeping").isZero();
    }

    @Test
    void g1_tooRecent_wrongStatus_neverSent_refusedBeforeAnyLookup() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());

        pg.update("UPDATE billing_charge_attempts SET send_started_at = now() - interval '29 minutes' WHERE id = ?", attempt);
        expectRefused(attempt, 409, "TOO_RECENT");

        pg.update("UPDATE billing_charge_attempts SET send_started_at = now() - interval '2 hours', status = 'pending' "
            + "WHERE id = ?", attempt);
        expectRefused(attempt, 409, "WRONG_STATUS");

        pg.update("UPDATE billing_charge_attempts SET status = 'succeeded', settled_at = now(), settled_by = 'system' "
            + "WHERE id = ?", attempt);
        expectRefused(attempt, 409, "WRONG_STATUS");

        pg.update("UPDATE billing_charge_attempts SET status = 'needs_review', settled_at = NULL, settled_by = NULL, "
            + "send_started_at = NULL WHERE id = ?", attempt);
        expectRefused(attempt, 409, "NEVER_SENT");

        assertThat(lookups).as("refused before Kashier is asked").isEmpty();
        assertThat(status(attempt)).isEqualTo("needs_review");
    }

    @Test
    void g2_auth_unknownId_firstPaymentAttempt() {
        Fixture f = ambiguousRenewal();
        UUID attempt = onlyAttempt(f.tenant());
        assertThat(send("/api/v1/ops/billing/attempts/" + attempt + "/resolve", null, "{\"apply\":true}")
            .getStatusCode().value()).isEqualTo(403);
        assertThat(send("/api/v1/ops/billing/attempts/" + attempt + "/resolve", "wrong", "{\"apply\":true}")
            .getStatusCode().value()).isEqualTo(403);
        expectRefused(UUID.randomUUID(), 404, "ATTEMPT_NOT_FOUND");
        ResponseEntity<String> bad = send("/api/v1/ops/billing/attempts/not-a-uuid/resolve", OPS, "{}");
        assertThat(bad.getStatusCode().value()).isEqualTo(400);

        UUID first = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status,
                plan_code, interval, plan_version, send_started_at)
            VALUES (?, ?, 'first', ?, 99900, 'test', 'needs_review', 'plus', 'month', 1, now() - interval '2 hours')
            """, first, f.tenant(), MerchantOrderIds.generate(f.tenant(), first));
        expectRefused(first, 404, "NOT_A_RENEWAL_ATTEMPT");
        assertThat(lookups).isEmpty();
        assertThat(status(attempt)).isEqualTo("failed_ambiguous");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    /** A due subscription charged once with a 500 (ambiguous), sent 31 minutes ago. */
    Fixture ambiguousRenewal() {
        Fixture f = dueSubscription();
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(attempts(f.tenant())).containsExactly("failed_ambiguous");
        pg.update("UPDATE billing_charge_attempts SET send_started_at = now() - interval '31 minutes' WHERE tenant_id = ?",
            f.tenant());
        lookups.clear();
        return f;
    }

    void expectRefused(UUID attempt, int http, String code) {
        ResponseEntity<String> res = resolve(attempt, "{\"apply\":true}");
        assertThat(res.getStatusCode().value()).as(code).isEqualTo(http);
        assertThat(json(res).path("code").asText()).isEqualTo(code);
    }

    Fixture dueSubscription() {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        OffsetDateTime start = end.minusMonths(1);
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "S51 " + tenant.toString().substring(0, 6));
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)", tenant,
            CustomerReferences.forTenant(tenant));
        UUID pm = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4,
                brand) VALUES (?, ?, 'test', ?, ?, '1019', 'Visa')
            """, pm, tenant, cipher.encryptCardToken(tenant, pm, "test", TOKEN),
            cipher.encryptAgreementId(tenant, pm, "test", AGREEMENT));
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', 'plus', 'month', 1, 'test', ?, ?, ?) RETURNING id
            """, UUID.class, tenant, start, end, start);
        return new Fixture(tenant, sub, pm, end);
    }

    static OrderLookup captured(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", amountMinor, "EGP",
            amountMinor, 0L, List.of(new OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    static OrderLookup failed(String ref, String code) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "FAILED", 99_900L, "EGP", 0L, 0L,
            List.of(new OrderTransaction("pay", "FAILURE", code, "TX-f", 99_900L))));
    }

    UUID onlyAttempt(UUID tenant) {
        return pg.queryForObject("SELECT id FROM billing_charge_attempts WHERE tenant_id = ?", UUID.class, tenant);
    }

    String ref(UUID attempt) {
        return pg.queryForObject("SELECT merchant_order_id FROM billing_charge_attempts WHERE id = ?", String.class, attempt);
    }

    String status(UUID attempt) {
        return pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE id = ?", String.class, attempt);
    }

    List<String> attempts(UUID tenant) {
        return pg.queryForList("SELECT status FROM billing_charge_attempts WHERE tenant_id = ? ORDER BY created_at",
            String.class, tenant);
    }

    String subState(UUID tenant) {
        return pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class, tenant);
    }

    Map<String, Object> sub(UUID sub) {
        return pg.queryForMap("SELECT state, current_period_start, current_period_end, past_due_since, plan_version "
            + "FROM billing_subscriptions WHERE id = ?", sub);
    }

    long rows() {
        return pg.queryForObject("SELECT (SELECT count(*) FROM billing_periods) + (SELECT count(*) FROM billing_charge_attempts) "
            + "+ (SELECT count(*) FROM billing_events) + (SELECT count(*) FROM billing_charge_attempts "
            + "WHERE settled_at IS NOT NULL OR last_checked_at IS NOT NULL)", Long.class);
    }

    ResponseEntity<String> resolve(UUID attempt, String body) {
        return send("/api/v1/ops/billing/attempts/" + attempt + "/resolve", OPS, body);
    }

    ResponseEntity<String> send(String path, String opsSecret, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (opsSecret != null) h.set("X-Ops-Secret", opsSecret);
        return rest.exchange("http://localhost:" + port + path, HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> res) {
        try {
            return M.readTree(res.getBody() == null ? "{}" : res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
