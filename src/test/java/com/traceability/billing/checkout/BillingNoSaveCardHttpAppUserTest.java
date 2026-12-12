package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierMode;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.webhook.KashierOrderLookup;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase A no-save-card fallback (2026-12-10), KASHIER_SAVE_CARD_ENABLED=false — whole app on app_user (RLS on);
 * Kashier is the {@link BillingKashier} / {@link BillingRenewalKashier} seams; the switch is the spied provider's
 * config.
 * <ul>
 *   <li>A2 — a PAID session with no card is a normal first payment / recovery: activated, receipt without a card
 *       line, no payment-method row, no card replaced or deleted; reference, exact amount and PAID still checked.
 *       Switch on: unchanged (needs_review).</li>
 *   <li>A3 — GET /billing's {@code noSavedCard}; Change card / saved-card Pay now refused (409) while off; an
 *       immediate upgrade with no card goes to Kashier's hosted page (2026-12-11, was a NO_SAVED_CARD 409); a
 *       scheduled downgrade and cancel still work.</li>
 * </ul>
 *
 * Revert checks (run 2026-12-10): the settle's "card" rule back to unconditional → a1, a4 red (needs_review); the
 * {@code noSavedCard} key not sent → b1, b2 red; the guard in {@code BillingCardUpdateService.start} removed → b3 red;
 * the guard in {@code BillingRenewalService.payNow} removed → b4 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingNoSaveCardHttpAppUserTest {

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
        r.add("traced.billing.pay-now.enabled", () -> "true");
        r.add("traced.billing.card-update.enabled", () -> "true");
        r.add("traced.billing.plan-changes.enabled", () -> "true");
        r.add("traced.billing.plan-changes.dry-run", () -> "false");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test" + KashierConfig.WEBHOOK_PATH);
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    static KashierConfig config(boolean saveCard) {
        return new KashierConfig(KashierMode.TEST, "MID-TEST-1", "test-payment-api-key-fixture", "ksk_test_fixture",
                3_000_000L, URI.create("https://app.example.test" + KashierConfig.WEBHOOK_PATH),
                URI.create("https://app.example.test/billing/return"), Duration.ofSeconds(5), Duration.ofSeconds(20),
                saveCard);
    }

    static final KashierClient.CardCredentials CARD = new KashierClient.CardCredentials("tok-new-7781", "agr-new-7781");

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired BillingActivationService activation;
    @Autowired com.traceability.billing.BillingCardCipher cipher;
    @SpyBean KashierProvider provider;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean KashierOrderLookup webhookLookup;
    @MockBean BillingKashier kashier;
    @MockBean BillingRenewalKashier renewalKashier;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;

    record T(UUID tenant, UUID owner) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void off() {
        reset(jobScheduler, kashier, renewalKashier, webhookLookup);
        saveCard(false);
        when(kashier.createSession(any())).thenAnswer(inv -> new KashierClient.Session(
            "sess" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
            URI.create("https://payments.kashier.io/session/x")));
    }

    void saveCard(boolean on) {
        doReturn(config(on)).when(provider).config();
    }

    // ── A2: activation ──────────────────────────────────────────────────────────

    @Test
    void a1_off_firstPayment_paidWithNoCard_activated_receiptWithoutCard_noPaymentMethod_oldCardUntouched() {
        T t = tenant();
        UUID old = card(t, "1111");   // e.g. a card from an earlier test-mode subscription
        UUID id = checkout(t);
        Map<String, Object> a = attempt(id);
        when(kashier.sessionPayment((String) a.get("kashier_session_id"))).thenReturn(paid(a, 99_900L, null));

        assertThat(activation.settle(t.tenant(), id, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);

        assertThat(pg.queryForMap("SELECT state, mode FROM billing_subscriptions WHERE tenant_id = ?", t.tenant()))
            .containsEntry("state", "active").containsEntry("mode", "test");
        assertThat(pg.queryForMap("SELECT status, payment_method_id FROM billing_charge_attempts WHERE id = ?", id))
            .containsEntry("status", "succeeded").containsEntry("payment_method_id", null);
        assertThat(pg.queryForList("SELECT id FROM billing_payment_methods WHERE tenant_id = ?", UUID.class, t.tenant()))
            .containsExactly(old);
        assertThat(pg.queryForObject("SELECT status FROM billing_payment_methods WHERE id = ?", String.class, old))
            .isEqualTo("active");
        Map<String, Object> receipt = pg.queryForMap("SELECT kind, card_brand, card_last4, amount_minor FROM billing_receipts "
            + "WHERE attempt_id = ?", id);
        assertThat(receipt).containsEntry("kind", "first").containsEntry("card_last4", null).containsEntry("card_brand", null);
        assertThat(ledger(t)).contains("first_payment_succeeded", "subscription_activated").doesNotContain("card_saved");
        assertThat(pg.queryForObject("SELECT details->>'card_saved' FROM billing_events WHERE tenant_id = ? "
            + "AND type = 'first_payment_succeeded'", String.class, t.tenant())).isEqualTo("false");
        verify(kashier, never()).deleteToken(anyString(), anyString());
    }

    @Test
    void a2_on_firstPayment_paidWithNoCard_stillNeedsReview() {
        saveCard(true);
        T t = tenant();
        UUID id = checkout(t);
        Map<String, Object> a = attempt(id);
        when(kashier.sessionPayment((String) a.get("kashier_session_id"))).thenReturn(paid(a, 99_900L, null));

        assertThat(activation.settle(t.tenant(), id, "webhook")).isEqualTo(BillingActivationService.Outcome.NEEDS_REVIEW);
        assertThat(attempt(id).get("status")).isEqualTo("needs_review");
        assertThat(pg.queryForList("SELECT state FROM billing_subscriptions WHERE tenant_id = ? AND state = 'active'",
            String.class, t.tenant())).isEmpty();
    }

    @Test
    void a3_off_theOtherChecksStay_wrongAmount_wrongReference_notPaid() {
        T t = tenant();
        UUID id = checkout(t);
        Map<String, Object> a = attempt(id);
        String session = (String) a.get("kashier_session_id");

        when(kashier.sessionPayment(session)).thenReturn(paid(a, 99_800L, null));
        assertThat(activation.settle(t.tenant(), id, "webhook")).isEqualTo(BillingActivationService.Outcome.NEEDS_REVIEW);
        assertThat(pg.queryForList("SELECT state FROM billing_subscriptions WHERE tenant_id = ? AND state = 'active'",
            String.class, t.tenant())).isEmpty();

        T t2 = tenant();
        UUID id2 = checkout(t2);
        Map<String, Object> a2 = attempt(id2);
        when(kashier.sessionPayment((String) a2.get("kashier_session_id"))).thenReturn(new KashierClient.SessionPayment(
            "PAID", 99_900L, "trc-someone-else", "kord", "TX-1", null, null, null));
        assertThat(activation.settle(t2.tenant(), id2, "webhook")).isEqualTo(BillingActivationService.Outcome.NEEDS_REVIEW);

        T t3 = tenant();
        UUID id3 = checkout(t3);
        Map<String, Object> a3 = attempt(id3);
        when(kashier.sessionPayment((String) a3.get("kashier_session_id"))).thenReturn(new KashierClient.SessionPayment(
            "OPEN", 99_900L, (String) a3.get("merchant_order_id"), null, null, null, null, null));
        assertThat(activation.settle(t3.tenant(), id3, "webhook")).isEqualTo(BillingActivationService.Outcome.WAITING);
        assertThat(attempt(id3).get("status")).isEqualTo("pending");
    }

    @Test
    void a4_off_recovery_paidWithNoCard_recovers_savedCardLeftAsItIs() {
        T t = tenant();
        UUID pm = card(t, "1019");
        UUID sub = pastDue(t, pm);
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/pay-now/session", t, null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        UUID id = UUID.fromString(json(res).path("attemptId").asText());
        Map<String, Object> a = attempt(id);
        assertThat(a.get("kind")).isEqualTo("recovery");
        when(kashier.sessionPayment((String) a.get("kashier_session_id"))).thenReturn(paid(a, 99_900L, null));

        assertThat(activation.settle(t.tenant(), id, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);

        assertThat(pg.queryForObject("SELECT state FROM billing_subscriptions WHERE id = ?", String.class, sub))
            .isEqualTo("active");
        Map<String, Object> old = pg.queryForMap("SELECT status, kashier_delete_requested_at FROM billing_payment_methods "
            + "WHERE id = ?", pm);
        assertThat(old.get("status")).isEqualTo("active");
        assertThat(old.get("kashier_delete_requested_at")).isNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ?", Integer.class,
            t.tenant())).isEqualTo(1);
        assertThat(pg.queryForMap("SELECT status, payment_method_id FROM billing_charge_attempts WHERE id = ?", id))
            .containsEntry("status", "succeeded").containsEntry("payment_method_id", null);
        assertThat(pg.queryForObject("SELECT card_last4 FROM billing_receipts WHERE attempt_id = ?", String.class, id))
            .isNull();
        assertThat(ledger(t)).contains("recovery_payment_succeeded", "subscription_recovered").doesNotContain("card_saved");
        verify(kashier, never()).deleteToken(anyString(), anyString());
    }

    @Test
    void a5_off_recovery_withACardBackAnyway_savedAsBefore() {
        T t = tenant();
        UUID pm = card(t, "1019");
        pastDue(t, pm);
        UUID id = UUID.fromString(json(send(HttpMethod.POST, "/api/v1/billing/pay-now/session", t, null))
            .path("attemptId").asText());
        Map<String, Object> a = attempt(id);
        when(kashier.sessionPayment((String) a.get("kashier_session_id"))).thenReturn(paid(a, 99_900L, CARD));
        assertThat(activation.settle(t.tenant(), id, "webhook")).isEqualTo(BillingActivationService.Outcome.ACTIVATED);
        assertThat(pg.queryForObject("SELECT status FROM billing_payment_methods WHERE id = ?", String.class, pm))
            .isEqualTo("deleted");
        assertThat(pg.queryForObject("SELECT last4 FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
            String.class, t.tenant())).isEqualTo("4242");
    }

    // ── A3: what the screen is told, and the server backstops ───────────────────

    @Test
    void b1_off_overview_noSavedCard_noChangeCard_noSavedCardPayNow() {
        T t = tenant();
        UUID pm = card(t, "1019");
        pastDue(t, pm);
        JsonNode o = json(send(HttpMethod.GET, "/api/v1/billing", t, null));
        assertThat(o.path("noSavedCard").asText()).isEqualTo("save_card_off");
        assertThat(o.has("cardUpdate")).isFalse();
        assertThat(o.path("pastDue").path("canPay").asBoolean()).as("Use another card still offered").isTrue();
        assertThat(o.path("pastDue").has("card")).as("no saved-card Pay now").isFalse();

        T free = tenant();
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", free, null)).path("noSavedCard").asText())
            .isEqualTo("save_card_off");
    }

    @Test
    void b2_on_overview_noSavedCard_onlyForAPaidSubscriptionWithNoCard() {
        saveCard(true);
        T noCard = tenant();
        active(noCard);
        JsonNode o = json(send(HttpMethod.GET, "/api/v1/billing", noCard, null));
        assertThat(o.path("noSavedCard").asText()).isEqualTo("no_card");

        T withCard = tenant();
        card(withCard, "1019");
        active(withCard);
        JsonNode w = json(send(HttpMethod.GET, "/api/v1/billing", withCard, null));
        assertThat(w.has("noSavedCard")).isFalse();
        assertThat(w.has("cardUpdate")).isTrue();

        T free = tenant();
        assertThat(json(send(HttpMethod.GET, "/api/v1/billing", free, null)).has("noSavedCard")).isFalse();
    }

    @Test
    void b3_off_changeCard_409_noSession() {
        T t = tenant();
        card(t, "1019");
        active(t);
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/card", t, null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("code").asText()).isEqualTo("CARD_UPDATE_UNAVAILABLE");
        verify(kashier, never()).createSession(any());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
            t.tenant())).isZero();
    }

    @Test
    void b4_off_payNowSavedCard_409_neverCharged() {
        T t = tenant();
        UUID pm = card(t, "1019");
        pastDue(t, pm);
        int before = pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
            t.tenant());
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/pay-now", t, null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(res).path("code").asText()).isEqualTo("PAY_NOW_UNAVAILABLE");
        verify(renewalKashier, never()).pay(any(), any(), any(), any());
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?", Integer.class,
            t.tenant())).isEqualTo(before);
    }

    @Test
    void b5_noCard_upgradeGoesToTheHostedPage_scheduledDowngradeAndCancelStillWork() {
        T t = tenant();
        active(t, "pro");
        JsonNode q = json(send(HttpMethod.GET, "/api/v1/billing/plan-change/quote?plan=max&interval=month", t, null));
        assertThat(q.path("hosted").asBoolean()).isTrue();
        ResponseEntity<String> up = send(HttpMethod.POST, "/api/v1/billing/upgrade", t,
            "{\"planCode\":\"max\",\"interval\":\"month\",\"expectedAmountMinor\":" + q.path("chargeMinor").asLong() + "}");
        assertThat(up.getStatusCode()).as(up.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(up).path("status").asText()).isEqualTo("redirect");
        assertThat(json(up).path("redirectUrl").asText()).isEqualTo("https://payments.kashier.io/session/x");
        verify(renewalKashier, never()).pay(any(), any(), any(), any());
        assertThat(pg.queryForObject("SELECT plan_code FROM billing_subscriptions WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("pro");
        // the owner leaves the page unpaid: it runs out (settled later by the sweep / next click)
        pg.update("UPDATE billing_charge_attempts SET status = 'expired' WHERE tenant_id = ? AND kind = 'proration'",
            t.tenant());

        ResponseEntity<String> down = send(HttpMethod.POST, "/api/v1/billing/scheduled-change", t,
            "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(down.getStatusCode()).as(down.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(down).path("status").asText()).isEqualTo("scheduled");
        assertThat(send(HttpMethod.DELETE, "/api/v1/billing/scheduled-change", t, null).getStatusCode())
            .isEqualTo(HttpStatus.OK);
        ResponseEntity<String> cancel = send(HttpMethod.POST, "/api/v1/billing/cancel", t, null);
        assertThat(cancel.getStatusCode()).as(cancel.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT cancel_at_period_end FROM billing_subscriptions WHERE tenant_id = ?",
            Boolean.class, t.tenant())).isTrue();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    T tenant() {
        UUID tenant = UUID.randomUUID();
        pg.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "NSC " + tenant.toString().substring(0, 6));
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (gen_random_uuid(), ?, 'Main Warehouse', true, true)", tenant);
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'test', ?)", tenant,
            CustomerReferences.forTenant(tenant));
        return new T(tenant, owner);
    }

    UUID card(T t, String last4) {
        UUID pm = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4,
                brand, kashier_session_id) VALUES (?, ?, 'test', ?, ?, ?, 'Visa', ?)
            """, pm, t.tenant(), cipher.encryptCardToken(t.tenant(), pm, "test", "tok-old-" + last4),
            cipher.encryptAgreementId(t.tenant(), pm, "test", "agr-old-" + last4), last4,
            "sess" + pm.toString().replace("-", "").substring(0, 20));
        return pm;
    }

    UUID active(T t) {
        return active(t, "plus");
    }

    UUID active(T t, String plan) {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusDays(10);
        return pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at)
            VALUES (?, 'active', ?, 'month', 1, 'test', ?, ?, ?) RETURNING id
            """, UUID.class, t.tenant(), plan, start, start.plusMonths(1), start);
    }

    /** past_due owing a declined period (what a declined renewal leaves). */
    UUID pastDue(T t, UUID pm) {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        OffsetDateTime start = end.minusMonths(1);
        UUID sub = pg.queryForObject("""
            INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                current_period_start, current_period_end, anchor_at, past_due_since)
            VALUES (?, 'past_due', 'plus', 'month', 1, 'test', ?, ?, ?, now()) RETURNING id
            """, UUID.class, t.tenant(), start, end, start);
        UUID period = pg.queryForObject("""
            INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, plan_code, interval,
                plan_version, amount_minor, status)
            VALUES (?, ?, ?, ?, 'plus', 'month', 1, 99900, 'open') RETURNING id
            """, UUID.class, t.tenant(), sub, end, end.plusMonths(1));
        UUID attempt = UUID.randomUUID();
        pg.update("""
            INSERT INTO billing_charge_attempts (id, tenant_id, kind, period_id, payment_method_id, merchant_order_id,
                amount_minor, currency, mode, status, send_started_at, settled_at, settled_by)
            VALUES (?, ?, 'renewal', ?, ?, ?, 99900, 'EGP', 'test', 'declined', now(), now(), 'system')
            """, attempt, t.tenant(), period, pm,
            com.traceability.billing.kashier.MerchantOrderIds.generate(t.tenant(), attempt));
        return sub;
    }

    UUID checkout(T t) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/billing/checkout", t,
            "{\"planCode\":\"plus\",\"interval\":\"month\"}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        return UUID.fromString(json(res).path("attemptId").asText());
    }

    Map<String, Object> attempt(UUID id) {
        return pg.queryForMap("SELECT * FROM billing_charge_attempts WHERE id = ?", id);
    }

    static KashierClient.SessionPayment paid(Map<String, Object> a, long amountMinor, KashierClient.CardCredentials card) {
        UUID id = (UUID) a.get("id");
        return new KashierClient.SessionPayment("PAID", amountMinor, (String) a.get("merchant_order_id"),
            "kord-" + id, "TX-" + id.toString().substring(0, 8), card == null ? null : "Visa",
            card == null ? null : "4242", card);
    }

    List<String> ledger(T t) {
        return pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ? ORDER BY created_at", String.class,
            t.tenant());
    }

    ResponseEntity<String> send(HttpMethod method, String path, T t, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(jwt.issueAccessToken(t.owner(), t.tenant(), "owner"));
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
