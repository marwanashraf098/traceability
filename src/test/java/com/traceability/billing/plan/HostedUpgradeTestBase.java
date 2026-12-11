package com.traceability.billing.plan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierClient.LookupOutcome;
import com.traceability.billing.kashier.KashierClient.OrderLookup;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.renewal.BillingRenewalReconcileJob;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.billing.renewal.BillingRenewalSettings;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

/**
 * Hosted upgrades (2026-12-11) — shared fixtures for the two app-user test classes (save card on / off). The WHOLE
 * app runs as app_user; Kashier's hosted page sits behind the {@link BillingKashier} seam (every createSession records
 * whether a DB transaction was open) and the token charge behind {@link BillingRenewalKashier}.
 */
abstract class HostedUpgradeTestBase {

    static final String TOKEN = "fake-card-token-hosted-7731";
    static final String AGREEMENT = "fake-agreement-hosted-1190";

    static void commonProps(DynamicPropertyRegistry r, String jdbcUrl, String user, String password, boolean saveCard) {
        r.add("spring.datasource.url", () -> jdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url", () -> jdbcUrl);
        r.add("spring.flyway.user", () -> user);
        r.add("spring.flyway.password", () -> password);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.billing.enabled", () -> "true");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("traced.billing.kashier.save-card-enabled", () -> String.valueOf(saveCard));
        r.add("traced.billing.renewals.pending-check-after-seconds", () -> "0");
        r.add("traced.billing.plan-changes.enabled", () -> "true");
        r.add("traced.billing.plan-changes.dry-run", () -> "false");
        r.add("traced.billing.alert-emails", () -> "ops@test.local");
    }

    @Autowired TestRestTemplate rest;
    @Autowired BillingPlanChangeService service;
    @Autowired BillingRenewalService renewals;
    @Autowired BillingRenewalSettings renewalSettings;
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

    record Session(String ref, long amountMinor, String sessionId, boolean txOpen) {}

    final List<Session> created = new CopyOnWriteArrayList<>();
    final List<String> tokenPays = new CopyOnWriteArrayList<>();

    record Fixture(UUID tenant, UUID owner, UUID sub, UUID pm, OffsetDateTime periodStart, OffsetDateTime periodEnd) {}

    abstract String jdbcUrl();

    void init() {
        DriverManagerDataSource owner = new DriverManagerDataSource(jdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        reconcileJob = new BillingRenewalReconcileJob(kashierProvider, renewals, renewalSettings, owner, appJdbc, txm);
        reconcileJob.setPlanChanges(service);
    }

    @BeforeEach
    void resetState() {
        reset(jobScheduler, kashier, webhookLookup, sessions, email);
        created.clear();
        tokenPays.clear();
        doAnswer(inv -> {
            KashierClient.SessionRequest req = inv.getArgument(0);
            String id = "sess-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            created.add(new Session(req.merchantOrderId(), req.amount().minor(), id,
                    TransactionSynchronizationManager.isActualTransactionActive()));
            return new KashierClient.Session(id, URI.create("https://checkout.kashier.io/?sessionId=" + id));
        }).when(sessions).createSession(any());
        doAnswer(inv -> new OrderLookup(LookupOutcome.NOT_FOUND, null)).when(sessions).orderByReference(anyString());
        doAnswer(inv -> {
            tokenPays.add(inv.getArgument(0));
            return new KashierClient.PaymentResult(KashierClient.Outcome.SUCCEEDED, 200, "CAPTURED", "00",
                    "kord-" + inv.getArgument(0), "TX-" + inv.getArgument(0));
        }).when(kashier).pay(anyString(), any(), any(), anyString());
        doAnswer(inv -> {
            String ref = inv.getArgument(0);
            return capturedOrder(ref, "TX-" + ref, tokenPayAmount(ref));
        }).when(kashier).orderByReference(anyString());
    }

    long tokenPayAmount(String ref) {
        return pg.queryForObject("SELECT amount_minor FROM billing_charge_attempts WHERE merchant_order_id = ?",
                Long.class, ref);
    }

