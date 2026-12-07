package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingCardCipher;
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
import com.traceability.billing.recovery.BillingTokenDeletion;
import com.traceability.billing.renewal.BillingRenewalChargeJob;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.billing.webhook.KashierWebhookVerifier;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.jobs.lambdas.IocJobLambda;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Change card for an ACTIVE subscriber, end to end with the WHOLE app as app_user (RLS on): POST /billing/card →
 * Kashier's hosted page for a 1.00 EGP card check (kind card_verify) → the single settle path
 * ({@link BillingActivationService}) swaps the card, keeps plan / anchor / period, issues a card_check receipt and
 * deletes the old token after commit. Refusals, the switch, other tenants, the webhook replay, and the race with a
 * renewal (the settle holds while a renewal / proration is claimed or sending; the old token is never deleted while
 * an open attempt still names it).
 *
 * <p>Revert checks (docs/PROGRESS.md, Change card): the settle's in-flight hold removed → r1 red; the token-delete
 * skip removed → r2 red; both removed → r1 red on the renewal ('declined', store past_due); the daily cap removed → c4 red; the past_due / not-active refusals removed → c1 / c2 red;
 * the switch check in the controller removed → s1 red; the receipt kind mapping (card_verify → card_check) removed →
 * a1 red; the expiry job's {@code can_change_card} line removed → x1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingCardUpdateHttpAppUserTest {

    static final String TOKEN = "fake-card-token-cu-5521";
    static final String AGREEMENT = "fake-agreement-cu-7710";
    static final String NEW_TOKEN = "fake-new-card-token-cu-3301";
    static final String NEW_AGREEMENT = "fake-new-agreement-cu-8802";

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
        r.add("traced.billing.card-update.enabled", () -> "true");
        r.add("traced.billing.notices.enabled", () -> "true");
        r.add("traced.billing.alert-emails", () -> "ops@test.local");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired BillingActivationService activation;
    @Autowired BillingCardUpdateSettings settings;
    @Autowired BillingRenewalChargeJob chargeJob;
    @Autowired BillingTokenDeletion tokenDeletion;
    @Autowired PlatformTransactionManager txm;
    @Autowired com.traceability.billing.kashier.KashierProvider kashierProvider;
    @Autowired com.traceability.billing.BillingRollout rollout;
    @Autowired com.traceability.billing.recovery.BillingRecoverySettings recoverySettings;
    @Autowired com.traceability.billing.recovery.BillingNotices notices;
    @Autowired JdbcTemplate appJdbc;
    /** Built by hand (the JobRunr server is off in tests, so the bean isn't created) — wired through its own setter. */
    com.traceability.billing.recovery.BillingCardExpiryJob cardExpiryJob;
    @Autowired KashierWebhookVerifier verifier;
    @Autowired BillingCardCipher cipher;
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

    record Pay(String ref, long amountMinor, String token, boolean txOpen) {}

    final List<Pay> pays = new CopyOnWriteArrayList<>();
    final Map<String, Long> captured = new ConcurrentHashMap<>();
    /** Tokens deleted at the fake Kashier: paying with one is declined invalid_card, like the real one (spike E8). */
    final Set<String> deletedTokens = ConcurrentHashMap.newKeySet();

    record Fixture(UUID tenant, UUID sub, UUID pm, UUID owner, OffsetDateTime periodStart, OffsetDateTime periodEnd) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource ownerDs = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(ownerDs);
        cardExpiryJob = new com.traceability.billing.recovery.BillingCardExpiryJob(kashierProvider, rollout,
            recoverySettings, notices, ownerDs, appJdbc, txm);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(cardExpiryJob, "setCardUpdate", settings);
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup, sessions, email);
        pays.clear();
        captured.clear();
        deletedTokens.clear();
        settings.setEnabled(true);
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            KashierAmount amount = inv.getArgument(1);
            KashierClient.CardCredentials card = inv.getArgument(2);
            pays.add(new Pay(ref, amount.minor(), card.cardToken(),
                TransactionSynchronizationManager.isActualTransactionActive()));
            if (deletedTokens.contains(card.cardToken())) {
                return new PaymentResult(Outcome.DECLINED, 400, "FAILURE", "invalid_card", null, null);
            }
            captured.put(ref, amount.minor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + ref, "TX-" + ref);
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            Long amount = captured.get(ref);
            return amount == null ? new OrderLookup(LookupOutcome.NOT_FOUND, null) : capturedOrder(ref, "TX-" + ref, amount);
        }).when(kashier).orderByReference(anyString());
        when(sessions.createSession(any())).thenAnswer(inv -> {
            KashierClient.SessionRequest req = inv.getArgument(0);
            String id = "sess-" + req.merchantOrderId().substring(req.merchantOrderId().length() - 12);
            return new KashierClient.Session(id, URI.create("https://payments.kashier.io/session/" + id));
        });
        when(sessions.orderByReference(anyString())).thenReturn(new OrderLookup(LookupOutcome.NOT_FOUND, null));
        doAnswer(inv -> {
            deletedTokens.add(inv.getArgument(0));
            return new KashierClient.DeleteResult(KashierClient.DeleteOutcome.DELETED, 200, null);
        }).when(sessions).deleteToken(anyString(), anyString());
    }

    @AfterEach
    void restore() {
        settings.setEnabled(true);
    }

    // ── the happy path ──────────────────────────────────────────────────────────

    @Test
    void a1_changeCard_swapsTheCard_planAnchorPeriodUnchanged_receiptCardCheck_oldTokenDeletedAfterCommit() {
        Fixture f = activeSubscription();
        Map<String, Object> before = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE id = ?", f.sub());

        JsonNode overview = json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null));
        assertThat(overview.path("card").path("last4").asText()).isEqualTo("1019");
        assertThat(overview.path("card").path("brand").asText()).isEqualTo("Visa");
        assertThat(overview.path("card").path("expiringSoon").asBoolean()).isFalse();
        assertThat(overview.path("cardUpdate").path("available").asBoolean()).isTrue();
        assertThat(overview.path("cardUpdate").path("processing").asBoolean()).isFalse();
        assertThat(overview.path("cardUpdate").path("amountMinor").asLong()).isEqualTo(100);
        assertThat(overview.toString()).doesNotContain(TOKEN).doesNotContain(AGREEMENT);

        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card", owner(f), null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(res.getHeaders().getCacheControl()).contains("no-store");
        UUID attemptId = UUID.fromString(json(res).path("attemptId").asText());
        assertThat(json(res).path("redirectUrl").asText()).startsWith("https://payments.kashier.io/");

        ArgumentCaptor<KashierClient.SessionRequest> req = ArgumentCaptor.forClass(KashierClient.SessionRequest.class);
        verify(sessions).createSession(req.capture());
        assertThat(req.getValue().amount().minor()).isEqualTo(100);
        assertThat(req.getValue().customerEmail()).isNull();
        assertThat(req.getValue().customerReference()).isEqualTo(CustomerReferences.forTenant(f.tenant()));
        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", attemptId);
        assertThat(a.get("kind")).isEqualTo("card_verify");
        assertThat(a.get("status")).isEqualTo("pending");
        assertThat(((Number) a.get("amount_minor")).longValue()).isEqualTo(100);
        assertThat(a.get("period_id")).isNull();
        assertThat(a.get("plan_code")).isNull();
        assertThat(a.get("kashier_session_id")).isNotNull();
        assertThat(a.get("created_by")).isEqualTo(f.owner());
        String ref = (String) a.get("merchant_order_id");

        // A second click while the page is open reuses it.
        ResponseEntity<String> again = send(HttpMethod.POST, "/api/v1/billing/card", owner(f), null);
        assertThat(json(again).path("attemptId").asText()).isEqualTo(attemptId.toString());
        assertThat(json(again).path("reused").asBoolean()).isTrue();
        verify(sessions, times(1)).createSession(any());

        JsonNode current = json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(f), null));
        assertThat(current.path("kind").asText()).isEqualTo("card_update");
        assertThat(current.path("status").asText()).isEqualTo("confirming");

        stubPaid((String) a.get("kashier_session_id"), ref, 100L);
        assertThat(activation.settle(f.tenant(), attemptId, "test")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);

        Map<String, Object> after = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE id = ?", f.sub());
        for (String col : List.of("state", "plan_code", "interval", "plan_version", "mode", "anchor_at",
                "current_period_start", "current_period_end", "past_due_since", "cancel_at_period_end")) {
            assertThat(after.get(col)).as(col).isEqualTo(before.get(col));
        }
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_periods WHERE tenant_id = ?", Integer.class, f.tenant()))
            .isZero();
        Map<String, Object> old = pg.queryForMap("SELECT status, deleted_at, kashier_delete_requested_at "
            + "FROM billing_payment_methods WHERE id = ?", f.pm());
        assertThat(old.get("status")).isEqualTo("deleted");
        assertThat(old.get("kashier_delete_requested_at")).isNotNull();
        Map<String, Object> pm = pg.queryForMap("SELECT * FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
            f.tenant());
        assertThat(pm.get("last4")).isEqualTo("4444");
        assertThat(pm.get("brand")).isEqualTo("Mastercard");
        assertThat(cipher.decryptCardToken(f.tenant(), (UUID) pm.get("id"), "test", (String) pm.get("card_token_encrypted")))
            .isEqualTo(NEW_TOKEN);
        Map<String, Object> done = pg.queryForMap("SELECT status, payment_method_id FROM billing_charge_attempts WHERE id = ?",
            attemptId);
        assertThat(done.get("status")).isEqualTo("succeeded");
        assertThat(done.get("payment_method_id")).isEqualTo(pm.get("id"));

        Map<String, Object> receipt = pg.queryForMap("SELECT kind, amount_minor, card_last4 FROM billing_receipts "
            + "WHERE attempt_id = ?", attemptId);
        assertThat(receipt.get("kind")).isEqualTo("card_check");
        assertThat(((Number) receipt.get("amount_minor")).longValue()).isEqualTo(100);
        assertThat(receipt.get("card_last4")).isEqualTo("4444");

        assertThat(ledgerTypes(f.tenant())).containsSubsequence("card_update_started", "card_updated");
        JsonNode updated = ledgerDetails(f.tenant(), "card_updated");
        assertThat(updated.path("replaced_payment_method_id").asText()).isEqualTo(f.pm().toString());
        assertThat(updated.path("payment_method_id").asText()).isEqualTo(pm.get("id").toString());
        assertThat(updated.path("last4").asText()).isEqualTo("4444");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND (details::text LIKE ? "
            + "OR details::text LIKE ? OR details::text LIKE ? OR details::text LIKE ?)", Integer.class, f.tenant(),
            "%" + TOKEN + "%", "%" + NEW_TOKEN + "%", "%" + AGREEMENT + "%", "%" + NEW_AGREEMENT + "%")).isZero();

        // The old token: deleted at Kashier after commit (the job), never inside the settle.
        verify(sessions, never()).deleteToken(anyString(), anyString());
        verify(jobScheduler, times(2)).enqueue(any(IocJobLambda.class));   // the receipt email + the token delete
        assertThat(tokenDeletion.delete(f.tenant(), f.pm())).isEqualTo(BillingTokenDeletion.Outcome.DELETED);
        verify(sessions).deleteToken(TOKEN, CustomerReferences.forTenant(f.tenant()));

        // The owner's screens: the new card, "Card updated", a "card check" payment.
        JsonNode cur = json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(f), null));
        assertThat(cur.path("status").asText()).isEqualTo("active");
        assertThat(cur.path("card").path("last4").asText()).isEqualTo("4444");
        assertThat(cur.toString()).doesNotContain(ref);
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null)).path("card").path("last4").asText())
            .isEqualTo("4444");
        JsonNode payments = json(send(HttpMethod.GET, "/api/v1/billing/payments", owner(f), null)).path("payments");
        assertThat(payments).hasSize(1);
        assertThat(payments.get(0).path("kind").asText()).isEqualTo("card_verify");
        assertThat(payments.get(0).path("status").asText()).isEqualTo("paid");
        assertThat(payments.get(0).path("amountMinor").asLong()).isEqualTo(100);

        // Renewals now use the new card; the anchor stays.
        pg.update("UPDATE billing_subscriptions SET current_period_start = now() - interval '1 month' - interval '2 hours', "
            + "current_period_end = now() - interval '2 hours' WHERE id = ?", f.sub());
        chargeJob.charge(f.tenant(), f.sub());
        assertThat(pays).hasSize(1);
        assertThat(pays.get(0).token()).isEqualTo(NEW_TOKEN);
        assertThat(subState(f.tenant())).isEqualTo("active");
    }

    @Test
    void a2_webhookReplay_oneJobPerEvent_settleTwiceChangesNothing() throws Exception {
        Fixture f = activeSubscription();
        Started s = start(f);
        UUID eventId = storeWebhook(f.tenant(), s.ref(), "SUCCESS", 100L);
        when(webhookLookup.byReference(s.ref())).thenReturn(capturedOrder(s.ref(), eventTx(eventId), 100L));
        assertThat(verifier.verify(eventId, f.tenant())).isEqualTo(KashierWebhookVerifier.Result.CONFIRMED);
        ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, times(1)).enqueue(job.capture());
        BillingActivationJob target = mock(BillingActivationJob.class);
        job.getValue().accept(target);
        verify(target).settle(f.tenant(), s.id(), "webhook");
        assertThat(attemptStatus(s.id())).as("the webhook alone changes nothing").isEqualTo("pending");

        // The same event read back again: nothing new enqueued.
        verifier.verify(eventId, f.tenant());
        verify(jobScheduler, times(1)).enqueue(any(IocJobLambda.class));

        stubPaid(s.sessionId(), s.ref(), 100L);
        assertThat(activation.settle(f.tenant(), s.id(), "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        long rows = billingRows(f.tenant());
        assertThat(activation.settle(f.tenant(), s.id(), "webhook")).isEqualTo(BillingActivationService.Outcome.NOTHING);
        assertThat(activation.settle(f.tenant(), s.id(), "sweep")).isEqualTo(BillingActivationService.Outcome.NOTHING);
        assertThat(billingRows(f.tenant())).isEqualTo(rows);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_receipts WHERE attempt_id = ?", Integer.class, s.id()))
            .isEqualTo(1);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
            Integer.class, f.tenant())).isEqualTo(1);
    }

    @Test
    void a3_kashierSaysNotPaid_nothingChanges_failureLedgered_oldCardKept() {
        Fixture f = activeSubscription();
        Started s = start(f);
        when(sessions.sessionPayment(s.sessionId())).thenReturn(new KashierClient.SessionPayment("FAILED", 100L, s.ref(),
            "kord-x", null, null, null, null, null, null));
        BillingActivationService.Outcome o = activation.settle(f.tenant(), s.id(), "test");
        assertThat(o).isIn(BillingActivationService.Outcome.DECLINED, BillingActivationService.Outcome.EXPIRED);
        assertThat(pg.queryForObject("SELECT status FROM billing_payment_methods WHERE id = ?", String.class, f.pm()))
            .isEqualTo("active");
        assertThat(ledgerTypes(f.tenant())).contains("card_update_failed");
        JsonNode cur = json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(f), null));
        assertThat(cur.path("kind").asText()).isEqualTo("card_update");
        assertThat(cur.has("card")).isFalse();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_receipts WHERE attempt_id = ?", Integer.class, s.id()))
            .isZero();
    }

    @Test
    void a4_amountDiffers_needsReview_neverSaved() {
        Fixture f = activeSubscription();
        Started s = start(f);
        stubPaid(s.sessionId(), s.ref(), 99_900L);
        assertThat(activation.settle(f.tenant(), s.id(), "test")).isEqualTo(BillingActivationService.Outcome.NEEDS_REVIEW);
        assertThat(pg.queryForObject("SELECT status FROM billing_payment_methods WHERE id = ?", String.class, f.pm()))
            .isEqualTo("active");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ?", Integer.class,
            f.tenant())).isEqualTo(1);
    }

    // ── refusals ───────────────────────────────────────────────────────────────

    @Test
    void c1_pastDue_refusedToTheRecoveryPath() {
        Fixture f = activeSubscription();
        pg.update("UPDATE billing_subscriptions SET state = 'past_due', past_due_since = now() WHERE id = ?", f.sub());
        assertRefused(f, owner(f), HttpStatus.CONFLICT, "CARD_UPDATE_PAST_DUE");
        JsonNode overview = json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null));
        assertThat(overview.path("card").path("last4").asText()).isEqualTo("1019");   // read-only
        assertThat(overview.path("cardUpdate").path("available").asBoolean()).isFalse();
    }

    @Test
    void c2_trialOrFree_noCardFlow() {
        Fixture f = activeSubscription();
        pg.update("UPDATE billing_payment_methods SET status = 'deleted', deleted_at = now() WHERE id = ?", f.pm());
        pg.update("UPDATE billing_subscriptions SET state = 'free', mode = NULL WHERE id = ?", f.sub());
        assertRefused(f, owner(f), HttpStatus.CONFLICT, "CARD_UPDATE_NOT_ACTIVE");
        JsonNode overview = json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null));
        assertThat(overview.has("card")).isFalse();
        assertThat(overview.path("cardUpdate").path("available").asBoolean()).isFalse();
    }

    @Test
    void c3_anyPaymentInFlight_refused_andWrongMode_refused() {
        Fixture f = activeSubscription();
        UUID period = openPeriod(f);
        for (String kind : List.of("renewal", "proration", "first", "recovery")) {
            UUID id = inFlight(f, kind, "failed_ambiguous", period, null);
            assertRefused(f, owner(f), HttpStatus.CONFLICT, "PAYMENT_IN_PROGRESS");
            assertThat(json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null)).path("cardUpdate").path("processing")
                .asBoolean()).as(kind).isTrue();
            pg.update("UPDATE billing_charge_attempts SET status = 'failed', settled_at = now(), settled_by = 'ops' "
                + "WHERE id = ?", id);
        }
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null)).path("cardUpdate").path("processing")
            .asBoolean()).isFalse();

        Fixture live = activeSubscription();
        pg.update("UPDATE billing_subscriptions SET mode = 'live' WHERE id = ?", live.sub());
        assertRefused(live, owner(live), HttpStatus.CONFLICT, "CARD_UPDATE_UNAVAILABLE");
        verify(sessions, never()).createSession(any());
    }

    @Test
    void c4_threeStartsPerCairoDay_fourthRefused() {
        Fixture f = activeSubscription();
        org.mockito.Mockito.doThrow(new KashierException("createSession", KashierException.Kind.REJECTED, 400,
            "invalid_request")).when(sessions).createSession(any());
        for (int i = 0; i < 3; i++) {
            ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card", owner(f), null);
            assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.BAD_GATEWAY);
            assertThat(json(res).path("code").asText()).isEqualTo("PAYMENT_PAGE_UNAVAILABLE");
        }
        assertRefused(f, owner(f), HttpStatus.TOO_MANY_REQUESTS, "CARD_UPDATE_LIMIT");
        verify(sessions, times(3)).createSession(any());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ? AND status = 'failed'",
            Integer.class, f.tenant())).isEqualTo(3);
        assertThat(ledgerTypes(f.tenant()).stream().filter("card_update_failed"::equals).count()).isEqualTo(3);
    }

    @Test
    void c5_nonOwner_403() {
        Fixture f = activeSubscription();
        for (String role : List.of("manager", "worker")) {
            UUID u = UUID.randomUUID();
            pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, pin_code, role, active) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::user_role, true)", u, f.tenant(), role, role + "-" + u + "@test.local",
                "worker".equals(role) ? null : "h", "worker".equals(role) ? "1234" : null, role);
            ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card",
                jwt.issueAccessToken(u, f.tenant(), role), null);
            assertThat(res.getStatusCode()).as(role).isIn(HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND);
        }
        verify(sessions, never()).createSession(any());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
            f.tenant())).isZero();
    }

    @Test
    void o1_otherTenant_seesNothing_andBillingOffTenant_404() {
        Fixture a = activeSubscription();
        Started s = start(a);
        Fixture b = activeSubscription();
        JsonNode cur = json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(b), null));
        assertThat(cur.path("status").asText()).isEqualTo("none");
        assertThat(cur.toString()).doesNotContain(s.id().toString());
        stubPaid(s.sessionId(), s.ref(), 100L);
        // B's settle of A's attempt finds nothing (RLS + the tenant check).
        assertThat(activation.settle(b.tenant(), s.id(), "test")).isEqualTo(BillingActivationService.Outcome.NOTHING);
        assertThat(attemptStatus(s.id())).isEqualTo("pending");

        // The demo tenant: billing is never on → 404 before the body.
        Fixture demo = activeSubscription();
        pg.update("UPDATE tenants SET is_demo = true WHERE id = ?", demo.tenant());
        try {
            ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card", owner(demo), "{not json");
            assertThat(res.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            pg.update("UPDATE tenants SET is_demo = false WHERE id = ?", demo.tenant());
        }
    }

    @Test
    void s1_switchOff_404_cardShownButNoCardUpdate() {
        // Billing restyle review (approved 2026-12-07): the saved card is shown whatever the switch says; only the
        // Change card action (cardUpdate) is behind it.
        Fixture f = activeSubscription();
        settings.setEnabled(false);
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card", owner(f), null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        JsonNode overview = json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null));
        assertThat(overview.path("card").path("last4").asText()).isNotBlank();
        assertThat(overview.path("card").has("brand")).isTrue();
        assertThat(overview.has("cardUpdate")).isFalse();
        pg.update("UPDATE billing_subscriptions SET state = 'past_due', past_due_since = now()"
            + " WHERE tenant_id = ?", f.tenant());
        try {
            JsonNode pastDue = json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null));
            assertThat(pastDue.path("card").path("last4").asText()).isNotBlank();
            assertThat(pastDue.has("cardUpdate")).isFalse();
        } finally {
            pg.update("UPDATE billing_subscriptions SET state = 'active', past_due_since = NULL"
                + " WHERE tenant_id = ?", f.tenant());
        }
        verify(sessions, never()).createSession(any());
    }

    @Test
    void e1_cardExpiringBeforeTheNextRenewal_expiringSoon() {
        Fixture f = activeSubscription();
        java.time.YearMonth ym = java.time.YearMonth.from(f.periodEnd().atZoneSameInstant(java.time.ZoneId.of("Africa/Cairo")))
            .minusMonths(1);
        pg.update("UPDATE billing_payment_methods SET exp_month = ?, exp_year = ? WHERE id = ?", ym.getMonthValue(),
            ym.getYear(), f.pm());
        JsonNode card = json(send(HttpMethod.GET, "/api/v1/billing", owner(f), null)).path("card");
        assertThat(card.path("expiringSoon").asBoolean()).isTrue();
        assertThat(card.path("expMonth").asInt()).isEqualTo(ym.getMonthValue());
        assertThat(card.path("expYear").asInt()).isEqualTo(ym.getYear());
    }

    /**
     * The card-expiry job (scanTenant, as the 09:30 run and the X3 test tool call it): with Change card ON the
     * card_expiring notice carries {@code can_change_card} → the email's "Change your card" → #payment-method; OFF →
     * neither (the old wording).
     */
    @Test
    void x1_cardExpiryNotice_changeCardCta_onlyWhileTheSwitchIsOn() {
        String url = "https://app.example.test/settings?tab=billing";
        for (boolean on : new boolean[]{true, false}) {
            settings.setEnabled(on);
            OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusDays(25);
            Fixture f = subscription(start, start.plusMonths(1));
            java.time.YearMonth ym = java.time.YearMonth.from(
                f.periodEnd().atZoneSameInstant(java.time.ZoneId.of("Africa/Cairo"))).minusMonths(1);
            pg.update("UPDATE billing_payment_methods SET exp_month = ?, exp_year = ? WHERE id = ?", ym.getMonthValue(),
                ym.getYear(), f.pm());

            Boolean queued = com.traceability.tenancy.TenantContext.runAs(f.tenant(),
                () -> new TransactionTemplate(txm).execute(st -> cardExpiryJob.scanTenant(f.tenant(), Instant.now())));
            assertThat(queued).as("queued, switch " + on).isTrue();
            Map<String, Object> n = pg.queryForMap("SELECT kind, payload::text AS payload FROM billing_notices "
                + "WHERE tenant_id = ?", f.tenant());
            assertThat(n.get("kind")).isEqualTo("card_expiring");
            JsonNode payload = readJson((String) n.get("payload"));
            assertThat(payload.path("can_change_card").asBoolean(false)).as("can_change_card, switch " + on).isEqualTo(on);

            String html = com.traceability.billing.recovery.BillingNoticeEmail.render("card_expiring", payload, true,
                Instant.now(), url).html();
            if (on) {
                assertThat(html).contains("Change your card").contains(url + "#payment-method");
            } else {
                assertThat(html).doesNotContain("Change your card").doesNotContain("#payment-method");
            }
        }
    }

    static JsonNode readJson(String s) {
        try {
            return M.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ── the race with a renewal ────────────────────────────────────────────────

    /**
     * A renewal is claimed and sending on the OLD card when the card change settles: the settle holds (no swap, no
     * token delete), the renewal charges the old card, then the next settle swaps the card. Without the hold the old
     * token would be deleted at Kashier mid-flight and the renewal declined invalid_card → past_due.
     */
    @Test
    void r1_renewalInFlight_cardSettleHolds_renewalPaysOnTheOldCard_thenTheCardIsSwapped() {
        Fixture f = dueSubscription();
        Started s = start(f);
        stubPaid(s.sessionId(), s.ref(), 100L);

        AtomicReference<BillingActivationService.Outcome> during = new AtomicReference<>();
        AtomicReference<BillingTokenDeletion.Outcome> deleteDuring = new AtomicReference<>();
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            KashierAmount amount = inv.getArgument(1);
            KashierClient.CardCredentials card = inv.getArgument(2);
            // The renewal is claimed ('pending', send_started_at stamped) and its token already read: the card change
            // settles now (the webhook / the sweep), then anything it queued for the old token runs.
            during.set(activation.settle(f.tenant(), s.id(), "webhook"));
            deleteDuring.set(tokenDeletion.delete(f.tenant(), f.pm()));
            pays.add(new Pay(ref, amount.minor(), card.cardToken(), TransactionSynchronizationManager.isActualTransactionActive()));
            if (deletedTokens.contains(card.cardToken())) {
                return new PaymentResult(Outcome.DECLINED, 400, "FAILURE", "invalid_card", null, null);
            }
            captured.put(ref, amount.minor());
            return new PaymentResult(Outcome.SUCCEEDED, 200, "CAPTURED", "00", "kord-" + ref, "TX-" + ref);
        }).when(kashier).pay(anyString(), any(), any(), anyString());

        chargeJob.charge(f.tenant(), f.sub());

        // The business outcome first: the renewal paid on the old card, the store stays active (with neither guard the
        // old token is gone at Kashier mid-flight → invalid_card → past_due).
        assertThat(pays).hasSize(1);
        assertThat(pays.get(0).token()).isEqualTo(TOKEN);
        assertThat(pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE tenant_id = ? AND kind = 'renewal'",
            String.class, f.tenant())).isEqualTo("succeeded");
        assertThat(subState(f.tenant())).isEqualTo("active");
        assertThat(during.get()).as("the card settle holds while a renewal is sending").isEqualTo(
            BillingActivationService.Outcome.HELD);
        assertThat(deleteDuring.get()).isNotEqualTo(BillingTokenDeletion.Outcome.DELETED);
        assertThat(attemptStatus(s.id())).isEqualTo("pending");
        verify(sessions, never()).deleteToken(anyString(), anyString());

        // The renewal is settled: the card check goes through now.
        assertThat(activation.settle(f.tenant(), s.id(), "sweep")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        assertThat(pg.queryForObject("SELECT last4 FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
            String.class, f.tenant())).isEqualTo("4444");
        assertThat(tokenDeletion.delete(f.tenant(), f.pm())).isEqualTo(BillingTokenDeletion.Outcome.DELETED);
    }

    /**
     * The old card is replaced while an open attempt (here a renewal in review) still names it: its token is NOT
     * deleted at Kashier until that attempt settles — the same rule covers recovery's replaced card.
     */
    @Test
    void r2_oldTokenKept_whileAnOpenAttemptNamesTheCard() {
        Fixture f = activeSubscription();
        Started s = start(f);
        UUID renewal = inFlight(f, "renewal", "needs_review", openPeriod(f), f.pm());
        stubPaid(s.sessionId(), s.ref(), 100L);
        assertThat(activation.settle(f.tenant(), s.id(), "test")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        assertThat(pg.queryForObject("SELECT status FROM billing_payment_methods WHERE id = ?", String.class, f.pm()))
            .isEqualTo("deleted");

        assertThat(tokenDeletion.delete(f.tenant(), f.pm())).isEqualTo(BillingTokenDeletion.Outcome.HELD);
        verify(sessions, never()).deleteToken(anyString(), anyString());
        assertThat(pg.queryForObject("SELECT kashier_delete_attempts FROM billing_payment_methods WHERE id = ?",
            Integer.class, f.pm())).isZero();

        pg.update("UPDATE billing_charge_attempts SET status = 'failed', settled_at = now(), settled_by = 'ops' WHERE id = ?",
            renewal);
        assertThat(tokenDeletion.delete(f.tenant(), f.pm())).isEqualTo(BillingTokenDeletion.Outcome.DELETED);
        verify(sessions).deleteToken(TOKEN, CustomerReferences.forTenant(f.tenant()));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    record Started(UUID id, String ref, String sessionId) {}

    Started start(Fixture f) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card", owner(f), null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        UUID id = UUID.fromString(json(res).path("attemptId").asText());
        Map<String, Object> a = pg.queryForMap("SELECT merchant_order_id, kashier_session_id FROM billing_charge_attempts "
            + "WHERE id = ?", id);
        return new Started(id, (String) a.get("merchant_order_id"), (String) a.get("kashier_session_id"));
    }

    void stubPaid(String sessionId, String ref, long amountMinor) {
        when(sessions.sessionPayment(sessionId)).thenReturn(new KashierClient.SessionPayment("PAID", amountMinor, ref,
            "kord-cu", "TX-cu-" + ref.substring(ref.length() - 8), "Mastercard", "4444",
            new KashierClient.CardCredentials(NEW_TOKEN, NEW_AGREEMENT), 9, 2031));
    }

    void assertRefused(Fixture f, String bearer, HttpStatus status, String code) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card", bearer, null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(status);
        assertThat(json(res).path("code").asText()).isEqualTo(code);
        assertThat(json(res).path("message_ar").asText()).isNotBlank();
    }

    UUID openPeriod(Fixture f) {
        return pg.queryForObject("""
            INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, plan_code, interval,
                plan_version, amount_minor) VALUES (?, ?, ?, ?, 'plus', 'month', 1, 99900) RETURNING id
            """, UUID.class, f.tenant(), f.sub(), f.periodEnd(), f.periodEnd().plusMonths(1));
    }

    /** An open attempt of {@code kind} with the shape its CHECKs ask for. */
    UUID inFlight(Fixture f, String kind, String status, UUID period, UUID pm) {
        boolean periodic = kind.equals("renewal") || kind.equals("recovery");
        boolean planned = !kind.equals("renewal");
        boolean proration = kind.equals("proration");
        return pg.queryForObject("""
            INSERT INTO billing_charge_attempts (tenant_id, kind, merchant_order_id, amount_minor, currency, mode, status,
                send_started_at, period_id, payment_method_id, plan_code, interval, plan_version, subscription_id,
                from_plan_code, from_interval, from_plan_version, from_period_end, covers_from, covers_to, days_left,
                days_total)
            VALUES (?, ?, ?, 99900, 'EGP', 'test', ?, now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
            """, UUID.class, f.tenant(), kind, "x-" + UUID.randomUUID(), status, periodic ? period : null, pm,
            planned ? (proration ? "pro" : "plus") : null, planned ? "month" : null, planned ? 1 : null,
            proration ? f.sub() : null, proration ? "plus" : null, proration ? "month" : null, proration ? 1 : null,
            proration ? f.periodEnd() : null, proration ? OffsetDateTime.now(ZoneOffset.UTC) : null,
            proration ? f.periodEnd() : null, proration ? 20 : null, proration ? 30 : null);
    }

    Fixture activeSubscription() {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusDays(10);
        return subscription(start, start.plusMonths(1));
    }

    Fixture dueSubscription() {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        return subscription(end.minusMonths(1), end);
    }

    Fixture subscription(OffsetDateTime start, OffsetDateTime end) {
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "CU " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)", tenant,
            CustomerReferences.forTenant(tenant));
        UUID pm = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4,
                brand, kashier_session_id, exp_month, exp_year) VALUES (?, ?, 'test', ?, ?, '1019', 'Visa', ?, 12, 2030)
            """, pm, tenant, cipher.encryptCardToken(tenant, pm, "test", TOKEN),
            cipher.encryptAgreementId(tenant, pm, "test", AGREEMENT), "sess" + pm.toString().replace("-", "").substring(0, 20));
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', 'plus', 'month', 1, 'test', ?, ?, ?) RETURNING id
            """, UUID.class, tenant, start, end, start);
        return new Fixture(tenant, sub, pm, owner, start, end);
    }

    String owner(Fixture f) {
        return jwt.issueAccessToken(f.owner(), f.tenant(), "owner");
    }

    static OrderLookup capturedOrder(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kord-" + ref, "CAPTURED", amountMinor, "EGP",
            amountMinor, 0L, List.of(new OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    UUID storeWebhook(UUID tenant, String ref, String status, long amountMinor) {
        return pg.queryForObject("""
            INSERT INTO billing_webhook_events (tenant_id, mode, status, transaction_id, merchant_order_id,
                kashier_order_id, amount_minor, currency, response_code)
            VALUES (?, 'test', ?, ?, ?, ?, ?, 'EGP', '00') RETURNING id
            """, UUID.class, tenant, status, "TX-" + UUID.randomUUID().toString().substring(0, 12), ref, "kord-" + ref,
            amountMinor);
    }

    String eventTx(UUID eventId) {
        return pg.queryForObject("SELECT transaction_id FROM billing_webhook_events WHERE id = ?", String.class, eventId);
    }

    String attemptStatus(UUID id) {
        return pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE id = ?", String.class, id);
    }

    String subState(UUID tenant) {
        return pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class, tenant);
    }

    List<String> ledgerTypes(UUID tenant) {
        return pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ? ORDER BY created_at, id", String.class,
            tenant);
    }

    JsonNode ledgerDetails(UUID tenant, String type) {
        try {
            return M.readTree(pg.queryForObject("SELECT details::text FROM billing_events WHERE tenant_id = ? AND type = ? "
                + "ORDER BY created_at DESC LIMIT 1", String.class, tenant, type));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    long billingRows(UUID tenant) {
        return pg.queryForObject("""
            SELECT (SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ?)
                 + (SELECT count(*) FROM billing_events WHERE tenant_id = ?)
                 + (SELECT count(*) FROM billing_receipts WHERE tenant_id = ?)
                 + (SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?)
            """, Long.class, tenant, tenant, tenant, tenant);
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

    @SuppressWarnings("unused")
    static Instant now() {
        return Instant.now();
    }
}
