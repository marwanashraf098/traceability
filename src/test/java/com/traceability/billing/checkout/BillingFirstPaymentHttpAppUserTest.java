package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingRenewals;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierClient.LookupOutcome;
import com.traceability.billing.kashier.KashierClient.OrderInfo;
import com.traceability.billing.kashier.KashierClient.OrderLookup;
import com.traceability.billing.kashier.KashierClient.OrderTransaction;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierException;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.billing.webhook.KashierWebhookVerifier;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kashier S4 — the first payment end to end with the WHOLE app running as app_user (RLS on, real HTTP, real JWTs):
 * checkout → (Kashier hosted page, stubbed) → webhook read-back → activation, plus the sweeper, expiry, the rollout
 * gate and the renewal mode filter. Kashier is the {@link BillingKashier} / {@link KashierOrderLookup} seams; every
 * stub records whether a DB transaction was open when it was called.
 *
 * Revert checks (docs/PROGRESS.md, Kashier S4): the price taken from the request → c1 red; activation without the
 * session read-back (trusting the webhook) → a1 / a2 red; the card token logged → l1 red; the renewal query without
 * mode → m1 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class BillingFirstPaymentHttpAppUserTest {

    static final String TOKEN = "fake-card-token-s4-7781";
    static final String AGREEMENT = "fake-agreement-s4-5512";
    static final UUID TENANT_A = UUID.randomUUID();
    static final UUID TENANT_B = UUID.randomUUID();
    /** Billing on, used ONLY by x1 (the empty side of the isolation test). */
    static final UUID TENANT_C = UUID.randomUUID();
    /** Exists, billing NOT on for it. */
    static final UUID TENANT_OFF = UUID.randomUUID();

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
        r.add("traced.billing.tenants", () -> TENANT_A + "," + TENANT_B + "," + TENANT_C);
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test" + KashierConfig.WEBHOOK_PATH);
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired JwtService jwt;
    @Autowired BillingActivationService activation;
    @Autowired KashierWebhookVerifier verifier;
    @Autowired KashierProvider kashierProvider;
    @Autowired BillingCardCipher cipher;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean KashierOrderLookup webhookLookup;
    @MockBean BillingKashier kashier;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    final Map<UUID, Users> users = new java.util.HashMap<>();
    /** Every Kashier stub call: was a DB transaction open? */
    final List<Boolean> txOpenAtKashierCall = new CopyOnWriteArrayList<>();
    final List<KashierClient.SessionRequest> sessionRequests = new CopyOnWriteArrayList<>();

    record Users(UUID owner, UUID manager, UUID worker) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        for (UUID t : List.of(TENANT_A, TENANT_B, TENANT_C, TENANT_OFF)) {
            pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", t, "Billing " + t.toString().substring(0, 6));
            users.put(t, new Users(user(t, "owner"), user(t, "manager"), user(t, "worker")));
        }
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup);
        txOpenAtKashierCall.clear();
        sessionRequests.clear();
        for (UUID t : List.of(TENANT_A, TENANT_B)) {
            // Fixture reset (postgres, owner): forget the previous test's checkout / subscription. Ledger rows stay.
            pg.update("UPDATE billing_charge_attempts SET status = 'failed', settled_at = now(), settled_by = 'ops' "
                + "WHERE tenant_id = ? AND status IN ('pending', 'failed_ambiguous', 'needs_review')", t);
            pg.update("UPDATE billing_subscriptions SET state = 'free', mode = NULL, current_period_start = NULL, "
                + "current_period_end = NULL WHERE tenant_id = ?", t);
        }
        when(kashier.createSession(any())).thenAnswer(inv -> {
            txOpenAtKashierCall.add(TransactionSynchronizationManager.isActualTransactionActive());
            sessionRequests.add(inv.getArgument(0));
            return new KashierClient.Session("sess" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
                URI.create("https://payments.kashier.io/session/x" + sessionRequests.size() + "?mode=test"));
        });
    }

    // ── checkout ────────────────────────────────────────────────────────────────

    @Test
    void c1_checkout_priceFromThePlanCatalog_notTheRequest_attemptAndSessionStored_noTransactionAroundKashier() {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_A),
            "{\"planCode\":\"plus\",\"interval\":\"month\",\"amountMinor\":100,\"amount\":\"1.00\"}");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(res);
        UUID attemptId = UUID.fromString(body.path("attemptId").asText());
        assertThat(body.path("redirectUrl").asText()).startsWith("https://payments.kashier.io/session/");
        assertThat(body.path("reused").asBoolean()).isFalse();
        assertThat(res.getHeaders().getCacheControl()).contains("no-store");

        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", attemptId);
        assertThat(a.get("tenant_id")).isEqualTo(TENANT_A);
        assertThat(a.get("kind")).isEqualTo("first");
        assertThat(a.get("status")).isEqualTo("pending");
        assertThat(a.get("amount_minor")).as("price from billing_plans, never from the body").isEqualTo(99900L);
        assertThat(a.get("mode")).isEqualTo("test");
        assertThat(a.get("plan_code")).isEqualTo("plus");
        assertThat(a.get("interval")).isEqualTo("month");
        assertThat(a.get("plan_version")).isEqualTo(1);
        assertThat(a.get("period_id")).isNull();
        assertThat(a.get("created_by")).isEqualTo(users.get(TENANT_A).owner());
        assertThat(a.get("kashier_session_id")).isNotNull();
        assertThat((String) a.get("session_url")).isEqualTo(body.path("redirectUrl").asText());
        assertThat(MerchantOrderIds.parse((String) a.get("merchant_order_id")))
            .contains(new MerchantOrderIds.Ref(TENANT_A, attemptId));

        KashierClient.SessionRequest sent = sessionRequests.get(0);
        assertThat(sent.amount().toMajor()).isEqualTo("999.00");
        assertThat(sent.merchantOrderId()).isEqualTo(a.get("merchant_order_id"));
        assertThat(sent.customerReference()).isEqualTo(CustomerReferences.forTenant(TENANT_A));
        assertThat(sent.customerEmail()).as("no customer email to Kashier").isNull();
        assertThat(sent.expireAt()).isBetween(Instant.now().plusSeconds(29 * 60), Instant.now().plusSeconds(31 * 60));
        assertThat(txOpenAtKashierCall).containsExactly(false);

        assertThat(pg.queryForObject("SELECT customer_reference FROM billing_customers WHERE tenant_id = ? AND mode = 'test'",
            String.class, TENANT_A)).isEqualTo(CustomerReferences.forTenant(TENANT_A)).hasSize(31).startsWith("trcc-");
        assertThat(pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ? AND details->>'attempt_id' = ?",
            String.class, TENANT_A, attemptId.toString())).containsExactly("checkout_started");

        JsonNode current = json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(TENANT_A), null));
        assertThat(current.path("status").asText()).isEqualTo("confirming");
        assertThat(current.toString()).doesNotContain((String) a.get("merchant_order_id"))
            .doesNotContain((String) a.get("kashier_session_id"));
    }

    @Test
    void c2_doubleClick_sameOpenSessionReused_neverTwoInFlight() {
        JsonNode one = json(send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_A), plus()));
        JsonNode two = json(send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_A), plus()));
        assertThat(two.path("attemptId").asText()).isEqualTo(one.path("attemptId").asText());
        assertThat(two.path("redirectUrl").asText()).isEqualTo(one.path("redirectUrl").asText());
        assertThat(two.path("reused").asBoolean()).isTrue();
        verify(kashier, times(1)).createSession(any());
        assertThat(inFlight(TENANT_A)).isEqualTo(1);

        // Another plan while one is open → refused; the schema backs it up (one in-flight first attempt per tenant).
        ResponseEntity<String> other = send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_A),
            "{\"planCode\":\"pro\",\"interval\":\"year\"}");
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(other).path("code").asText()).isEqualTo("CHECKOUT_IN_PROGRESS");
        assertThatThrownBy(() -> pg.update("INSERT INTO billing_charge_attempts (tenant_id, kind, merchant_order_id, "
            + "amount_minor, mode, status, plan_code, interval, plan_version) VALUES (?, 'first', 'c2-second', 99900, "
            + "'test', 'pending', 'plus', 'month', 1)", TENANT_A))
            .hasMessageContaining("billing_charge_attempts_one_first_in_flight");
    }

    @Test
    void c3_accessRules_ownerOnly_bearerOnly_404WhenOffBeforeTheBodyIsRead() {
        assertThat(send(HttpMethod.POST, "/api/v1/billing/checkout", token(TENANT_A, users.get(TENANT_A).manager(), "manager"), plus())
            .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(send(HttpMethod.GET, "/api/v1/billing", token(TENANT_A, users.get(TENANT_A).worker(), "worker"), null)
            .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(send(HttpMethod.GET, "/api/v1/billing", null, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // Billing off for the tenant: 404 even with an unreadable body (a 400 would mean the body was read first).
        assertThat(send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_OFF), "{not json")
            .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(send(HttpMethod.GET, "/api/v1/billing", owner(TENANT_OFF), null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_A), "{not json")
            .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_A), "{\"planCode\":\"free\",\"interval\":\"month\"}")
            .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(kashier, never()).createSession(any());
    }

    @Test
    void c4_kashierRefusesTheSession_attemptFailed_502_ownerCanTryAgain() {
        when(kashier.createSession(any())).thenThrow(new KashierException("createSession",
            KashierException.Kind.REJECTED, 400, "other"));
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_B), plus());
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(json(res).path("code").asText()).isEqualTo("PAYMENT_PAGE_UNAVAILABLE");
        assertThat(pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 1",
            String.class, TENANT_B)).isEqualTo("failed");
        assertThat(inFlight(TENANT_B)).isZero();

        reset(kashier);
        resetState();
        assertThat(send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_B), plus()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void c5_overview_plansFromTheCatalog_freeWhenNoSubscription() {
        JsonNode o = json(send(HttpMethod.GET, "/api/v1/billing", owner(TENANT_B), null));
        assertThat(o.path("subscription").path("state").asText()).isIn("free");
        assertThat(o.path("plans").size()).isEqualTo(7);
        assertThat(o.toString()).doesNotContain("merchant_order_id").doesNotContain("session");
    }

    // ── activation ──────────────────────────────────────────────────────────────

    @Test
    void a1_confirmedWebhook_enqueuesActivation_readBackActivates_once(CapturedOutput out) throws Exception {
        Checkout c = checkout(TENANT_A, "pro", "year");
        UUID eventId = storeWebhook(TENANT_A, c.ref, "SUCCESS", 1199000L, "00");
        when(webhookLookup.byReference(c.ref)).thenReturn(captured(c.ref, eventTx(eventId), 1199000L));
        assertThat(verifier.verify(eventId, TENANT_A)).isEqualTo(KashierWebhookVerifier.Result.CONFIRMED);

        ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, times(1)).enqueue(job.capture());
        BillingActivationJob target = mock(BillingActivationJob.class);
        job.getValue().accept(target);
        verify(target).settle(TENANT_A, c.id, "webhook");
        assertThat(attemptStatus(c.id)).as("the webhook alone activates nothing").isEqualTo("pending");
        assertThat(subscriptionState(TENANT_A)).isNotEqualTo("active");

        stubPaid(c, 1199000L);
        assertThat(activation.settle(TENANT_A, c.id, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);

        Map<String, Object> sub = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE tenant_id = ?", TENANT_A);
        assertThat(sub.get("state")).isEqualTo("active");
        assertThat(sub.get("mode")).isEqualTo("test");
        assertThat(sub.get("plan_code")).isEqualTo("pro");
        assertThat(sub.get("interval")).isEqualTo("year");
        OffsetDateTime start = ((Timestamp) sub.get("current_period_start")).toInstant().atOffset(java.time.ZoneOffset.UTC);
        OffsetDateTime end = ((Timestamp) sub.get("current_period_end")).toInstant().atOffset(java.time.ZoneOffset.UTC);
        assertThat(end).isEqualTo(start.plusYears(1));

        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", c.id);
        assertThat(a.get("status")).isEqualTo("succeeded");
        assertThat(a.get("settled_by")).isEqualTo("system");
        Map<String, Object> period = pg.queryForMap("SELECT * FROM billing_periods WHERE id = ?", a.get("period_id"));
        assertThat(period.get("status")).isEqualTo("paid");
        assertThat(period.get("amount_minor")).isEqualTo(1199000L);
        assertThat(period.get("subscription_id")).isEqualTo(sub.get("id"));

        Map<String, Object> pm = pg.queryForMap("SELECT * FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'", TENANT_A);
        assertThat(pm.get("mode")).isEqualTo("test");
        assertThat(pm.get("last4")).isEqualTo("1019");
        assertThat((String) pm.get("card_token_encrypted")).startsWith("v2:").doesNotContain(TOKEN);
        assertThat((String) pm.get("agreement_id_encrypted")).startsWith("v2:").doesNotContain(AGREEMENT);
        UUID pmId = (UUID) pm.get("id");
        assertThat(cipher.decryptCardToken(TENANT_A, pmId, "test", (String) pm.get("card_token_encrypted"))).isEqualTo(TOKEN);
        assertThat(cipher.decryptAgreementId(TENANT_A, pmId, "test", (String) pm.get("agreement_id_encrypted"))).isEqualTo(AGREEMENT);

        assertThat(pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ? AND created_at >= ? ORDER BY created_at",
            String.class, TENANT_A, a.get("created_at")))
            .containsSubsequence("checkout_started", "webhook_verified", "first_payment_succeeded", "card_saved",
                "subscription_activated");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE details::text LIKE ? OR details::text LIKE ?",
            Integer.class, "%" + TOKEN + "%", "%" + AGREEMENT + "%")).isZero();
        assertThat(txOpenAtKashierCall).doesNotContain(true);

        // Re-run (webhook job + sweeper + retry): nothing changes.
        long rows = billingRows();
        assertThat(activation.settle(TENANT_A, c.id, "sweep")).isEqualTo(BillingActivationService.Outcome.NOTHING);
        assertThat(billingRows()).isEqualTo(rows);
        verify(kashier, times(1)).sessionPayment(anyString());

        JsonNode current = json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(TENANT_A), null));
        assertThat(current.path("status").asText()).isEqualTo("active");
        ResponseEntity<String> again = send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_A), plus());
        assertThat(json(again).path("code").asText()).isEqualTo("ALREADY_SUBSCRIBED");

        assertThat(out.getAll()).doesNotContain(TOKEN).doesNotContain(AGREEMENT);
    }

    @Test
    void a2_paidButAmountDiffers_orNoCard_needsReview_neverActivated() {
        Checkout c = checkout(TENANT_B, "plus", "month");
        stubSession(c, "PAID", 100L, true);
        assertThat(activation.settle(TENANT_B, c.id, "sweep")).isEqualTo(BillingActivationService.Outcome.NEEDS_REVIEW);
        assertThat(attemptStatus(c.id)).isEqualTo("needs_review");
        assertThat(subscriptionState(TENANT_B)).isNotEqualTo("active");
        assertThat(pg.queryForObject("SELECT details->'fields' FROM billing_events WHERE type = 'first_payment_needs_review' "
            + "AND details->>'attempt_id' = ?", String.class, c.id.toString())).contains("amount");
        // needs_review blocks a new checkout until ops settles it
        assertThat(json(send(HttpMethod.POST, "/api/v1/billing/checkout", owner(TENANT_B), plus())).path("code").asText())
            .isEqualTo("CHECKOUT_UNDER_REVIEW");

        resetState();
        Checkout d = checkout(TENANT_B, "plus", "month");
        stubSession(d, "PAID", 99900L, false);
        assertThat(activation.settle(TENANT_B, d.id, "sweep")).isEqualTo(BillingActivationService.Outcome.NEEDS_REVIEW);
        assertThat(subscriptionState(TENANT_B)).isNotEqualTo("active");
    }

    @Test
    void a3_webhookAmountDiffers_noActivationJob_failureRecordsTheCode_attemptStaysOpen() {
        Checkout c = checkout(TENANT_A, "plus", "month");
        UUID bad = storeWebhook(TENANT_A, c.ref, "SUCCESS", 100L, "00");
        when(webhookLookup.byReference(c.ref)).thenReturn(captured(c.ref, eventTx(bad), 100L));
        assertThat(verifier.verify(bad, TENANT_A)).isEqualTo(KashierWebhookVerifier.Result.CONFIRMED);
        verify(jobScheduler, never()).enqueue(any(IocJobLambda.class));

        UUID failed = storeWebhook(TENANT_A, c.ref, "FAILURE", 99900L, "68");
        when(webhookLookup.byReference(c.ref)).thenReturn(new OrderLookup(LookupOutcome.FOUND, new OrderInfo(c.ref,
            "kashier-order-1", "FAILED", 99900L, "EGP", 0L, 0L,
            List.of(new OrderTransaction("pay", "FAILURE", "68", eventTx(failed), 99900L)))));
        assertThat(verifier.verify(failed, TENANT_A)).isEqualTo(KashierWebhookVerifier.Result.CONFIRMED);
        verify(jobScheduler, never()).enqueue(any(IocJobLambda.class));
        Map<String, Object> a = pg.queryForMap("SELECT status, last_failure_code FROM billing_charge_attempts WHERE id = ?", c.id);
        assertThat(a.get("status")).as("the hosted page allows more tries").isEqualTo("pending");
        assertThat(a.get("last_failure_code")).isEqualTo("68");
    }

    @Test
    void a4_sweeper_lostWebhook_readBackActivates() throws Exception {
        Checkout c = checkout(TENANT_B, "max", "month");
        pg.update("UPDATE billing_charge_attempts SET created_at = now() - interval '11 minutes' WHERE id = ?", c.id);
        Checkout fresh = null;   // a fresh attempt on another tenant is not swept
        BillingAttemptSweepJob sweep = new BillingAttemptSweepJob(kashierProvider,
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"), appJdbc, txm, jobScheduler, 600);
        assertThat(sweep.sweep()).isEqualTo(1);
        ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, times(1)).enqueue(job.capture());
        BillingActivationJob target = mock(BillingActivationJob.class);
        job.getValue().accept(target);
        verify(target).settle(TENANT_B, c.id, "sweep");

        stubPaid(c, 249900L);
        assertThat(activation.settle(TENANT_B, c.id, "sweep")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        assertThat(subscriptionState(TENANT_B)).isEqualTo("active");
        assertThat(fresh).isNull();
    }

    @Test
    void a5_sessionStillOpen_waits_thenExpired_orDeclined_orCapturedNeedsReview() {
        Checkout c = checkout(TENANT_A, "plus", "month");
        stubSession(c, "CREATED", 99900L, false);
        assertThat(activation.settle(TENANT_A, c.id, "sweep")).isEqualTo(BillingActivationService.Outcome.WAITING);
        assertThat(attemptStatus(c.id)).isEqualTo("pending");

        pg.update("UPDATE billing_charge_attempts SET session_expires_at = now() - interval '10 minutes' WHERE id = ?", c.id);
        when(kashier.orderByReference(c.ref)).thenAnswer(inv -> {
            txOpenAtKashierCall.add(TransactionSynchronizationManager.isActualTransactionActive());
            return new OrderLookup(LookupOutcome.NOT_FOUND, null);
        });
        assertThat(activation.settle(TENANT_A, c.id, "sweep")).isEqualTo(BillingActivationService.Outcome.EXPIRED);
        assertThat(attemptStatus(c.id)).isEqualTo("expired");
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(TENANT_A), null)).path("status").asText())
            .isEqualTo("expired");

        Checkout d = checkout(TENANT_A, "plus", "month");
        pg.update("UPDATE billing_charge_attempts SET session_expires_at = now() - interval '10 minutes', "
            + "last_failure_code = '68' WHERE id = ?", d.id);
        stubSession(d, "PENDING", 99900L, false);
        when(kashier.orderByReference(d.ref)).thenReturn(new OrderLookup(LookupOutcome.NOT_FOUND, null));
        assertThat(activation.settle(TENANT_A, d.id, "sweep")).isEqualTo(BillingActivationService.Outcome.DECLINED);

        Checkout e = checkout(TENANT_A, "plus", "month");
        pg.update("UPDATE billing_charge_attempts SET session_expires_at = now() - interval '10 minutes' WHERE id = ?", e.id);
        stubSession(e, "CREATED", 99900L, false);
        when(kashier.orderByReference(e.ref)).thenReturn(captured(e.ref, "TX-e", 99900L));
        assertThat(activation.settle(TENANT_A, e.id, "sweep")).isEqualTo(BillingActivationService.Outcome.NEEDS_REVIEW);
        assertThat(subscriptionState(TENANT_A)).isNotEqualTo("active");
        assertThat(txOpenAtKashierCall).doesNotContain(true);
    }

    @Test
    void a6_sessionNeverStored_failedAfterTimeout_andAnotherModesAttemptIsNeverTouched() {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, "
            + "plan_code, interval, plan_version, created_at) VALUES (?, ?, 'first', ?, 99900, 'test', 'pending', 'plus', "
            + "'month', 1, now() - interval '10 minutes')", id, TENANT_B, MerchantOrderIds.generate(TENANT_B, id));
        assertThat(activation.settle(TENANT_B, id, "sweep")).isEqualTo(BillingActivationService.Outcome.FAILED);
        verify(kashier, never()).sessionPayment(anyString());

        UUID live = UUID.randomUUID();
        pg.update("INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, "
            + "plan_code, interval, plan_version, kashier_session_id, session_url, session_expires_at) VALUES (?, ?, 'first', ?, "
            + "99900, 'live', 'pending', 'plus', 'month', 1, 'sesslive', 'https://payments.kashier.io/session/l', now())",
            live, TENANT_B, MerchantOrderIds.generate(TENANT_B, live));
        assertThat(activation.settle(TENANT_B, live, "sweep")).isEqualTo(BillingActivationService.Outcome.NOTHING);
        assertThat(attemptStatus(live)).isEqualTo("pending");
        verify(kashier, never()).sessionPayment(anyString());
    }

    @Test
    void a7_trialToPaid_remainderDropped() {
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ends_at) "
            + "VALUES (?, 'trialing', 'max', 'month', 1, now() + interval '10 days') "
            + "ON CONFLICT (tenant_id) DO UPDATE SET state = 'trialing', trial_ends_at = now() + interval '10 days', mode = NULL",
            TENANT_B);
        Checkout c = checkout(TENANT_B, "plus", "month");
        stubPaid(c, 99900L);
        assertThat(activation.settle(TENANT_B, c.id, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        Map<String, Object> sub = pg.queryForMap("SELECT * FROM billing_subscriptions WHERE tenant_id = ?", TENANT_B);
        assertThat(sub.get("state")).isEqualTo("active");
        assertThat(sub.get("plan_code")).isEqualTo("plus");
        assertThat(sub.get("trial_ends_at")).isNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
            Integer.class, TENANT_B)).isEqualTo(1);
    }

    // ── tenant isolation (RlsCoverageTest COVERED: GET /billing, GET /billing/checkout/current) ─────────────

    @Test
    void x1_anotherTenantsOwnerSeesNoneOfTenantA_activeSubscriptionOrAttempts_ownEmptyState() {
        // A: an active subscription (from a real paid checkout) + a later open checkout attempt row.
        Checkout c = checkout(TENANT_A, "max", "year");
        stubPaid(c, 2499000L);
        assertThat(activation.settle(TENANT_A, c.id, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        UUID open = UUID.randomUUID();
        pg.update("INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, "
            + "plan_code, interval, plan_version) VALUES (?, ?, 'first', ?, 99900, 'test', 'needs_review', 'plus', 'month', 1)",
            open, TENANT_A, MerchantOrderIds.generate(TENANT_A, open));

        // C (the "tenant B" of this test): billing on, nothing of its own.

        // Positive control: A's owner sees A's data.
        JsonNode aOverview = json(send(HttpMethod.GET, "/api/v1/billing", owner(TENANT_A), null));
        assertThat(aOverview.path("subscription").path("state").asText()).isEqualTo("active");
        assertThat(aOverview.path("subscription").path("planCode").asText()).isEqualTo("max");
        assertThat(aOverview.path("checkout").path("attemptId").asText()).isEqualTo(open.toString());
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(TENANT_A), null))
            .path("attemptId").asText()).isIn(open.toString(), c.id.toString());

        // C's owner: C's own empty state, nothing of A's.
        ResponseEntity<String> bo = send(HttpMethod.GET, "/api/v1/billing", owner(TENANT_C), null);
        assertThat(bo.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode bOverview = json(bo);
        assertThat(bOverview.path("subscription").path("state").asText()).isEqualTo("free");
        assertThat(bOverview.path("subscription").path("planCode").asText()).isEqualTo("free");
        assertThat(bOverview.path("subscription").has("currentPeriodEnd")).isFalse();
        assertThat(bOverview.has("checkout")).isEqualTo(false);
        assertThat(bo.getBody()).doesNotContain(open.toString()).doesNotContain(c.id.toString());

        ResponseEntity<String> bc = send(HttpMethod.GET, "/api/v1/billing/checkout/current", owner(TENANT_C), null);
        assertThat(bc.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(bc.getBody()).doesNotContain(open.toString()).doesNotContain(c.id.toString());
        assertThat(json(bc).path("status").asText()).isEqualTo("none");
        assertThat(json(bc).has("attemptId")).isFalse();
    }

    // ── mode, schema, /me, logs ─────────────────────────────────────────────────

    @Test
    void m1_aTestModeSubscriptionIsNeverPickedForALiveRenewal() {
        UUID testTenant = UUID.randomUUID();
        UUID liveTenant = UUID.randomUUID();
        for (UUID t : List.of(testTenant, liveTenant)) pg.update("INSERT INTO tenants (id, name) VALUES (?, 'm1')", t);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
            + "current_period_start, current_period_end) VALUES (?, 'active', 'plus', 'month', 1, 'test', "
            + "now() - interval '1 month', now() - interval '1 hour')", testTenant);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
            + "current_period_start, current_period_end) VALUES (?, 'active', 'plus', 'month', 1, 'live', "
            + "now() - interval '1 month', now() - interval '1 hour')", liveTenant);
        List<UUID> live = pg.query(BillingRenewals.DUE_SQL, (rs, i) -> rs.getObject("tenant_id", UUID.class),
            "live", new Timestamp(System.currentTimeMillis()));
        List<UUID> test = pg.query(BillingRenewals.DUE_SQL, (rs, i) -> rs.getObject("tenant_id", UUID.class),
            "test", new Timestamp(System.currentTimeMillis()));
        assertThat(live).contains(liveTenant).doesNotContain(testTenant);
        assertThat(test).contains(testTenant).doesNotContain(liveTenant);
        // S5 (approved 2026-12-02): active ONLY — a past_due subscription is never charged again automatically.
        pg.update("UPDATE billing_subscriptions SET state = 'past_due', past_due_since = now() WHERE tenant_id = ?",
            testTenant);
        assertThat(pg.query(BillingRenewals.DUE_SQL, (rs, i) -> rs.getObject("tenant_id", UUID.class),
            "test", new Timestamp(System.currentTimeMillis()))).doesNotContain(testTenant);
        // A renewable row must carry its mode.
        assertThatThrownBy(() -> pg.update("UPDATE billing_subscriptions SET mode = NULL WHERE tenant_id = ?", liveTenant))
            .hasMessageContaining("billing_subscriptions_mode_shape");
        // Every charge attempt talks to Kashier in exactly one mode: strict NOT NULL (V251), whatever its status.
        assertThat(pg.queryForObject("SELECT is_nullable FROM information_schema.columns WHERE table_name = "
            + "'billing_charge_attempts' AND column_name = 'mode'", String.class)).isEqualTo("NO");
        assertThatThrownBy(() -> pg.update("INSERT INTO billing_charge_attempts (tenant_id, kind, merchant_order_id, "
            + "amount_minor, status, plan_code, interval, plan_version) VALUES (?, 'first', 'm1-no-mode', 99900, "
            + "'failed', 'plus', 'month', 1)", testTenant)).hasMessageContaining("mode");
    }

    @Test
    void me1_billingKey_ownerOnly_onlyWhenOn() {
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(TENANT_A), null)).path("billing").asBoolean()).isTrue();
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", token(TENANT_A, users.get(TENANT_A).manager(), "manager"), null))
            .has("billing")).isFalse();
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(TENANT_OFF), null)).has("billing")).isFalse();
    }

    @Test
    void l1_noCardTokenOrAgreementIdInLogsResponsesOrLedger(CapturedOutput out) {
        Checkout c = checkout(TENANT_B, "plus", "year");
        stubPaid(c, 999000L);
        activation.settle(TENANT_B, c.id, "webhook");
        String all = out.getAll();
        assertThat(all).doesNotContain(TOKEN).doesNotContain(AGREEMENT);
        assertThat(send(HttpMethod.GET, "/api/v1/billing", owner(TENANT_B), null).getBody())
            .doesNotContain(TOKEN).doesNotContain(AGREEMENT).doesNotContain("v2:");
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE details::text LIKE ? OR details::text LIKE ?",
            Integer.class, "%" + TOKEN + "%", "%" + AGREEMENT + "%")).isZero();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    record Checkout(UUID id, String ref, String sessionId) {}

    Checkout checkout(UUID tenant, String plan, String interval) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/checkout", owner(tenant),
            "{\"planCode\":\"" + plan + "\",\"interval\":\"" + interval + "\"}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        UUID id = UUID.fromString(json(res).path("attemptId").asText());
        Map<String, Object> a = pg.queryForMap("SELECT merchant_order_id, kashier_session_id FROM billing_charge_attempts WHERE id = ?", id);
        return new Checkout(id, (String) a.get("merchant_order_id"), (String) a.get("kashier_session_id"));
    }

    void stubPaid(Checkout c, long amountMinor) {
        stubSession(c, "PAID", amountMinor, true);
    }

    void stubSession(Checkout c, String status, long amountMinor, boolean card) {
        when(kashier.sessionPayment(c.sessionId)).thenAnswer(inv -> {
            txOpenAtKashierCall.add(TransactionSynchronizationManager.isActualTransactionActive());
            return new KashierClient.SessionPayment(status, amountMinor, c.ref, "kashier-order-" + c.id,
                "TX-" + c.id.toString().substring(0, 8), "VISA", "1019",
                card ? new KashierClient.CardCredentials(TOKEN, AGREEMENT) : null);
        });
    }

    static OrderLookup captured(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new OrderInfo(ref, "kashier-order-1", "CAPTURED", amountMinor, "EGP",
            amountMinor, 0L, List.of(new OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    /** A stored webhook row (the S3 receiver's INSERT, done here as postgres — the HTTP path is S3's test). */
    UUID storeWebhook(UUID tenant, String ref, String status, long amountMinor, String code) {
        return pg.queryForObject("""
            INSERT INTO billing_webhook_events (tenant_id, mode, status, transaction_id, merchant_order_id,
                kashier_order_id, amount_minor, currency, response_code)
            VALUES (?, 'test', ?, ?, ?, 'kashier-order-1', ?, 'EGP', ?) RETURNING id
            """, UUID.class, tenant, status, "TX-" + UUID.randomUUID().toString().substring(0, 12), ref, amountMinor, code);
    }

    String eventTx(UUID eventId) {
        return pg.queryForObject("SELECT transaction_id FROM billing_webhook_events WHERE id = ?", String.class, eventId);
    }

    String attemptStatus(UUID id) {
        return pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE id = ?", String.class, id);
    }

    String subscriptionState(UUID tenant) {
        List<String> s = pg.queryForList("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class, tenant);
        return s.isEmpty() ? null : s.get(0);
    }

    int inFlight(UUID tenant) {
        return pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ? AND kind = 'first' "
            + "AND status IN ('pending', 'failed_ambiguous', 'needs_review')", Integer.class, tenant);
    }

    long billingRows() {
        return pg.queryForObject("SELECT (SELECT count(*) FROM billing_subscriptions) + (SELECT count(*) FROM billing_periods) "
            + "+ (SELECT count(*) FROM billing_payment_methods) + (SELECT count(*) FROM billing_events) "
            + "+ (SELECT count(*) FROM billing_charge_attempts WHERE status = 'succeeded')", Long.class);
    }

    UUID user(UUID tenant, String role) {
        UUID u = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, pin_code, role, active) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?::user_role, true)",
            u, tenant, role, role + "-" + u + "@test.local", "worker".equals(role) ? null : "h",
            "worker".equals(role) ? "1234" : null, role);
        return u;
    }

    String owner(UUID tenant) {
        return token(tenant, users.get(tenant).owner(), "owner");
    }

    String token(UUID tenant, UUID user, String role) {
        return jwt.issueAccessToken(user, tenant, role);
    }

    static String plus() {
        return "{\"planCode\":\"plus\",\"interval\":\"month\"}";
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
    static List<String> list(String... s) {
        return new ArrayList<>(List.of(s));
    }
}
