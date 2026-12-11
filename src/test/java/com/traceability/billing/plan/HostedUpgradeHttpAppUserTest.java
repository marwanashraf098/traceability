package com.traceability.billing.plan;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.billing.freegate.FreeGates;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Hosted upgrades (2026-12-11), save card ON — the whole app as app_user. A store with no active saved card pays the
 * prorated difference on Kashier's hosted page; a store with a card keeps the token path.
 *
 * Revert checks (docs/PROGRESS.md, hosted upgrade): the plan switched at claim / redirect time instead of on a PAID
 * session → h1 / h3 red; the open-page reuse removed (a second claim) → h4 red; {@link BillingPlanChangeService#settleByLookup}
 * not routing hosted attempts to the session → h6 red; the token path chosen without a card / the hosted path chosen
 * with one → h1 / h8 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostedUpgradeHttpAppUserTest extends HostedUpgradeTestBase {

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
        commonProps(r, POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
        r.add("traced.billing.free-gate.enabled", () -> "true");
    }

    @Override
    String jdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }

    @BeforeAll
    void setup() {
        init();
    }

    @Test
    void h1_noCard_quoteSaysHosted_upgradeOpensThePage_planUnchangedUntilPaid() {
        Fixture f = midPeriod("plus", "month", 14, 16, false);
        JsonNode q = quote(f, "pro", "month");
        long amount = q.get("chargeMinor").asLong();
        assertThat(amount).isPositive();
        assertThat(q.get("hosted").asBoolean()).isTrue();
        assertThat(Instant.parse(q.get("renewsAt").asText())).isEqualTo(f.periodEnd().toInstant());

        JsonNode r = json(upgrade(f, "pro", "month", amount));
        assertThat(r.get("status").asText()).isEqualTo("redirect");
        assertThat(r.get("redirectUrl").asText()).startsWith("https://checkout.kashier.io/");
        assertThat(created).hasSize(1);
        assertThat(created.get(0).txOpen()).as("no DB transaction open during the Kashier call").isFalse();
        assertThat(created.get(0).amountMinor()).isEqualTo(amount);
        verify(kashier, never()).pay(anyString(), any(), any(), anyString());

        Map<String, Object> a = attempts(f).get(0);
        assertThat(a.get("kind")).isEqualTo("proration");
        assertThat(a.get("status")).isEqualTo("pending");
        assertThat(a.get("payment_method_id")).isNull();
        assertThat(a.get("kashier_session_id")).isEqualTo(created.get(0).sessionId());
        assertThat(a.get("merchant_order_id")).isEqualTo(created.get(0).ref());
        assertThat(sub(f).get("plan_code")).as("never switched before Kashier confirms").isEqualTo("plus");

        JsonNode cur = json(send(f, HttpMethod.GET, "/api/v1/billing/checkout/current", null));
        assertThat(cur.get("kind").asText()).isEqualTo("upgrade");
        assertThat(cur.get("status").asText()).isEqualTo("confirming");
    }

    @Test
    void h2_paid_planSwitchesNow_renewalDateUnchanged_receiptIsTheDifference_cardSaved() {
        Fixture f = midPeriod("plus", "month", 14, 16, false);
        long amount = quote(f, "pro", "month").get("chargeMinor").asLong();
        upgrade(f, "pro", "month", amount);
        Session s = created.get(0);
        paid(s, true);
        settleJob.settle(f.tenant(), (java.util.UUID) attempts(f).get(0).get("id"), "webhook");

        Map<String, Object> sub = sub(f);
        assertThat(sub.get("plan_code")).isEqualTo("pro");
        assertThat(sub.get("interval")).isEqualTo("month");
        assertThat(ts(sub.get("current_period_end"))).as("renewal date stays").isEqualTo(f.periodEnd().toInstant());
        assertThat(ts(sub.get("anchor_at"))).isEqualTo(f.periodStart().toInstant());
        Map<String, Object> a = attempts(f).get(0);
        assertThat(a.get("status")).isEqualTo("succeeded");
        Map<String, Object> receipt = pg.queryForMap("SELECT * FROM billing_receipts WHERE attempt_id = ?", a.get("id"));
        assertThat(receipt.get("kind")).isEqualTo("proration");
        assertThat(receipt.get("amount_minor")).isEqualTo(amount);
        assertThat(count("SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ? AND status = 'active'",
                f.tenant())).as("save card on: Kashier's saved card is kept for renewals").isEqualTo(1);
        assertThat(a.get("payment_method_id")).isNotNull();
        verify(kashier, never()).pay(anyString(), any(), any(), anyString());

        JsonNode cur = json(send(f, HttpMethod.GET, "/api/v1/billing/checkout/current", null));
        assertThat(cur.get("status").asText()).isEqualTo("active");
        assertThat(cur.get("kind").asText()).isEqualTo("upgrade");
    }

    @Test
    void h3_monthlyToYearly_hosted_newYearlyCycle() {
        Fixture f = midPeriod("plus", "month", 10, 21, false);
        JsonNode q = quote(f, "pro", "year");
        assertThat(q.get("kind").asText()).isEqualTo("upgrade");
        assertThat(q.get("newCycle").asBoolean()).isTrue();
        assertThat(q.get("hosted").asBoolean()).isTrue();
        Instant renews = Instant.parse(q.get("renewsAt").asText());
        assertThat(renews).isAfter(Instant.now().plus(364, ChronoUnit.DAYS));
        long amount = q.get("chargeMinor").asLong();
        assertThat(json(upgrade(f, "pro", "year", amount)).get("status").asText()).isEqualTo("redirect");
        assertThat(sub(f).get("interval")).isEqualTo("month");
        paid(created.get(0), false);
        reconcileJob.reconcile();
        Map<String, Object> s = sub(f);
        assertThat(s.get("plan_code")).isEqualTo("pro");
        assertThat(s.get("interval")).isEqualTo("year");
        assertThat(ts(s.get("current_period_end"))).isAfter(Instant.now().plus(364, ChronoUnit.DAYS));
        Map<String, Object> p = pg.queryForMap(
                "SELECT * FROM billing_periods WHERE subscription_id = ? AND interval = 'year'", f.sub());
        assertThat(p.get("status")).isEqualTo("paid");
        assertThat(p.get("amount_minor")).isEqualTo(amount);
    }

    @Test
    void h4_doubleClick_oneAttempt_samePage_otherPlanRefused() throws Exception {
        Fixture f = midPeriod("plus", "month", 14, 16, false);
        long amount = quote(f, "pro", "month").get("chargeMinor").asLong();
        JsonNode one = json(upgrade(f, "pro", "month", amount));
        JsonNode two = json(upgrade(f, "pro", "month", amount));
        assertThat(two.get("status").asText()).isEqualTo("redirect");
        assertThat(two.get("redirectUrl").asText()).isEqualTo(one.get("redirectUrl").asText());
        assertThat(created).hasSize(1);
        assertThat(attempts(f)).hasSize(1);

        long maxAmount = quote(f, "max", "month").get("chargeMinor").asLong();
        ResponseEntity<String> other = upgrade(f, "max", "month", maxAmount);
        assertThat(other.getStatusCode().value()).isEqualTo(409);
        assertThat(json(other).get("code").asText()).isEqualTo("UPGRADE_IN_PROGRESS");
        assertThat(json(other).get("message_en").asText()).contains("30 minutes");

        // two at once from a fresh store: still one attempt, one page
        Fixture g = midPeriod("plus", "month", 14, 16, false);
        long ga = quote(g, "pro", "month").get("chargeMinor").asLong();
        created.clear();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<String>> a = pool.submit(() -> upgrade(g, "pro", "month", ga));
            Future<ResponseEntity<String>> b = pool.submit(() -> upgrade(g, "pro", "month", ga));
            a.get(20, TimeUnit.SECONDS);
            b.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(attempts(g)).hasSize(1);
    }

    @Test
    void h5_expiredUnpaid_nothingChanges_canStartAgain() {
        Fixture f = midPeriod("plus", "month", 14, 16, false);
        long amount = quote(f, "pro", "month").get("chargeMinor").asLong();
        upgrade(f, "pro", "month", amount);
        Session s = created.get(0);
        sessionStatus(s, "EXPIRED");
        reconcileJob.reconcile();
        assertThat(attempts(f).get(0).get("status")).isEqualTo("expired");
        assertThat(sub(f).get("plan_code")).isEqualTo("plus");
        assertThat(ts(sub(f).get("current_period_end"))).isEqualTo(f.periodEnd().toInstant());
        assertThat(count("SELECT count(*) FROM billing_receipts WHERE tenant_id = ?", f.tenant())).isZero();
        JsonNode cur = json(send(f, HttpMethod.GET, "/api/v1/billing/checkout/current", null));
        assertThat(cur.get("status").asText()).isEqualTo("expired");
        // a new page can be opened right away
        assertThat(json(upgrade(f, "pro", "month", amount)).get("status").asText()).isEqualTo("redirect");
        assertThat(attempts(f)).hasSize(2);

        // a page whose expiry passed is settled by the next upgrade click itself
        Fixture g = midPeriod("plus", "month", 14, 16, false);
        long ga = quote(g, "pro", "month").get("chargeMinor").asLong();
        upgrade(g, "pro", "month", ga);
        sessionStatus(created.get(created.size() - 1), "OPEN");
        pg.update("UPDATE billing_charge_attempts SET session_expires_at = now() - interval '10 minutes' "
                + "WHERE tenant_id = ?", g.tenant());
        assertThat(json(upgrade(g, "max", "month", quote(g, "max", "month").get("chargeMinor").asLong()))
                .get("status").asText()).isEqualTo("redirect");
        assertThat(attempts(g).get(0).get("status")).isEqualTo("expired");
    }

    @Test
    void h6_webhookReplay_idempotent_reconcileSettlesWithoutWebhook() {
        Fixture f = midPeriod("plus", "month", 14, 16, false);
        long amount = quote(f, "pro", "month").get("chargeMinor").asLong();
        upgrade(f, "pro", "month", amount);
        java.util.UUID id = (java.util.UUID) attempts(f).get(0).get("id");
        paid(created.get(0), false);
        settleJob.settle(f.tenant(), id, "webhook");
        settleJob.settle(f.tenant(), id, "webhook");
        reconcileJob.reconcile();
        assertThat(attempts(f)).extracting(m -> m.get("status")).containsExactly("succeeded");
        assertThat(count("SELECT count(*) FROM billing_receipts WHERE tenant_id = ?", f.tenant())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM billing_events WHERE tenant_id = ? AND type = 'proration_succeeded'",
                f.tenant())).isEqualTo(1);

        // no webhook at all: the reconciler alone settles it
        Fixture g = midPeriod("plus", "month", 14, 16, false);
        upgrade(g, "max", "month", quote(g, "max", "month").get("chargeMinor").asLong());
        paid(created.get(created.size() - 1), false);
        reconcileJob.reconcile();
        assertThat(sub(g).get("plan_code")).isEqualTo("max");
    }

    @Test
    void h7_paidButAmountDiffers_needsReview_neverSwitched() {
        Fixture f = midPeriod("plus", "month", 14, 16, false);
        long amount = quote(f, "pro", "month").get("chargeMinor").asLong();
        upgrade(f, "pro", "month", amount);
        Session s = created.get(0);
        paid(new Session(s.ref(), amount - 100, s.sessionId(), false), false);
        reconcileJob.reconcile();
        assertThat(attempts(f).get(0).get("status")).isEqualTo("needs_review");
        assertThat(sub(f).get("plan_code")).isEqualTo("plus");
    }

    @Test
    void h8_cardAndSaveCardOn_tokenPathUnchanged() {
        Fixture f = midPeriod("plus", "month", 14, 16, true);
        JsonNode q = quote(f, "pro", "month");
        assertThat(q.has("hosted")).isFalse();
        JsonNode r = json(upgrade(f, "pro", "month", q.get("chargeMinor").asLong()));
        assertThat(r.get("status").asText()).isEqualTo("upgraded");
        assertThat(r.has("redirectUrl")).isFalse();
        assertThat(created).as("no hosted page").isEmpty();
        assertThat(tokenPays).hasSize(1);
        assertThat(attempts(f).get(0).get("payment_method_id")).isEqualTo(f.pm());
        assertThat(sub(f).get("plan_code")).isEqualTo("pro");
    }

    @Test
    void h9_under5Egp_noCharge_noPage() {
        Fixture f = midPeriod("plus", "month", 98, 1, false);
        JsonNode q = quote(f, "pro", "month");
        assertThat(q.get("free").asBoolean()).isTrue();
        assertThat(q.has("hosted")).isFalse();
        assertThat(json(upgrade(f, "pro", "month", 0)).get("status").asText()).isEqualTo("upgraded");
        assertThat(created).isEmpty();
        assertThat(attempts(f)).isEmpty();
        assertThat(sub(f).get("plan_code")).isEqualTo("pro");
    }

    @Test
    void h10_gate_clearsWhenTheNewPlanFits_reopensWhenItDoesnt() {
        // fits: Plus gated on 3 locations (limit 1) → hosted upgrade to Pro (limit 3) → gate cleared
        Fixture f = midPeriod("plus", "month", 14, 16, false);
        locations(f, 3);
        pg.update("UPDATE billing_subscriptions SET keep_required_at = now(), keep_required_source = 'activation' "
                + "WHERE id = ?", f.sub());
        assertThat(json(send(f, HttpMethod.GET, "/api/v1/me", null)).path(FreeGates.ME_KEY).path("state").asText())
                .isEqualTo("setup");
        upgrade(f, "pro", "month", quote(f, "pro", "month").get("chargeMinor").asLong());
        paid(created.get(created.size() - 1), false);
        reconcileJob.reconcile();
        assertThat(sub(f).get("plan_code")).isEqualTo("pro");
        assertThat(sub(f).get("keep_required_at")).isNull();
        assertThat(json(send(f, HttpMethod.GET, "/api/v1/me", null)).has(FreeGates.ME_KEY)).isFalse();

        // doesn't fit: 4 locations → Pro (limit 3) → re-marked, gate opens for Pro
        Fixture g = midPeriod("plus", "month", 14, 16, false);
        locations(g, 4);
        upgrade(g, "pro", "month", quote(g, "pro", "month").get("chargeMinor").asLong());
        paid(created.get(created.size() - 1), false);
        reconcileJob.reconcile();
        assertThat(sub(g).get("plan_code")).isEqualTo("pro");
        assertThat(sub(g).get("keep_required_at")).isNotNull();
        JsonNode gate = json(send(g, HttpMethod.GET, "/api/v1/me", null)).path(FreeGates.ME_KEY);
        assertThat(gate.path("state").asText()).isEqualTo("setup");
        assertThat(gate.path("planCode").asText()).isEqualTo("pro");
    }
}