    /** Kashier's session for {@code s}: PAID with the session's own reference and amount (+ a card when given). */
    void paid(Session s, boolean withCard) {
        doAnswer(inv -> new KashierClient.SessionPayment("PAID", s.amountMinor(), s.ref(), "kord-" + s.ref(),
                "TX-" + s.ref(), "Visa", "4242",
                withCard ? new KashierClient.CardCredentials(TOKEN + "-new", AGREEMENT + "-new") : null, 12, 2030))
                .when(sessions).sessionPayment(s.sessionId());
    }

    void sessionStatus(Session s, String status) {
        doAnswer(inv -> new KashierClient.SessionPayment(status, null, s.ref(), null, null, null, null, null))
                .when(sessions).sessionPayment(s.sessionId());
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    /** An active subscription {@code daysIn} days into its period with {@code daysLeft} days left; card optional. */
    Fixture midPeriod(String plan, String interval, int daysIn, int daysLeft, boolean card) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        OffsetDateTime start = now.minusDays(daysIn);
        OffsetDateTime end = now.plusDays(daysLeft).minusMinutes(5);
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Hosted " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
                + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)", tenant,
                CustomerReferences.forTenant(tenant));
        UUID pm = null;
        if (card) {
            pm = UUID.randomUUID();
            pg.update("""
                    INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted,
                        last4, brand, kashier_session_id) VALUES (?, ?, 'test', ?, ?, '1019', 'Visa', ?)
                    """, pm, tenant, cipher.encryptCardToken(tenant, pm, "test", TOKEN),
                    cipher.encryptAgreementId(tenant, pm, "test", AGREEMENT),
                    "sess" + pm.toString().replace("-", "").substring(0, 20));
        }
        UUID sub = pg.queryForObject("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                    current_period_start, current_period_end, anchor_at)
                VALUES (?, 'active', ?, ?, 1, 'test', ?, ?, ?) RETURNING id
                """, UUID.class, tenant, plan, interval, start, end, start);
        return new Fixture(tenant, owner, sub, pm, start, end);
    }

    void locations(Fixture f, int n) {
        for (int i = 0; i < n; i++) {
            pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, ?)", UUID.randomUUID(), f.tenant(),
                    "Loc " + i);
        }
    }

    static String upgradeBody(String plan, String interval, long amount) {
        return "{\"planCode\":\"" + plan + "\",\"interval\":\"" + interval + "\",\"expectedAmountMinor\":" + amount + "}";
    }

    JsonNode quote(Fixture f, String plan, String interval) {
        return json(send(f, HttpMethod.GET, "/api/v1/billing/plan-change/quote?plan=" + plan + "&interval=" + interval, null));
    }

    ResponseEntity<String> upgrade(Fixture f, String plan, String interval, long amount) {
        return send(f, HttpMethod.POST, "/api/v1/billing/upgrade", upgradeBody(plan, interval, amount));
    }

    ResponseEntity<String> send(Fixture f, HttpMethod method, String path, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt.issueAccessToken(f.owner(), f.tenant(), "owner"));
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, method, new HttpEntity<>(body, h), String.class);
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

    List<Map<String, Object>> attempts(Fixture f) {
        return pg.queryForList("SELECT * FROM billing_charge_attempts WHERE tenant_id = ? ORDER BY created_at", f.tenant());
    }

    long count(String sql, Object... args) {
        return pg.queryForObject(sql, Long.class, args);
    }

    static OrderLookup capturedOrder(String ref, String tx, long amountMinor) {
        return new OrderLookup(LookupOutcome.FOUND, new KashierClient.OrderInfo(ref, "kord-" + ref, "CAPTURED",
                amountMinor, "EGP", amountMinor, 0L,
                List.of(new KashierClient.OrderTransaction("pay", "SUCCESS", "00", tx, amountMinor))));
    }

    static Instant ts(Object v) {
        if (v instanceof java.sql.Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        throw new IllegalArgumentException(String.valueOf(v));
    }
}
