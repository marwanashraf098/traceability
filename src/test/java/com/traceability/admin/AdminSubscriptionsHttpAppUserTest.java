package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.admin.billing.BillingFacts;
import com.traceability.admin.billing.BillingHealthRules;
import com.traceability.admin.platform.FounderAlerts;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockingDetails;

/**
 * Super admin A5a — Subscriptions + billing health, end to end on app_user + RLS (admin pool as traced_admin). Six
 * merchants: trial, active monthly (card, a paid first charge, a receipt, ledger rows), active yearly (renewal overdue),
 * failed → Free, plan-held pieces, no subscription. Running Kashier mode: live (unset).
 * <ul>
 *   <li>e1 equivalence: every merchant's stored billing sections equal what the live readers return now (the read
 *       time aside); spot-checked so "equal" isn't "both empty".</li>
 *   <li>k1 the billing core is refreshed on every run, also for merchants whose tier isn't due (their other sections
 *       keep their cadence).</li>
 *   <li>s1 GET /subscriptions: tiles add up (MRR = 999 + 11,990 / 12 + 999 EGP; per plan / status), the billing-day
 *       view, row fields; audited {@code subscriptions_view} with counts only.</li>
 *   <li>b1 GET /merchants/{id}/billing: attempts, receipts, notices, timeline (ledger details reduced to the allowlist),
 *       card brand + last 4 only; audited with the tenant id; an unknown tenant → 404, audited found=false.</li>
 *   <li>p1 PII / secret guard: no token, agreement id, order reference, transaction id, receipt payment reference or
 *       "billed to", owner e-mail or merchant name in the snapshot or either response; every stored billing key path is
 *       in {@link BillingSnapshotPaths#ALLOWED}.</li>
 *   <li>z1 alerts (last — it adds charges): a stuck card check fires "Card check stuck" (row, e-mail, Health) and
 *       never counts as a charge; charge stuck, renewal not attempted, notice failed, webhook read-back problem and the failed-charge
 *       spike fire; each resolves when it clears; a merchant flagged Test account has its billing alert closed quietly;
 *       a stale billing core keeps only the billing alert (unknown), never resolves it.</li>
 *   <li>t1 timings: both pages under 500 ms warm (the snapshot is already there).</li>
 * </ul>
 *
 * <p>Revert checks (2026-12-07, each red, then restored): {@code refreshBilling} not called for skipped tenants (k1);
 * {@code EVENT_DETAIL_KEYS} filter removed so every ledger key is shown (p1 — the order reference leaks); the stale
 * billing core used for alerts (freshForAlerts check removed → z1's stale step resolves the alert).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class AdminSubscriptionsHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.watchdog.enabled", () -> "false");
        r.add("traced.admin.alerts.enabled", () -> "true");
        r.add("traced.admin.snapshot.startup-grace-seconds", () -> "0");
        // Renewals charging (on, out of dry run), so the renewal rule is checked. Off / dry run:
        // AdminBillingRenewalsNotChargingHttpAppUserTest.
        r.add("traced.billing.renewals.enabled", () -> "true");
        r.add("traced.billing.renewals.dry-run", () -> "false");
        r.add(AdminSettings.HOST, () -> AdminHttp.HOST);
        r.add(AdminSettings.ORIGIN, () -> AdminHttp.ORIGIN);
        r.add(AdminSettings.RP_ID, () -> AdminHttp.HOST);
        r.add(AdminSettings.PEPPER, () -> AdminHttp.PEPPER);
        r.add(AdminSettings.DB_URL, POSTGRES::getJdbcUrl);
        r.add(AdminSettings.DB_PASSWORD, () -> AdminHttp.DB_PASSWORD);
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;
    @Autowired TenantSnapshots snapshots;
    @Autowired BillingFacts billing;
    @Autowired FounderAlerts alerts;
    @Autowired MockMvc mvc;

    static final String OWNER_EMAIL = "bill.owner@example.com";
    static final List<String> SECRETS = List.of("TOKEN-MARKER", "AGREEMENT-MARKER", "ORDERREF-MARKER", "TX-MARKER",
            "PAYREF-MARKER", "BILLED-MARKER", "SESSION-MARKER", OWNER_EMAIL, "Bill Owner");

    JdbcTemplate pg;
    AdminHttp http;
    final Map<String, UUID> t = new HashMap<>();
    String adminEmail;
    String adminCookie;
    final String adminIp = "198.51.100.95";

    @BeforeAll
    void setUp() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        adminEmail = "subs-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        var keys = http.enroll(adminEmail, adminIp);
        adminCookie = http.signIn(adminEmail, keys.get(0), adminIp).cookie();

        for (String k : List.of("trial", "monthly", "yearly", "failed", "held", "none")) {
            UUID id = UUID.randomUUID();
            t.put(k, id);
            // Signed up 1 Nov 2026 → paid start 10 Dec (billing day); "none" signed up 30 Nov → 14 Dec.
            pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, ?::timestamptz)", id, "Billing " + k,
                    k.equals("none") ? "2026-11-30T10:00:00Z" : "2026-11-01T10:00:00Z");
            pg.update("INSERT INTO users (tenant_id, name, email, role) VALUES (?, 'Bill Owner', ?, 'owner')",
                    id, k + "." + OWNER_EMAIL);
        }
        pg.update("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ends_at,
                    trial_started_at) VALUES (?, 'trialing', 'max', 'month', 1, now() + interval '3 days', now() - interval '11 days')""",
                t.get("trial"));
        active("monthly", "plus", "month", "now() - interval '20 days'", "now() + interval '10 days'");
        active("yearly", "pro", "year", "now() - interval '366 days'", "now() - interval '1 day'"); // renewal overdue
        active("held", "plus", "month", "now() - interval '5 days'", "now() + interval '25 days'");
        pg.update("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, downgraded_at)
                VALUES (?, 'free', 'free', 'month', 1, now() - interval '1 day')""", t.get("failed"));

        // monthly: a card, a paid first charge, its receipt, two ledger rows (one carrying a reference).
        UUID m = t.get("monthly");
        pg.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, 'live', ?)", m,
                "trcc-" + m.toString().replace("-", ""));
        UUID pm = UUID.randomUUID();
        pg.update("""
                INSERT INTO billing_payment_methods (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted,
                    last4, brand, kashier_session_id) VALUES (?, ?, 'live', 'v2:TOKEN-MARKER', 'v2:AGREEMENT-MARKER', '4242',
                    'Visa', 'SESSION-MARKER')""", pm, m);
        UUID paid = attempt(m, "succeeded", "now() - interval '1 minute'", "ORDERREF-MARKER-1", "TX-MARKER-1", null);
        pg.update("""
                INSERT INTO billing_receipts (tenant_id, attempt_id, mode, series, seq, receipt_number, kind, paid_at,
                    plan_code, interval, amount_minor, currency, card_brand, card_last4, payment_reference, billed_to)
                VALUES (?, ?, 'live', 'live-2026', 123, 'TRC-2026-000123', 'first', now(), 'plus', 'month', 99900, 'EGP',
                    'Visa', '4242', 'PAYREF-MARKER', 'BILLED-MARKER')""", m, paid);
        pg.update("""
                INSERT INTO billing_events (tenant_id, type, actor_type, details) VALUES
                    (?, 'first_payment_succeeded', 'system',
                     '{"merchant_order_id":"ORDERREF-MARKER-1","transaction_id":"TX-MARKER-1","plan_code":"plus","amount_minor":99900}'),
                    (?, 'card_saved', 'system', '{"last4":"4242","card_token":"TOKEN-MARKER"}')""", m, m);

        // failed → Free: one declined charge with Kashier's issuer code.
        attempt(t.get("failed"), "declined", "now() - interval '2 days'", "ORDERREF-MARKER-2", null, "51");

        // held: two plan-held pieces + one available.
        UUID h = t.get("held");
        UUID store = UUID.randomUUID(), product = UUID.randomUUID(), variant = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, shop_domain, status) VALUES (?, ?, ?, 'disconnected')", store, h,
                "held-billshop.myshopify.com");
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
                product, h, store, "gid://shopify/Product/" + product);
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'M', 'SKU-H')",
                variant, h, product, "gid://shopify/ProductVariant/" + variant);
        int n = 0;
        for (String st : List.of("plan_held", "plan_held", "available")) {
            UUID p = UUID.randomUUID();
            pg.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) "
                    + "VALUES (?, ?, ?, ?, ?, ?::piece_status)", p, h, variant, "PC-" + p, "P90000" + (++n), st);
        }
    }

    void active(String k, String plan, String interval, String start, String end) {
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
                + "current_period_start, current_period_end, anchor_at) VALUES (?, 'active', ?, ?, 1, 'live', "
                + start + ", " + end + ", " + start + ")", t.get(k), plan, interval);
    }

    UUID attempt(UUID tenant, String status, String createdAt, String ref, String tx, String failureCode) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, "
                + "transaction_id, last_failure_code, plan_code, interval, plan_version, created_at) "
                + "VALUES (?, ?, 'first', ?, 99900, 'live', ?, ?, ?, 'plus', 'month', 1, " + createdAt + ")",
                id, tenant, ref, status, tx, failureCode);
        return id;
    }

    List<String> audit(String action) {
        return pg.queryForList("SELECT l.details::text FROM admin_audit_log l JOIN admin_users u ON u.id = l.admin_user_id "
                + "WHERE u.email = ? AND l.action = ? ORDER BY l.created_at, l.id", String.class, adminEmail, action);
    }

    static BillingFacts.Core noAt(BillingFacts.Core c) {
        return c == null ? null : new BillingFacts.Core(Instant.EPOCH, c.mode(), c.subscription(), c.card(), c.lastCharge(),
                c.paidMonth(), c.paidMonthLiveMinor(), c.paidMonthTestMinor(), c.failed7d(), c.failed1h(), c.reached24h(),
                c.stuckPending(), c.ambiguous(), c.needsReview(), c.oldestStuckAt(), c.webhooks24h(),
                c.webhookProblems24h(), c.webhooksPendingOld(), c.renewalAttempted(), c.renewalSkipReason(),
                c.downgradeHeldReason(), c.planHoldProblems(), c.noticesFailed(), c.noticeKindsFailed(),
                c.receiptsFailed(), c.cardChecksStuck(), c.oldestCardCheckAt());
    }

    static BillingFacts.Usage noAt(BillingFacts.Usage u) {
        return u == null ? null : new BillingFacts.Usage(Instant.EPOCH, u.billingOn(), u.effectivePlan(), u.source(),
                u.piecesLimit(), u.usersLimit(), u.locationsLimit(), u.pieces(), u.users(), u.locations(),
                u.planHeldPieces(), u.refusing());
    }

    int open(String rule, UUID tenant) {
        return pg.queryForObject("SELECT count(*) FROM admin_alert_state WHERE rule_key = ? AND resolved_at IS NULL "
                + "AND tenant_id IS NOT DISTINCT FROM ?", Integer.class, rule, tenant);
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void e1_equivalence_withTheLiveReaders() {
        assertThat(snapshots.run(true).ran()).isTrue();
        Map<UUID, TenantSnapshots.Row> rows = snapshots.all();
        for (Map.Entry<String, UUID> e : t.entrySet()) {
            UUID id = e.getValue();
            TenantSnapshots.Row row = rows.get(id);
            assertThat(row.error()).as(e.getKey()).isNull();
            assertThat(noAt(row.billing())).as(e.getKey())
                    .isEqualTo(noAt(TenantContext.runAs(id, () -> billing.readCore(id))));
            assertThat(noAt(row.billingUsage())).as(e.getKey())
                    .isEqualTo(noAt(TenantContext.runAs(id, () -> billing.readUsage(id))));
        }
        assertThat(rows.get(t.get("trial")).billing().subscription().state()).isEqualTo("trialing");
        BillingFacts.Core monthly = rows.get(t.get("monthly")).billing();
        assertThat(monthly.subscription().amountMinor()).isEqualTo(99_900L);
        assertThat(monthly.card()).isEqualTo(new BillingFacts.Card("Visa", "4242", "live"));
        assertThat(monthly.lastCharge().status()).isEqualTo("succeeded");
        assertThat(monthly.paidMonthLiveMinor()).isEqualTo(99_900L);
        assertThat(rows.get(t.get("yearly")).billing().subscription().amountMinor()).isEqualTo(1_199_000L);
        BillingFacts.Core failed = rows.get(t.get("failed")).billing();
        assertThat(failed.subscription().state()).isEqualTo("free");
        assertThat(failed.lastCharge().code()).isEqualTo("51");
        assertThat(failed.failed7d()).isEqualTo(1);
        assertThat(rows.get(t.get("held")).billingUsage().planHeldPieces()).isEqualTo(2);
        assertThat(rows.get(t.get("held")).billingUsage().pieces()).isEqualTo(1); // plan_held is not counted
        assertThat(rows.get(t.get("none")).billing().subscription()).isNull();
    }

    @Test
    void k1_billingRefreshedEveryRun_evenWhenTheTierIsNotDue() {
        snapshots.run(true);
        UUID none = t.get("none");
        Instant computed = snapshots.one(none).computedAt();
        pg.update("UPDATE admin_tenant_snapshot SET metrics = jsonb_set(metrics, '{billing,at}', "
                + "to_jsonb('2026-01-01T00:00:00Z'::text)) WHERE tenant_id = ?", none);
        TenantSnapshots.RunResult r = snapshots.run(false);
        assertThat(r.skipped()).isGreaterThanOrEqualTo(1);
        TenantSnapshots.Row after = snapshots.one(none);
        assertThat(after.computedAt()).isEqualTo(computed);                     // quiet: not recomputed
        assertThat(after.billingAt()).isAfter(Instant.now().minusSeconds(60));  // billing core re-read anyway
    }

    @Test
    void s1_subscriptionsPage_tilesAddUp_audited() throws Exception {
        snapshots.run(true);
        AdminHttp.Res res = http.get("/admin-api/subscriptions", adminCookie, adminIp);
        assertThat(res.status()).isEqualTo(200);
        JsonNode s = res.body().get("summary");
        assertThat(s.get("mrrMinor").asLong()).isEqualTo(99_900 + 1_199_000 / 12 + 99_900);
        assertThat(s.get("mrrTestMinor").asLong()).isZero();
        assertThat(s.get("paidThisMonthMinor").asLong()).isEqualTo(99_900);
        assertThat(s.get("failedCharges7d").asLong()).isEqualTo(1);
        assertThat(s.get("trialsEnding7d").asLong()).isEqualTo(1);
        assertThat(s.get("byPlan").get("plus").asLong()).isEqualTo(2);
        assertThat(s.get("byPlan").get("max").asLong()).isEqualTo(1);
        // Other tenants of the context (not seeded here) have no subscription: "none" and billing day count them too.
        long others = 0, othersBillingDay = 0;
        for (JsonNode r : res.body().get("merchants")) {
            if (t.containsValue(UUID.fromString(r.get("tenantId").asText()))) continue;
            others++;
            if ("2026-12-10".equals(r.path("paidStartDate").asText()) && !"exempt".equals(r.path("planSource").asText())) {
                othersBillingDay++;
            }
        }
        assertThat(s.get("byPlan").get("none").asLong()).isEqualTo(1 + others);
        assertThat(s.get("byStatus").get("active").asLong()).isEqualTo(3);
        assertThat(s.get("byStatus").get("failed_to_free").asLong()).isEqualTo(1);
        assertThat(s.get("planHeld").asLong()).isEqualTo(1);
        assertThat(s.get("billingDayMerchants").asLong()).isEqualTo(5 + othersBillingDay);
        long plans = 0;
        for (JsonNode v : s.get("byPlan")) plans += v.asLong();
        assertThat(plans).isEqualTo(6 + others);
        assertThat(res.body().get("billingDay").asText()).isEqualTo("2026-12-10");

        Map<String, JsonNode> rows = new HashMap<>();
        for (JsonNode r : res.body().get("merchants")) rows.put(r.get("tenantId").asText(), r);
        JsonNode monthly = rows.get(t.get("monthly").toString());
        assertThat(monthly.get("plan").asText()).isEqualTo("plus");
        assertThat(monthly.get("cardOnFile").asBoolean()).isTrue();
        assertThat(monthly.get("card").get("last4").asText()).isEqualTo("4242");
        assertThat(monthly.get("lastCharge").get("status").asText()).isEqualTo("succeeded");
        assertThat(monthly.get("paidStartDate").asText()).isEqualTo("2026-12-10");
        assertThat(rows.get(t.get("yearly").toString()).get("renewalOverdue").asBoolean()).isTrue();
        assertThat(rows.get(t.get("held").toString()).get("planHeld").asBoolean()).isTrue();
        assertThat(rows.get(t.get("none").toString()).get("paidStartDate").asText()).isEqualTo("2026-12-14");
        assertThat(rows.get(t.get("none").toString()).get("cardOnFile").asBoolean()).isFalse();

        List<String> a = audit("subscriptions_view");
        assertThat(a).isNotEmpty();
        JsonNode d = new ObjectMapper().readTree(a.get(a.size() - 1));
        assertThat(d.get("view").asText()).isEqualTo("subscriptions");
        Set<String> keys = new TreeSet<>();
        d.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactly("merchants", "view");
    }

    @Test
    void b1_merchantBilling_live_allowlisted_audited() throws Exception {
        UUID m = t.get("monthly");
        AdminHttp.Res res = http.get("/admin-api/merchants/" + m + "/billing", adminCookie, adminIp);
        assertThat(res.status()).isEqualTo(200);
        JsonNode b = res.body();
        assertThat(b.get("attempts")).hasSize(1);
        assertThat(b.get("attempts").get(0).get("status").asText()).isEqualTo("succeeded");
        assertThat(b.get("receipts").get(0).get("number").asText()).isEqualTo("TRC-2026-000123");
        assertThat(b.get("cards").get(0).get("last4").asText()).isEqualTo("4242");
        assertThat(b.get("paidStartDate").asText()).isEqualTo("2026-12-10");
        Map<String, JsonNode> timeline = new HashMap<>();
        for (JsonNode e : b.get("timeline")) timeline.put(e.get("type").asText(), e);
        JsonNode first = timeline.get("first_payment_succeeded").get("details");
        Set<String> keys = new TreeSet<>();
        first.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactly("amount_minor", "plan_code");
        assertThat(timeline.get("card_saved").has("details")).isFalse();

        assertThat(audit("merchant_billing_view")).anyMatch(x -> x.contains(m.toString()) && x.contains("\"found\": true"));
        UUID ghost = UUID.randomUUID();
        assertThat(http.get("/admin-api/merchants/" + ghost + "/billing", adminCookie, adminIp).status()).isEqualTo(404);
        assertThat(audit("merchant_billing_view")).anyMatch(x -> x.contains(ghost.toString()) && x.contains("\"found\": false"));
        // GET only: there is no write.
        assertThat(http.post("/admin-api/merchants/" + m + "/billing", Map.of(), adminCookie, adminIp).status())
                .isIn(404, 405);
    }

    @Test
    void p1_noSecretsOrPii_snapshotAndResponses() throws Exception {
        snapshots.run(true);
        ObjectMapper om = new ObjectMapper();
        Set<String> seen = new TreeSet<>();
        for (String text : pg.queryForList("SELECT metrics::text FROM admin_tenant_snapshot", String.class)) {
            for (String secret : SECRETS) assertThat(text).doesNotContain(secret);
            assertThat(text).doesNotContain("Billing ").doesNotContain("myshopify.com");
            Set<String> p = new TreeSet<>();
            AdminSnapshotHttpAppUserTest.paths(om.readTree(text), "", p);
            for (String x : p) if (x.startsWith("billing")) seen.add(x);
        }
        assertThat(seen).isSubsetOf(BillingSnapshotPaths.ALLOWED);
        assertThat(seen).contains("billing.card.last4", "billing.subscription.planCode", "billingUsage.planHeldPieces");

        List<String> bodies = new ArrayList<>();
        bodies.add(http.get("/admin-api/subscriptions", adminCookie, adminIp).raw());
        for (UUID id : t.values()) bodies.add(http.get("/admin-api/merchants/" + id + "/billing", adminCookie, adminIp).raw());
        for (String body : bodies) {
            for (String secret : SECRETS) assertThat(body).doesNotContain(secret);
            assertThat(body).doesNotContainIgnoringCase("merchantOrderId").doesNotContain("merchant_order_id")
                    .doesNotContainIgnoringCase("transactionId").doesNotContain("sessionUrl").doesNotContain("token");
        }
        // The Health page (its platform part carries normalised query text, so no word check there).
        String health = http.get("/admin-api/health", adminCookie, adminIp).raw();
        for (String secret : SECRETS) assertThat(health).doesNotContain(secret);
        for (String action : List.of("subscriptions_view", "merchant_billing_view")) {
            for (String d : audit(action)) {
                for (String secret : SECRETS) assertThat(d).doesNotContain(secret);
                assertThat(d).doesNotContain("Billing ");
            }
        }
    }

    @Test
    void z1_alerts_fireResolve_testFlagQuiet_staleUnknown() throws Exception {
        UUID monthly = t.get("monthly"), trial = t.get("trial"), yearly = t.get("yearly"), failed = t.get("failed");
        UUID stuck = attempt(monthly, "needs_review", "now() - interval '2 hours'", "ORDERREF-MARKER-3", null, null);
        pg.update("""
                INSERT INTO billing_notices (tenant_id, kind, notice_key, mode, send_status, send_attempts, last_send_error,
                    created_at) VALUES (?, 'trial_reminder', 'T3:2026-12-10', 'live', 'failed', 11, 'QUOTA 550 daily quota',
                    now() - interval '1 hour')""", trial);
        UUID hook = pg.queryForObject("""
                INSERT INTO billing_webhook_events (tenant_id, mode, status, transaction_id, merchant_order_id,
                    kashier_order_id, amount_minor, currency, response_code, verify_result, verified_at, received_at)
                VALUES (?, 'live', 'SUCCESS', 'TX-MARKER-9', 'ORDERREF-MARKER-9', 'kord-9', 99900, 'EGP', '00', 'mismatch',
                    now() - interval '50 minutes', now() - interval '1 hour') RETURNING id""", UUID.class, monthly);
        // A Change-card check (1 EGP, kind card_verify) opened 40 min ago with no outcome.
        UUID cardCheck = UUID.randomUUID();
        pg.update("INSERT INTO billing_charge_attempts (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, "
                + "kashier_session_id, session_url, session_expires_at, created_at) VALUES (?, ?, 'card_verify', "
                + "'ORDERREF-MARKER-CV', 100, 'live', 'pending', 'SESSION-MARKER-CV', 'https://pay.invalid/SESSION-MARKER-CV', "
                + "now() - interval '10 minutes', now() - interval '40 minutes')", cardCheck, yearly);
        int mailsBefore = mockingDetails(emailGateway).getInvocations().size();
        List<UUID> burst = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            burst.add(attempt(failed, "declined", "now() - interval '10 minutes'", "ORDERREF-MARKER-B" + i, null, "05"));
        }

        snapshots.run(true);
        alerts.run();
        assertThat(open(BillingHealthRules.CHARGE_STUCK, monthly)).isEqualTo(1);
        assertThat(open(BillingHealthRules.NOTICE_FAILED, trial)).isEqualTo(1);
        assertThat(open(BillingHealthRules.RENEWAL_NOT_ATTEMPTED, yearly)).isEqualTo(1);
        assertThat(open(BillingHealthRules.WEBHOOK_PROBLEM, null)).isEqualTo(1);
        assertThat(open(BillingHealthRules.FAILED_SPIKE, null)).isEqualTo(1);
        // The card check: its own label, never a charge (yearly has no stuck charge; failed counts unchanged).
        assertThat(open(BillingHealthRules.CARD_CHECK_STUCK, yearly)).isEqualTo(1);
        assertThat(open(BillingHealthRules.CHARGE_STUCK, yearly)).isZero();
        assertThat(mockingDetails(emailGateway).getInvocations().stream().skip(mailsBefore)
                .filter(i -> i.getMethod().getName().equals("send"))
                .map(i -> i.getArgument(1) + "\n" + i.getArgument(2)))
                .anyMatch(m -> m.contains("Card check stuck"));
        JsonNode healthBilling = http.get("/admin-api/health", adminCookie, adminIp).body().get("billing");
        boolean labelled = false;
        for (JsonNode r : healthBilling.get("rules")) {
            if (r.get("rule").asText().equals(BillingHealthRules.CARD_CHECK_STUCK)) {
                assertThat(r.get("title").asText()).isEqualTo("Card check stuck");
                assertThat(r.get("firing")).hasSize(1);
                labelled = true;
            }
        }
        assertThat(labelled).isTrue();
        BillingFacts.Core yc = snapshots.one(yearly).billing();
        assertThat(yc.cardChecksStuck()).isEqualTo(1);
        assertThat(yc.failed7d() + yc.stuck()).isZero();
        assertThat(yc.lastCharge()).isNull();
        assertThat(pg.queryForObject("SELECT details::text FROM admin_alert_state WHERE rule_key = ? AND tenant_id = ?",
                String.class, BillingHealthRules.NOTICE_FAILED, trial)).contains("trial_reminder")
                .doesNotContain("QUOTA");

        // A stale billing core: yearly's renewal is "fixed" (cancel at period end) but its facts are 11 min old →
        // unknown, the alert is kept (never resolved on old data).
        pg.update("UPDATE billing_subscriptions SET cancel_at_period_end = true, cancel_source = 'owner', "
                + "cancel_requested_at = now() WHERE tenant_id = ?",
                yearly);
        snapshots.run(true);
        pg.update("UPDATE admin_tenant_snapshot SET metrics = jsonb_set(metrics, '{billing,at}', to_jsonb(to_char((now() - "
                + "interval '11 minutes') AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'))) WHERE tenant_id = ?", yearly);
        TenantSnapshots.Row staleRow = snapshots.one(yearly);
        assertThat(staleRow.billing()).isNotNull();   // the facts are there (they say "cancelling") …
        assertThat(staleRow.billing().subscription().cancelAtPeriodEnd()).isTrue();
        assertThat(staleRow.billingAt()).isBefore(Instant.now().minusSeconds(600));   // … but 11 min old
        alerts.run();
        assertThat(open(BillingHealthRules.RENEWAL_NOT_ATTEMPTED, yearly)).isEqualTo(1);

        // Everything clears; the trial merchant is flagged Test account → its alert closes quietly.
        pg.update("UPDATE billing_charge_attempts SET status = 'declined' WHERE id = ?", stuck);
        pg.update("UPDATE billing_charge_attempts SET status = 'declined' WHERE id = ?", cardCheck);
        pg.update("UPDATE billing_webhook_events SET verify_result = 'confirmed' WHERE id = ?", hook);
        for (UUID b : burst) {
            pg.update("UPDATE billing_charge_attempts SET created_at = now() - interval '2 hours' WHERE id = ?", b);
        }
        pg.update("INSERT INTO admin_tenant_flags (tenant_id, is_test, ignore_in_health, updated_by) "
                + "VALUES (?, true, false, (SELECT id FROM admin_users WHERE email = ?))", trial, adminEmail);
        snapshots.run(true);
        alerts.run();
        assertThat(open(BillingHealthRules.CHARGE_STUCK, monthly)).isZero();
        assertThat(open(BillingHealthRules.CARD_CHECK_STUCK, yearly)).isZero();
        assertThat(open(BillingHealthRules.RENEWAL_NOT_ATTEMPTED, yearly)).isZero();
        assertThat(open(BillingHealthRules.WEBHOOK_PROBLEM, null)).isZero();
        assertThat(open(BillingHealthRules.FAILED_SPIKE, null)).isZero();
        assertThat(open(BillingHealthRules.NOTICE_FAILED, trial)).isZero();
        assertThat(pg.queryForObject("SELECT pending_notice IS NULL AND resolve_notified_at IS NULL FROM admin_alert_state "
                + "WHERE rule_key = ? AND tenant_id = ?", Boolean.class, BillingHealthRules.NOTICE_FAILED, trial)).isTrue();
        pg.update("DELETE FROM admin_tenant_flags WHERE tenant_id = ?", trial);
    }

    @Test
    void t1_timings_warm() throws Exception {
        snapshots.run(true);
        UUID m = t.get("monthly");
        http.get("/admin-api/subscriptions", adminCookie, adminIp); // warm
        http.get("/admin-api/merchants/" + m + "/billing", adminCookie, adminIp);
        List<Long> subs = new ArrayList<>(), one = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long t0 = System.nanoTime();
            assertThat(http.get("/admin-api/subscriptions", adminCookie, adminIp).status()).isEqualTo(200);
            subs.add((System.nanoTime() - t0) / 1_000_000);
            t0 = System.nanoTime();
            assertThat(http.get("/admin-api/merchants/" + m + "/billing", adminCookie, adminIp).status()).isEqualTo(200);
            one.add((System.nanoTime() - t0) / 1_000_000);
        }
        Collections.sort(subs);
        Collections.sort(one);
        System.out.println("A5a timings ms subscriptions=" + subs + " merchantBilling=" + one);
        assertThat(subs.get(2)).isLessThan(500);
        assertThat(one.get(2)).isLessThan(500);
    }
}
