package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingRollout;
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
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.billing.renewal.BillingRenewalChargeJob;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.renewal.BillingRenewalReconcileJob;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.billing.renewal.BillingRenewalSettings;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.billing.webhook.KashierWebhookVerifier;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.time.Instant;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kashier S6a — failed payments end to end with the WHOLE app running as app_user (RLS on): a declined renewal →
 * past_due + the owners' notice; "Pay now" on the saved card; "Use another card" (hosted session → recovery, old token
 * deleted at Kashier, never blocking); the 03:00 Cairo move to Free (dry run, off, holds); chargebacks (ops) and the
 * passive alert. Kashier is the {@link BillingRenewalKashier} / {@link BillingKashier} seams.
 *
 * Revert checks (docs/PROGRESS.md, Kashier S6a): the pay-now daily cap removed → p2 red; Pay now's charge inside the
 * claim transaction → p1 red; recoverFromPastDue not called on a pay-now success → p1 red; the downgrade's in-flight
 * hold removed → g3 red; the downgrade without the mode filter → g4 red; dry run writing → g1 red; the token delete
 * failure thrown out of the recovery → r1 red; the notice unique key dropped (ON CONFLICT removed) → n1 red; the
 * chargeback dry run writing → c1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingFailedPaymentsHttpAppUserTest {

    static final String TOKEN = "fake-card-token-s6a-5521";
    static final String AGREEMENT = "fake-agreement-s6a-7710";
    static final String NEW_TOKEN = "fake-new-card-token-s6a-3301";
    static final String NEW_AGREEMENT = "fake-new-agreement-s6a-8802";
    static final String OPS = "ops-secret-s6a-test";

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
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired BillingRenewalService renewals;
    @Autowired BillingRenewalChargeJob chargeJob;
    @Autowired BillingRenewalSettings renewalSettings;
    @Autowired BillingRecoverySettings settings;
    @Autowired BillingDowngradeService downgrades;
    @Autowired BillingNoticeSender noticeSender;
    @Autowired BillingNotices notices;
    @Autowired BillingTokenDeletion tokenDeletion;
    @Autowired BillingActivationService activation;
    @Autowired BillingRenewalAlerter alerter;
    @Autowired BillingRollout rollout;
    @Autowired KashierWebhookVerifier verifier;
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
    BillingCardExpiryJob cardExpiryJob;
    BillingRecoverySweepJob sweepJob;

    record Call(String ref, long amountMinor, String token, boolean txOpen) {}

    final List<Call> calls = new CopyOnWriteArrayList<>();
    final Map<String, Long> captured = new ConcurrentHashMap<>();

    record Fixture(UUID tenant, UUID sub, UUID pm, UUID owner, OffsetDateTime periodStart, OffsetDateTime periodEnd) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        reconcileJob = new BillingRenewalReconcileJob(kashierProvider, renewals, renewalSettings, owner, appJdbc, txm);
        cardExpiryJob = new BillingCardExpiryJob(kashierProvider, rollout, settings, notices, owner, appJdbc, txm);
        sweepJob = new BillingRecoverySweepJob(settings, alerter, owner, appJdbc, txm, jobScheduler);
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup, sessions, email);
        calls.clear();
        captured.clear();
        settings.setSwitchesForTest(true, true, false, true);
        // Leftovers of earlier tests must not be touched by this test's downgrade run.
        pg.update("UPDATE billing_subscriptions SET state = 'free', mode = NULL, past_due_since = NULL "
            + "WHERE state IN ('active', 'past_due')");
        pg.update("UPDATE billing_charge_attempts SET status = 'failed', settled_at = now(), settled_by = 'ops' "
            + "WHERE status IN ('pending', 'failed_ambiguous', 'needs_review')");
        succeedPays();
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            Long amount = captured.get(ref);
            return amount == null ? new OrderLookup(LookupOutcome.NOT_FOUND, null) : capturedOrder(ref, "TX-" + ref, amount);
        }).when(kashier).orderByReference(anyString());
    }

    @AfterEach
    void restoreSwitches() {
        settings.setSwitchesForTest(false, false, true, false);
    }

    // ── decline → past_due → the owners' notice ─────────────────────────────────

    @Test
    void n1_decline_pastDue_oneNotice_sentOnceToEveryOwner_withTheExactTime() {
        Fixture f = dueSubscription();
        UUID second = addOwner(f.tenant());
        decline(f);
        assertThat(subState(f.tenant())).isEqualTo("past_due");

        List<Map<String, Object>> n = pg.queryForList("SELECT id, kind, payload::text AS payload FROM billing_notices "
            + "WHERE tenant_id = ?", f.tenant());
        assertThat(n).hasSize(1);
        assertThat(n.get(0).get("kind")).isEqualTo("payment_failed");
        assertThat((String) n.get(0).get("payload")).doesNotContain(TOKEN).doesNotContain(AGREEMENT).contains("1019");
        UUID noticeId = (UUID) n.get(0).get("id");

        assertThat(noticeSender.send(f.tenant(), noticeId)).isEqualTo(BillingNoticeSender.Outcome.SENT);
        ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, times(2)).send(to.capture(), subject.capture(), html.capture());
        assertThat(to.getAllValues()).containsExactlyInAnyOrder(ownerEmail(f.owner()), ownerEmail(second));
        assertThat(subject.getValue()).startsWith("[TEST] ").contains("We couldn't renew your Traced subscription");
        assertThat(html.getValue()).contains("3:00 AM (Cairo time)").contains("الفجر (بتوقيت القاهرة)")
            .contains("https://app.example.test/settings?tab=billing").doesNotContain(TOKEN);

        // At most once: a second send claims nothing; a second queue of the same notice is a no-op.
        assertThat(noticeSender.send(f.tenant(), noticeId)).isEqualTo(BillingNoticeSender.Outcome.NOT_CLAIMED);
        verify(email, times(2)).send(anyString(), anyString(), anyString());
        UUID again = com.traceability.tenancy.TenantContext.runAs(f.tenant(),
            () -> new org.springframework.transaction.support.TransactionTemplate(txm).execute(s -> notices.queue(
                f.tenant(), "payment_failed", (String) pg.queryForObject(
                    "SELECT notice_key FROM billing_notices WHERE id = ?", String.class, noticeId), "test",
                M.createObjectNode())));
        assertThat(again).isNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_notices WHERE tenant_id = ?", Integer.class, f.tenant()))
            .isEqualTo(1);
    }

    @Test
    void n2_noticesOff_nothingQueued() {
        settings.setSwitchesForTest(true, true, false, false);
        Fixture f = dueSubscription();
        decline(f);
        assertThat(subState(f.tenant())).isEqualTo("past_due");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_notices WHERE tenant_id = ?", Integer.class, f.tenant()))
            .isZero();
    }

    // ── Pay now on the saved card ───────────────────────────────────────────────

    @Test
    void p1_payNow_oneChargeOutsideAnyTransaction_recovers_sameAnchor() {
        Fixture f = dueSubscription();
        decline(f);
        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", owner(f), null));
        assertThat(me.path("billingNotice").path("reason").asText()).isEqualTo("declined");
        assertThat(me.path("billingNotice").path("downgradeAt").asText()).isNotBlank();
        JsonNode overview = json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null));
        assertThat(overview.path("pastDue").path("canPay").asBoolean()).isTrue();
        assertThat(overview.path("pastDue").path("savedCardTriesLeft").asInt()).isEqualTo(3);

        succeedPays();
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/pay-now", owner(f), null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(res).path("status").asText()).isEqualTo("paid");

        assertThat(calls).hasSize(2);   // the declined renewal + ONE pay-now charge
        Call c = calls.get(1);
        assertThat(c.txOpen()).as("payWithToken with no DB transaction open").isFalse();
        assertThat(c.token()).isEqualTo(TOKEN);
        assertThat(c.amountMinor()).isEqualTo(99_900L);
        UUID attemptId = MerchantOrderIds.parse(c.ref()).orElseThrow().attemptId();
        Map<String, Object> a = pg.queryForMap("SELECT kind, status, created_by FROM billing_charge_attempts WHERE id = ?",
            attemptId);
        assertThat(a.get("kind")).isEqualTo("renewal");
        assertThat(a.get("status")).isEqualTo("succeeded");
        assertThat(a.get("created_by")).isEqualTo(f.owner());

        Map<String, Object> s = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE id = ?", f.sub());
        assertThat(s.get("state")).isEqualTo("active");
        assertThat(s.get("past_due_since")).isNull();
        assertThat(ts(s.get("anchor_at"))).isEqualTo(f.periodStart().toInstant());
        assertThat(ts(s.get("current_period_start"))).isEqualTo(f.periodEnd().toInstant());
        assertThat(ledgerTypes(f.tenant())).contains("pay_now_claimed", "renewal_succeeded", "subscription_recovered");
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(f), null)).has("billingNotice")).isFalse();
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null)).has("pastDue")).isFalse();
    }

    @Test
    void p2_payNow_threeTriesPerCairoDay_fourthRefused_pastDueSinceUnchanged() {
        Fixture f = dueSubscription();
        decline(f);
        Object since = pg.queryForObject("SELECT past_due_since FROM billing_subscriptions WHERE id = ?", Object.class, f.sub());
        answerPays(new PaymentResult(Outcome.DECLINED, 200, "FAILURE", "51", "kord-x", "TX-x"));
        for (int i = 0; i < 3; i++) {
            ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/pay-now", owner(f), null);
            assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(json(res).path("status").asText()).isEqualTo("declined");
        }
        ResponseEntity<String> fourth = send(HttpMethod.POST, "/api/v1/billing/pay-now", owner(f), null);
        assertThat(fourth.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(json(fourth).path("code").asText()).isEqualTo("PAY_NOW_LIMIT");
        assertThat(calls).hasSize(4);   // 1 renewal + 3 pay-now
        assertThat(subState(f.tenant())).isEqualTo("past_due");
        assertThat(pg.queryForObject("SELECT past_due_since FROM billing_subscriptions WHERE id = ?", Object.class, f.sub()))
            .isEqualTo(since);
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null)).path("pastDue")
            .path("savedCardTriesLeft").asInt()).isZero();
    }

    @Test
    void p3_payNowOff_404_noCall_meUnchanged() {
        Fixture f = dueSubscription();
        decline(f);
        settings.setSwitchesForTest(false, true, false, true);
        assertThat(send(HttpMethod.POST, "/api/v1/billing/pay-now", owner(f), null).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(send(HttpMethod.POST, "/api/v1/billing/pay-now/session", owner(f), null).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(calls).hasSize(1);
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(f), null)).has("billingNotice")).isFalse();
    }

    @Test
    void p4_payNow_notPastDue_409_noCall() {
        Fixture f = dueSubscription();
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/pay-now", owner(f), null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("code").asText()).isEqualTo("NOT_PAST_DUE");
        assertThat(calls).isEmpty();
    }

    // ── Use another card ────────────────────────────────────────────────────────

    @Test
    void r1_anotherCard_recovers_oldTokenDeleted_aDeleteFailureNeverBlocks() {
        Fixture f = dueSubscription();
        decline(f);
        when(sessions.createSession(any())).thenAnswer(inv -> new KashierClient.Session("sess-rec-1",
            URI.create("https://payments.kashier.io/session/sess-rec-1")));
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/pay-now/session", owner(f), null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        UUID attemptId = UUID.fromString(json(res).path("attemptId").asText());
        Map<String, Object> a = pg.queryForMap("SELECT kind, status, amount_minor, merchant_order_id FROM "
            + "billing_charge_attempts WHERE id = ?", attemptId);
        assertThat(a.get("kind")).isEqualTo("recovery");
        assertThat(((Number) a.get("amount_minor")).longValue()).isEqualTo(99_900L);
        String ref = (String) a.get("merchant_order_id");

        // The renewal reconciler never touches a recovery session.
        reconcileJob.reconcile();
        assertThat(pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE id = ?", String.class, attemptId))
            .isEqualTo("pending");

        when(sessions.sessionPayment("sess-rec-1")).thenReturn(new KashierClient.SessionPayment("PAID", 99_900L, ref,
            "kord-rec", "TX-rec", "Mastercard", "4444", new KashierClient.CardCredentials(NEW_TOKEN, NEW_AGREEMENT), 12, 2030));
        when(sessions.deleteToken(anyString(), anyString())).thenThrow(new IllegalStateException("kashier down"));

        assertThat(activation.settle(f.tenant(), attemptId, "test")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        Map<String, Object> s = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE id = ?", f.sub());
        assertThat(s.get("state")).isEqualTo("active");
        assertThat(ts(s.get("anchor_at"))).isEqualTo(f.periodStart().toInstant());
        Map<String, Object> old = pg.queryForMap("SELECT status, kashier_delete_requested_at FROM billing_payment_methods "
            + "WHERE id = ?", f.pm());
        assertThat(old.get("status")).isEqualTo("deleted");
        assertThat(old.get("kashier_delete_requested_at")).isNotNull();
        assertThat(pg.queryForObject("SELECT last4 FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
            String.class, f.tenant())).isEqualTo("4444");
        assertThat(pg.queryForObject("SELECT kind FROM billing_receipts WHERE attempt_id = ?", String.class, attemptId))
            .isEqualTo("renewal");

        // The delete fails: recorded, ops alerted, nothing else changes.
        assertThat(tokenDeletion.delete(f.tenant(), f.pm())).isEqualTo(BillingTokenDeletion.Outcome.FAILED);
        verify(sessions).deleteToken(TOKEN, CustomerReferences.forTenant(f.tenant()));
        verify(email, atLeastOnce()).send(eq("ops@test.local"), anyString(), anyString());
        assertThat(subState(f.tenant())).isEqualTo("active");
        assertThat(pg.queryForObject("SELECT kashier_delete_attempts FROM billing_payment_methods WHERE id = ?",
            Integer.class, f.pm())).isEqualTo(1);

        // Tried again later (the sweep's job) — deleted.
        reset(sessions);
        when(sessions.deleteToken(anyString(), anyString())).thenReturn(
            new KashierClient.DeleteResult(KashierClient.DeleteOutcome.DELETED, 200, null));
        assertThat(tokenDeletion.delete(f.tenant(), f.pm())).isEqualTo(BillingTokenDeletion.Outcome.DELETED);
        assertThat(pg.queryForObject("SELECT kashier_token_deleted_at FROM billing_payment_methods WHERE id = ?",
            Object.class, f.pm())).isNotNull();
        assertThat(tokenDeletion.delete(f.tenant(), f.pm())).isEqualTo(BillingTokenDeletion.Outcome.NOTHING);
        assertThat(ledgerTypes(f.tenant())).contains("recovery_checkout_started", "recovery_payment_succeeded",
            "card_saved", "subscription_recovered");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND (details::text LIKE ? "
            + "OR details::text LIKE ?)", Integer.class, f.tenant(), "%" + NEW_TOKEN + "%", "%" + TOKEN + "%")).isZero();
    }

    // ── the 03:00 move to Free ──────────────────────────────────────────────────

    @Test
    void g1_dryRun_writesNothing_thenTheRealRun_movesToFree() {
        Fixture f = dueSubscription();
        decline(f);
        Instant since = Instant.parse("2026-12-02T18:00:00Z");   // 20:00 Cairo → +6 h → 03:00 Cairo 3 Dec = 01:00Z
        pg.update("UPDATE billing_subscriptions SET past_due_since = ? WHERE id = ?", OffsetDateTime.ofInstant(since,
            ZoneOffset.UTC), f.sub());
        Instant at = Instant.parse("2026-12-03T01:00:00Z");
        settings.setSwitchesForTest(true, true, true, true);
        long before = rows(f.tenant());
        assertThat(downgrades.downgrade(f.tenant(), f.sub(), at, "test")).isEqualTo(BillingDowngradeService.Outcome.DRY_RUN);
        assertThat(rows(f.tenant())).isEqualTo(before);
        assertThat(subState(f.tenant())).isEqualTo("past_due");

        settings.setSwitchesForTest(true, false, false, true);
        downgrades.runAt(at, "test");
        assertThat(subState(f.tenant())).as("downgrade switched off").isEqualTo("past_due");

        settings.setSwitchesForTest(true, true, false, true);
        assertThat(downgrades.downgrade(f.tenant(), f.sub(), at.minusSeconds(1), "test"))
            .isEqualTo(BillingDowngradeService.Outcome.NOT_YET);
        assertThat(downgrades.downgrade(f.tenant(), f.sub(), at, "test"))
            .isEqualTo(BillingDowngradeService.Outcome.DOWNGRADED);
        Map<String, Object> s = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE id = ?", f.sub());
        assertThat(s.get("state")).isEqualTo("free");
        assertThat(s.get("plan_code")).isEqualTo("free");
        assertThat(s.get("mode")).isNull();
        assertThat(s.get("downgraded_at")).isNotNull();
        assertThat(pg.queryForList("SELECT status FROM billing_periods WHERE subscription_id = ?", String.class, f.sub()))
            .doesNotContain("open");
        assertThat(ledgerTypes(f.tenant())).contains("downgraded_to_free");
        assertThat(pg.queryForList("SELECT kind FROM billing_notices WHERE tenant_id = ?", String.class, f.tenant()))
            .containsExactlyInAnyOrder("payment_failed", "downgraded");
        // The tenant's users stay as they are.
        assertThat(pg.queryForObject("SELECT active FROM users WHERE id = ?", Boolean.class, f.owner())).isTrue();
        // Idempotent.
        assertThat(downgrades.downgrade(f.tenant(), f.sub(), at, "test")).isEqualTo(BillingDowngradeService.Outcome.NOTHING);
    }

    @Test
    void g3_attemptInFlightOrNeedsReview_held_oneLedgerRowPerReason() {
        Fixture f = dueSubscription();
        decline(f);
        pg.update("UPDATE billing_subscriptions SET past_due_since = now() - interval '2 days' WHERE id = ?", f.sub());
        UUID period = pg.queryForObject("SELECT id FROM billing_periods WHERE subscription_id = ? AND status = 'open'",
            UUID.class, f.sub());
        UUID review = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, period_id, kind, merchant_order_id, amount_minor, mode,
                status, send_started_at, payment_method_id)
            VALUES (?, ?, ?, 'renewal', ?, 99900, 'test', 'needs_review', now(), ?)
            """, review, f.tenant(), period, MerchantOrderIds.generate(f.tenant(), review), f.pm());
        Instant now = Instant.now();
        assertThat(downgrades.downgrade(f.tenant(), f.sub(), now, "test")).isEqualTo(BillingDowngradeService.Outcome.HELD);
        assertThat(downgrades.downgrade(f.tenant(), f.sub(), now, "test")).isEqualTo(BillingDowngradeService.Outcome.HELD);
        assertThat(subState(f.tenant())).isEqualTo("past_due");
        assertThat(pg.queryForList("SELECT details->>'reason' FROM billing_events WHERE tenant_id = ? "
            + "AND type = 'downgrade_held'", String.class, f.tenant())).containsExactly("needs_review");
    }

    @Test
    void g4_otherModesSubscription_neverDowngraded() {
        Fixture f = dueSubscription();
        decline(f);
        pg.update("UPDATE billing_subscriptions SET past_due_since = now() - interval '2 days', mode = 'live' WHERE id = ?",
            f.sub());
        downgrades.runAt(Instant.now(), "test");
        assertThat(subState(f.tenant())).isEqualTo("past_due");
    }

    // ── card expiring ───────────────────────────────────────────────────────────

    @Test
    void e1_cardExpiringBeforeTheNextRenewal_noticeOnce() {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).plusDays(10);
        Fixture f = subscription(end.minusMonths(1), end);
        YearMonthPair ym = expiringBefore(end);
        pg.update("UPDATE billing_payment_methods SET exp_month = ?, exp_year = ? WHERE id = ?", ym.month(), ym.year(), f.pm());
        assertThat(cardExpiryJob.scan(Instant.now())).isGreaterThanOrEqualTo(1);
        cardExpiryJob.scan(Instant.now());
        assertThat(pg.queryForList("SELECT kind FROM billing_notices WHERE tenant_id = ?", String.class, f.tenant()))
            .containsExactly("card_expiring");
    }

    // ── chargebacks ─────────────────────────────────────────────────────────────

    @Test
    void c1_chargeback_dryRunWritesNothing_applyPastDue_resolveIsSeparate() {
        Fixture f = dueSubscription();
        chargeJob.charge(f.tenant(), f.sub());   // a paid renewal
        UUID attempt = pg.queryForObject("SELECT id FROM billing_charge_attempts WHERE tenant_id = ? AND status = 'succeeded'",
            UUID.class, f.tenant());
        long before = rows(f.tenant());
        ResponseEntity<String> dry = send(HttpMethod.POST, "/api/v1/ops/billing/attempts/" + attempt + "/chargeback", null,
            "{}", OPS);
        assertThat(dry.getStatusCode()).as(dry.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(dry).path("subscriptionWillBePastDue").asBoolean()).isTrue();
        assertThat(rows(f.tenant())).isEqualTo(before);
        assertThat(subState(f.tenant())).isEqualTo("active");

        ResponseEntity<String> apply = send(HttpMethod.POST, "/api/v1/ops/billing/attempts/" + attempt + "/chargeback",
            null, "{\"apply\":true}", OPS);
        assertThat(apply.getStatusCode()).as(apply.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(subState(f.tenant())).isEqualTo("past_due");
        Map<String, Object> a = pg.queryForMap("SELECT status, charged_back_at FROM billing_charge_attempts WHERE id = ?", attempt);
        assertThat(a.get("status")).isEqualTo("succeeded");
        assertThat(a.get("charged_back_at")).isNotNull();
        assertThat(pg.queryForList("SELECT notice_key FROM billing_notices WHERE tenant_id = ?", String.class, f.tenant()))
            .containsExactly("chargeback:" + attempt);
        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", owner(f), null));
        assertThat(me.path("billingNotice").path("reason").asText()).isEqualTo("other");
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing/payments", owner(f), null)).path("payments").toString())
            .contains("charged_back");
        assertThat(send(HttpMethod.POST, "/api/v1/ops/billing/attempts/" + attempt + "/chargeback", null,
            "{\"apply\":true}", OPS).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // A chargeback never holds the downgrade (it isn't needs_review).
        pg.update("UPDATE billing_subscriptions SET past_due_since = now() - interval '2 days' WHERE id = ?", f.sub());
        assertThat(downgrades.downgrade(f.tenant(), f.sub(), Instant.now(), "test"))
            .isEqualTo(BillingDowngradeService.Outcome.DOWNGRADED);

        assertThat(send(HttpMethod.POST, "/api/v1/ops/billing/attempts/" + attempt + "/chargeback/resolve", null,
            "{\"apply\":true}", OPS).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT chargeback_resolved_at FROM billing_charge_attempts WHERE id = ?", Object.class,
            attempt)).isNotNull();
        assertThat(send(HttpMethod.POST, "/api/v1/ops/billing/attempts/" + attempt + "/chargeback", "wrong", "{}", "x")
            .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void w1_webhookWithAnUnknownOperation_alertsOps_changesNothing() {
        Fixture f = dueSubscription();
        chargeJob.charge(f.tenant(), f.sub());
        String ref = calls.get(0).ref();
        UUID event = pg.queryForObject("""
            INSERT INTO billing_webhook_events (tenant_id, mode, status, transaction_id, merchant_order_id,
                kashier_order_id, amount_minor, currency, response_code)
            VALUES (?, 'test', 'SUCCESS', 'TX-CB-1', ?, ?, 99900, 'EGP', '00') RETURNING id
            """, UUID.class, f.tenant(), ref, "kord-" + ref);
        when(webhookLookup.byReference(ref)).thenReturn(new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref,
            "kord-" + ref, "CAPTURED", 99_900L, "EGP", 99_900L, 0L, List.of(
                new OrderTransaction("pay", "SUCCESS", "00", "TX-" + ref, 99_900L),
                new OrderTransaction("chargeback", "SUCCESS", "00", "TX-CB-1", 99_900L)))));
        reset(email);
        verifier.verify(event, f.tenant());
        verify(email, atLeastOnce()).send(eq("ops@test.local"), org.mockito.ArgumentMatchers.contains("chargeback"),
            anyString());
        assertThat(subState(f.tenant())).isEqualTo("active");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    void decline(Fixture f) {
        answerPays(new PaymentResult(Outcome.DECLINED, 200, "FAILURE", "51", "kord-x", "TX-x"));
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(subState(f.tenant())).isEqualTo("past_due");
        succeedPays();
    }

    void succeedPays() {
        doAnswer(inv -> {
            Call c = record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            captured.put(c.ref(), c.amountMinor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + c.ref(), "TX-" + c.ref());
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    void answerPays(PaymentResult result) {
        doAnswer(inv -> {
            record(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            return result;
        }).when(kashier).pay(anyString(), any(), any(), anyString());
    }

    Call record(String ref, KashierAmount amount, KashierClient.CardCredentials card) {
        Call c = new Call(ref, amount.minor(), card.cardToken(), TransactionSynchronizationManager.isActualTransactionActive());
        calls.add(c);
        return c;
    }

    Fixture dueSubscription() {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        return subscription(end.minusMonths(1), end);
    }

    Fixture subscription(OffsetDateTime start, OffsetDateTime end) {
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "S6a " + tenant.toString().substring(0, 6));
        UUID owner = addOwner(tenant);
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
            VALUES (?, 'active', 'plus', 'month', 1, 'test', ?, ?, ?) RETURNING id
            """, UUID.class, tenant, start, end, start);
        return new Fixture(tenant, sub, pm, owner, start, end);
    }

    UUID addOwner(UUID tenant) {
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, ownerEmail(owner));
        return owner;
    }

    static String ownerEmail(UUID owner) {
        return "owner-" + owner + "@test.local";
    }

    record YearMonthPair(int month, int year) {}

    /** A card expiry month that ends before {@code renewal} (the month before it, in Cairo). */
    static YearMonthPair expiringBefore(OffsetDateTime renewal) {
        java.time.YearMonth ym = java.time.YearMonth.from(renewal.atZoneSameInstant(java.time.ZoneId.of("Africa/Cairo")))
            .minusMonths(1);
        return new YearMonthPair(ym.getMonthValue(), ym.getYear());
    }

    String owner(Fixture f) {
        return jwt.issueAccessToken(f.owner(), f.tenant(), "owner");
    }

    static OrderLookup capturedOrder(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", amountMinor, "EGP",
            amountMinor, 0L, List.of(new OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    List<String> ledgerTypes(UUID tenant) {
        return pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ? ORDER BY created_at", String.class, tenant);
    }

    String subState(UUID tenant) {
        return pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class, tenant);
    }

    long rows(UUID tenant) {
        return pg.queryForObject("""
            SELECT (SELECT count(*) FROM billing_periods WHERE tenant_id = ?)
                 + (SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?)
                 + (SELECT count(*) FROM billing_events WHERE tenant_id = ?)
                 + (SELECT count(*) FROM billing_notices WHERE tenant_id = ?)
                 + (SELECT count(*) FROM billing_subscriptions WHERE tenant_id = ? AND state <> 'active'
                      AND state <> 'past_due')
            """, Long.class, tenant, tenant, tenant, tenant, tenant);
    }

    static Instant ts(Object v) {
        if (v instanceof java.sql.Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        throw new IllegalArgumentException(String.valueOf(v));
    }

    ResponseEntity<String> send(HttpMethod method, String path, String bearer, String body) {
        return send(method, path, bearer, body, null);
    }

    ResponseEntity<String> send(HttpMethod method, String path, String bearer, String body, String opsSecret) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null && opsSecret == null) h.setBearerAuth(bearer);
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
