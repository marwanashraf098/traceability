package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierMode;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.webhook.KashierOrderLookup;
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
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Prod 2026-12-09 23:58 Cairo: a tenant that had checked out in Kashier TEST mode clicked Subscribe after prod switched
 * to LIVE → HTTP 500 "Incorrect result size: expected 1, actual 0", a pending live attempt left with no session.
 * Cause: {@code CustomerReferences.forTenant} is the same reference in both modes and V251 made it unique across modes,
 * so the live billing_customers INSERT conflicted, {@code ON CONFLICT DO NOTHING} swallowed it, and the read that
 * followed found nothing. Fixed by V288 (unique per mode) + the inserts naming their conflict target.
 *
 * <p>The running mode is LIVE here for real: {@link KashierProvider} is spied to return a live config (the property
 * stays test so the startup guard, which allows live only with TRACED_ENVIRONMENT=production, is not in the way).
 * Kashier itself is the {@link BillingKashier} seam. Whole app on app_user (RLS on).
 *
 * <p>Revert checks: V288 removed (the V251 key back) → l1, l2, l3 (retry), l4 red; the conflict target removed from
 * the checkout INSERT → l5 red (a stranded pending attempt, the 500 again).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingLiveFirstCheckoutHttpAppUserTest {

    static final String TOKEN = "fake-card-token-live-4471";
    static final String AGREEMENT = "fake-agreement-live-9903";
    /** l1 + l2: had a test-mode checkout, first live one now (prod's tenant A). */
    static final UUID TENANT_L1 = UUID.randomUUID();
    static final UUID TENANT_L2 = UUID.randomUUID();
    /** l3: prod's stuck state — a pending live first attempt with no session. */
    static final UUID TENANT_L3 = UUID.randomUUID();
    /** l5: a reference conflict must not strand an attempt. */
    static final UUID TENANT_L5 = UUID.randomUUID();
    static final UUID TENANT_OTHER = UUID.randomUUID();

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
        r.add("traced.billing.tenants", () -> TENANT_L1 + "," + TENANT_L2 + "," + TENANT_L3 + "," + TENANT_L5 + "," + TENANT_OTHER);
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test" + KashierConfig.WEBHOOK_PATH);
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
    }

    static final KashierConfig LIVE = new KashierConfig(KashierMode.LIVE, "MID-LIVE-1", "live-payment-api-key-fixture",
            "ksk_live_fixture", 3_000_000L, URI.create("https://app.example.test" + KashierConfig.WEBHOOK_PATH),
            URI.create("https://app.example.test/billing/return"), Duration.ofSeconds(5), Duration.ofSeconds(20));

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired BillingActivationService activation;
    @Autowired JdbcTemplate appJdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @SpyBean KashierProvider provider;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean KashierOrderLookup webhookLookup;
    @MockBean BillingKashier kashier;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    final Map<UUID, UUID> owners = new java.util.HashMap<>();
    final List<KashierClient.SessionRequest> sessionRequests = new CopyOnWriteArrayList<>();

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        for (UUID t : List.of(TENANT_L1, TENANT_L2, TENANT_L3, TENANT_L5, TENANT_OTHER)) {
            pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", t, "Live " + t.toString().substring(0, 6));
            UUID u = UUID.randomUUID();
            pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
                + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", u, t, "owner-" + u + "@test.local");
            owners.put(t, u);
            // Prod's state: every tenant already has its TEST customer row (earlier test-mode checkouts).
            pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)",
                t, CustomerReferences.forTenant(t));
        }
        // Prod: only the test series exists.
        pg.update("INSERT INTO billing_receipt_counters (series, last_number) VALUES (?, 1)", "test-" + year());
    }

    @BeforeEach
    void live() {
        reset(jobScheduler, kashier, webhookLookup);
        sessionRequests.clear();
        doReturn(LIVE).when(provider).config();
        when(kashier.createSession(any())).thenAnswer(inv -> {
            sessionRequests.add(inv.getArgument(0));
            return new KashierClient.Session("sess" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
                URI.create("https://payments.kashier.io/session/live" + sessionRequests.size()));
        });
    }

    @Test
    void l1_firstLiveCheckout_tenantWithOnlyATestCustomer_createsTheLiveCustomerAndTheSession() {
        ResponseEntity<String> res = send(TENANT_L1, "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        UUID attemptId = UUID.fromString(json(res).path("attemptId").asText());

        Map<String, Object> a = pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", attemptId);
        assertThat(a.get("mode")).isEqualTo("live");
        assertThat(a.get("status")).isEqualTo("pending");
        assertThat(a.get("amount_minor")).isEqualTo(99900L);
        assertThat(a.get("kashier_session_id")).isNotNull();
        assertThat(sessionRequests).hasSize(1);
        assertThat(sessionRequests.get(0).customerReference()).isEqualTo(CustomerReferences.forTenant(TENANT_L1));

        assertThat(pg.queryForList("SELECT mode || ':' || customer_reference FROM billing_customers WHERE tenant_id = ? "
            + "ORDER BY mode", String.class, TENANT_L1))
            .containsExactly("live:" + CustomerReferences.forTenant(TENANT_L1), "test:" + CustomerReferences.forTenant(TENANT_L1));
    }

    @Test
    void l2_firstLivePayment_activatesLive_andOpensTheLiveReceiptSeries() {
        ResponseEntity<String> res = send(TENANT_L2, "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        UUID id = UUID.fromString(json(res).path("attemptId").asText());
        Map<String, Object> a = pg.queryForMap("SELECT merchant_order_id, kashier_session_id FROM billing_charge_attempts "
            + "WHERE id = ?", id);
        String ref = (String) a.get("merchant_order_id");
        when(kashier.sessionPayment((String) a.get("kashier_session_id"))).thenReturn(new KashierClient.SessionPayment(
            "PAID", 99900L, ref, "kashier-order-" + id, "TX-" + id.toString().substring(0, 8), "VISA", "4242",
            new KashierClient.CardCredentials(TOKEN, AGREEMENT)));

        assertThat(activation.settle(TENANT_L2, id, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);

        Map<String, Object> sub = pg.queryForMap("SELECT state, mode FROM billing_subscriptions WHERE tenant_id = ?", TENANT_L2);
        assertThat(sub).containsEntry("state", "active").containsEntry("mode", "live");
        assertThat(pg.queryForObject("SELECT mode FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
            String.class, TENANT_L2)).isEqualTo("live");

        Map<String, Object> receipt = pg.queryForMap("SELECT series, seq, receipt_number, mode FROM billing_receipts "
            + "WHERE attempt_id = ?", id);
        assertThat(receipt.get("series")).isEqualTo("live-" + year());
        assertThat(receipt.get("seq")).isEqualTo(1L);
        assertThat(receipt.get("receipt_number")).isEqualTo("TRC-" + year() + "-000001");
        assertThat(pg.queryForObject("SELECT last_number FROM billing_receipt_counters WHERE series = ?", Long.class,
            "test-" + year())).as("the test series is untouched").isEqualTo(1L);
    }

    @Test
    void l3_prodStuckAttempt_clearsByTheSweep_thenARetryWorks() throws Exception {
        // Exactly what prod held: a live first attempt, pending, no session, no card.
        UUID stuck = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, currency, mode,
                status, send_started_at, plan_code, interval, plan_version, created_by, created_at)
            VALUES (?, ?, 'first', ?, 99900, 'EGP', 'live', 'pending', now(), 'plus', 'month', 1, ?, now() - interval '1 minute')
            """, stuck, TENANT_L3, com.traceability.billing.kashier.MerchantOrderIds.generate(TENANT_L3, stuck),
            owners.get(TENANT_L3));

        BillingAttemptSweepJob sweep = new BillingAttemptSweepJob(provider,
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"), appJdbc, txm, jobScheduler, 600);
        // Young: still in flight — the owner gets a clean 409, not a 500; the sweep leaves it alone.
        ResponseEntity<String> early = send(TENANT_L3, "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(early).path("code").asText()).isEqualTo("CHECKOUT_IN_PROGRESS");
        assertThat(activation.settle(TENANT_L3, stuck, "sweep")).isEqualTo(BillingActivationService.Outcome.WAITING);
        assertThat(sweep.sweep()).isZero();

        // 10 minutes old: the */5 sweep enqueues the activation job, which closes it (no session = never payable).
        pg.update("UPDATE billing_charge_attempts SET created_at = now() - interval '11 minutes' WHERE id = ?", stuck);
        assertThat(sweep.sweep()).isEqualTo(1);
        ArgumentCaptor<IocJobLambda> job = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, times(1)).enqueue(job.capture());
        BillingActivationJob target = mock(BillingActivationJob.class);
        job.getValue().accept(target);
        verify(target).settle(TENANT_L3, stuck, "sweep");
        assertThat(activation.settle(TENANT_L3, stuck, "sweep")).isEqualTo(BillingActivationService.Outcome.FAILED);
        assertThat(pg.queryForObject("SELECT status FROM billing_charge_attempts WHERE id = ?", String.class, stuck))
            .isEqualTo("failed");
        verify(kashier, never()).sessionPayment(any());

        ResponseEntity<String> retry = send(TENANT_L3, "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(retry.getStatusCode()).as(retry.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_customers WHERE tenant_id = ? AND mode = 'live'",
            Integer.class, TENANT_L3)).isEqualTo(1);
    }

    @Test
    void l4_schema_sameReferenceInBothModes_butOneTenantPerReferenceWithinAMode() {
        UUID t = TENANT_OTHER;
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'live', ?)",
            t, CustomerReferences.forTenant(t));
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_customers WHERE tenant_id = ?", Integer.class, t))
            .isEqualTo(2);
        // Still: a reference belongs to one tenant within a mode.
        assertThatThrownBy(() -> pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) "
            + "VALUES (?, 'test', ?)", insertTenant(), CustomerReferences.forTenant(t)))
            .hasMessageContaining("billing_customers_mode_reference_key");
    }

    @Test
    void l5_aReferenceConflict_failsTheClaim_neverStrandsAPendingAttempt() {
        // Another tenant somehow holds L5's live reference: the checkout must fail BEFORE any attempt is created.
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'live', ?)",
            insertTenant(), CustomerReferences.forTenant(TENANT_L5));
        ResponseEntity<String> res = send(TENANT_L5, "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(res.getStatusCode()).isNotEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
            TENANT_L5)).as("no stranded attempt").isZero();
        verify(kashier, never()).createSession(any());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    UUID insertTenant() {
        UUID t = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, 'holder')", t);
        return t;
    }

    static int year() {
        return Instant.now().atZone(ZoneId.of("Africa/Cairo")).getYear();
    }

    ResponseEntity<String> send(UUID tenant, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(jwt.issueAccessToken(owners.get(tenant), tenant, "owner"));
        return rest.exchange("http://localhost:" + port + "/api/v1/billing/checkout", HttpMethod.POST,
            new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> res) {
        try {
            return M.readTree(res.getBody() == null ? "{}" : res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
