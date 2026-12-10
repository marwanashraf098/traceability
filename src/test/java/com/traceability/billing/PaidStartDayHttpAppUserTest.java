package com.traceability.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.EntitlementSettings;
import com.traceability.billing.trial.BillingTrialEndService;
import com.traceability.billing.trial.BillingTrialSettings;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Paid-start day (approved 2026-12-09) — the WHOLE app as app_user (RLS on, like production), real HTTP.
 * A row-less tenant created 2026-11-01 → paid start date 10 Dec 2026 → deadline Fri 11 Dec 03:00 Cairo (01:00 UTC).
 *
 *   e1  Entitlements: unlimited (before_paid_start) on D 00:00, D 23:59 and D+1 02:59 Cairo; Free at D+1 03:00
 *   e2  DST-safe: paid start 29 Apr 2027 → unlimited at 30 Apr 02:59 (EEST, 23:59 UTC), Free at 03:00 (00:00 UTC)
 *   j1  the trial-end job: nothing at D 03:00 (the old moment) nor at D+1 02:59; a Free row at D+1 03:00 — ledger
 *       moved_to_free_at_paid_start with paid_start_date = the paid start date (not the deadline's date)
 *   m1  /me.paidStartDay on D for owner (canChoosePlan) + manager; absent for a worker
 *   m2  absent: subscribed (active), trialing, Free row, billing off for the tenant, simulated-courier review tenant
 *   m3  absent before D (D−1 23:59) and from the deadline on (D+1 03:00); present D 00:00 and D+1 02:59
 *   m4  switch off → absent (and the shipped default is off) — the 03:00 move itself is NOT switched (e1 runs with it off)
 *   m5  the old announcement is absent on D (it stops at D 00:00), shown on D−1
 *   p1  the popup: on every page load (2026-12-10) — a popup_seen POST is accepted and records nothing
 *   p2  POST: worker 403, bad body 400, outside the day 404
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaidStartDayHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final List<UUID> BILLED = IntStream.range(0, 40).mapToObj(i -> UUID.randomUUID()).toList();
    static final AtomicInteger NEXT = new AtomicInteger();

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
        r.add("traced.billing.enabled", () -> "false");
        r.add("traced.billing.tenants", () -> BILLED.stream().map(UUID::toString).collect(Collectors.joining(",")));
        r.add("traced.billing.announcement-enabled", () -> "true");
        r.add("traced.billing.paid-start-day-enabled", () -> "true");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    // Cairo moments around the 10 Dec cohort's paid start day (Cairo = UTC+2 in December)
    static final Instant D_MINUS_1_2359 = Instant.parse("2026-12-09T21:59:00Z");
    static final Instant D_0000 = Instant.parse("2026-12-09T22:00:00Z");
    static final Instant D_0300 = Instant.parse("2026-12-10T01:00:00Z");
    static final Instant D_1200 = Instant.parse("2026-12-10T10:00:00Z");
    static final Instant D_2359 = Instant.parse("2026-12-10T21:59:00Z");
    static final Instant D1_0030 = Instant.parse("2026-12-10T22:30:00Z");
    static final Instant D1_0259 = Instant.parse("2026-12-11T00:59:00Z");
    static final Instant D1_0300 = Instant.parse("2026-12-11T01:00:00Z");

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired PaidStartDay paidStartDay;
    @Autowired PaidPlansAnnouncement announcement;
    @Autowired BillingTrialSettings trialSettings;
    @Autowired BillingTrialEndService endService;
    @Autowired Entitlements entitlements;
    @Autowired EntitlementSettings entitlementSettings;
    @Autowired PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;

    record T(UUID tenant, UUID owner, UUID manager, UUID worker) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void on() {
        paidStartDay.setEnabledForTest(true);
    }

    @AfterEach
    void reset() {
        paidStartDay.setEnabledForTest(true);
        trialSettings.setForTest(false, true, false);
        entitlementSettings.setForTest(false, true, false);
        Clock sys = Clock.systemUTC();
        paidStartDay.setClock(sys);
        announcement.setClock(sys);
        entitlements.setClock(sys);
    }

    void now(Instant at) {
        Clock c = Clock.fixed(at, ZoneOffset.UTC);
        paidStartDay.setClock(c);
        announcement.setClock(c);
        entitlements.setClock(c);
    }

    // ── e: Entitlements rule 5 ──────────────────────────────────────────────────

    @Test
    void e1_entitlements_unlimitedThroughTheDay_freeAtThreeAmNext() {
        paidStartDay.setEnabledForTest(false);   // the move is the rule, not behind the /me switch
        T t = tenant("2026-11-01T10:00:00Z");
        for (Instant at : List.of(D_0000, D_1200, D_2359, D1_0259)) {
            now(at);
            assertThat(effective(t).source()).as("at %s", at).isEqualTo(Entitlements.SOURCE_BEFORE_PAID_START);
        }
        now(D1_0300);
        Entitlements.Effective e = effective(t);
        assertThat(e.source()).isEqualTo(Entitlements.SOURCE_FREE);
        assertThat(e.limits().pieces()).isEqualTo(150);
    }

    @Test
    void e2_entitlements_dstSafe() {
        T t = tenant("2027-04-15T10:00:00Z");   // paid start Thu 29 Apr 2027; Egypt springs forward 30 Apr 00:00
        now(Instant.parse("2027-04-29T23:59:00Z"));   // 30 Apr 02:59 EEST
        assertThat(effective(t).source()).isEqualTo(Entitlements.SOURCE_BEFORE_PAID_START);
        now(Instant.parse("2027-04-30T00:00:00Z"));   // 30 Apr 03:00 EEST
        assertThat(effective(t).source()).isEqualTo(Entitlements.SOURCE_FREE);
    }

    // ── j: the job ──────────────────────────────────────────────────────────────

    @Test
    void j1_job_movesOnlyFromThreeAmTheDayAfter() {
        trialSettings.setForTest(true, false, false);
        T t = tenant("2026-11-01T10:00:00Z");
        endService.runAt(D_0300, "test");     // the old moment (00:00 D) has passed — must NOT move now
        endService.runAt(D1_0259, "test");
        assertThat(rows(t)).isZero();
        endService.runAt(D1_0300, "test");
        assertThat(pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("free");
        assertThat(pg.queryForObject("SELECT details->>'paid_start_date' FROM billing_events WHERE tenant_id = ? "
            + "AND type = 'moved_to_free_at_paid_start'", String.class, t.tenant())).isEqualTo("2026-12-10");
    }

    // ── m: /me ──────────────────────────────────────────────────────────────────

    @Test
    void m1_presentOnD_forOwnerAndManager_notWorker() {
        T t = tenant("2026-11-01T10:00:00Z");
        now(D_1200);
        JsonNode o = me(t.tenant(), t.owner(), "owner").path(PaidStartDay.ME_KEY);
        assertThat(o.path("paidStartDate").asText()).isEqualTo("2026-12-10");
        assertThat(o.path("deadline").asText()).isEqualTo("2026-12-11T01:00:00Z");
        assertThat(o.path("deadlineText").path("en").asText()).isEqualTo("tonight at 3:00 AM (Cairo time)");
        assertThat(o.path("deadlineText").path("ar").asText()).isEqualTo("الساعة 3:00 فجرًا الليلة (بتوقيت القاهرة)");
        assertThat(o.path("canChoosePlan").asBoolean()).isTrue();
        assertThat(o.path("showPopup").asBoolean()).isTrue();
        JsonNode m = me(t.tenant(), t.manager(), "manager").path(PaidStartDay.ME_KEY);
        assertThat(m.isObject()).isTrue();
        assertThat(m.path("canChoosePlan").asBoolean()).isFalse();
        assertThat(me(t.tenant(), t.worker(), "worker").has(PaidStartDay.ME_KEY)).isFalse();
        // early on D (more than 24 h left) → the long form
        now(D_0000);
        assertThat(me(t.tenant(), t.owner(), "owner").path(PaidStartDay.ME_KEY).path("deadlineText").path("en").asText())
            .isEqualTo("3:00 AM (Cairo time) on Friday 11 December");
    }

    @Test
    void m2_absent_subscribed_trialing_free_billingOff_review() {
        now(D_1200);
        T active = tenant("2026-11-01T10:00:00Z");
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
            + "current_period_start, current_period_end) VALUES (?, 'active', 'plus', 'month', 1, 'test', now(), "
            + "now() + interval '30 days')", active.tenant());
        T trialing = tenant("2026-11-01T10:00:00Z");
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, "
            + "trial_started_at, trial_ends_at) VALUES (?, 'trialing', 'max', 'month', 1, now(), now() + interval '3 days')",
            trialing.tenant());
        T free = tenant("2026-11-01T10:00:00Z");
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version) "
            + "VALUES (?, 'free', 'free', 'month', 1)", free.tenant());
        T off = tenantWithId(UUID.randomUUID(), "2026-11-01T10:00:00Z");   // not in TRACED_BILLING_TENANTS
        T review = tenant("2026-11-01T10:00:00Z");
        pg.update("INSERT INTO tenant_courier_simulation (tenant_id) VALUES (?)", review.tenant());
        for (T t : List.of(active, trialing, free, off, review)) {
            assertThat(me(t.tenant(), t.owner(), "owner").has(PaidStartDay.ME_KEY)).as("tenant %s", t.tenant()).isFalse();
            assertThat(me(t.tenant(), t.manager(), "manager").has(PaidStartDay.ME_KEY)).isFalse();
        }
        T control = tenant("2026-11-01T10:00:00Z");   // positive control, same moment
        assertThat(me(control.tenant(), control.owner(), "owner").has(PaidStartDay.ME_KEY)).isTrue();
    }

    @Test
    void m3_window_edges() {
        T t = tenant("2026-11-01T10:00:00Z");
        now(D_MINUS_1_2359);
        assertThat(me(t.tenant(), t.owner(), "owner").has(PaidStartDay.ME_KEY)).isFalse();
        now(D_0000);
        assertThat(me(t.tenant(), t.owner(), "owner").has(PaidStartDay.ME_KEY)).isTrue();
        now(D1_0259);
        assertThat(me(t.tenant(), t.owner(), "owner").has(PaidStartDay.ME_KEY)).isTrue();
        now(D1_0300);
        assertThat(me(t.tenant(), t.owner(), "owner").has(PaidStartDay.ME_KEY)).isFalse();
    }

    @Test
    void m4_switchOff_absent_andTheDefaultIsOff() throws Exception {
        T t = tenant("2026-11-01T10:00:00Z");
        now(D_1200);
        paidStartDay.setEnabledForTest(false);
        assertThat(me(t.tenant(), t.owner(), "owner").has(PaidStartDay.ME_KEY)).isFalse();
        assertThat(post(t.tenant(), t.owner(), "owner", "{\"action\":\"popup_seen\"}").getStatusCode().value())
            .isEqualTo(404);
        String yml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(yml).contains("paid-start-day-enabled: ${TRACED_BILLING_PAID_START_DAY_ENABLED:false}");
        assertThat(PaidStartDay.class.getConstructors()[0].getParameters()[4]
            .getAnnotation(org.springframework.beans.factory.annotation.Value.class).value())
            .isEqualTo("${traced.billing.paid-start-day-enabled:false}");
    }

    @Test
    void m5_announcement_goneOnD_shownTheDayBefore() {
        T t = tenant("2026-11-01T10:00:00Z");
        now(Instant.parse("2026-12-09T10:00:00Z"));
        JsonNode before = me(t.tenant(), t.owner(), "owner");
        assertThat(before.has(PaidPlansAnnouncement.ME_KEY)).isTrue();
        assertThat(before.has(PaidStartDay.ME_KEY)).isFalse();
        now(D_0000);
        JsonNode onD = me(t.tenant(), t.owner(), "owner");
        assertThat(onD.has(PaidPlansAnnouncement.ME_KEY)).isFalse();
        assertThat(onD.has(PaidStartDay.ME_KEY)).isTrue();
    }

    // ── p: the popup (every page load since 2026-12-10) ────────────────────────────────────────────────────────────

    @Test
    void p1_popup_everyPageLoad_closingRecordsNothing() {
        // 2026-12-10: the popup shows on every page load (the frontend keeps "closed" in memory until a reload).
        T t = tenant("2026-11-01T10:00:00Z");
        // the announcement popup was closed before D — that must not hide the paid-start-day popup
        now(Instant.parse("2026-12-05T10:00:00Z"));
        assertThat(send(HttpMethod.POST, "/api/v1/me/paid-plans-announcement", t.tenant(), t.owner(), "owner",
            "{\"action\":\"popup_seen\"}").getStatusCode().value()).isEqualTo(200);
        now(D_1200);
        assertThat(popup(t, t.owner(), "owner")).isTrue();
        String seenBefore = pg.queryForObject("SELECT popup_seen_at::text FROM paid_plans_announcement_state "
            + "WHERE tenant_id = ? AND user_id = ?", String.class, t.tenant(), t.owner());
        // An old frontend still POSTs popup_seen: accepted, records nothing, the popup stays on.
        ResponseEntity<String> r = post(t.tenant(), t.owner(), "owner", "{\"action\":\"popup_seen\"}");
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        assertThat(json(r).path("showPopup").asBoolean()).isTrue();
        assertThat(pg.queryForObject("SELECT popup_seen_at::text FROM paid_plans_announcement_state "
            + "WHERE tenant_id = ? AND user_id = ?", String.class, t.tenant(), t.owner())).isEqualTo(seenBefore);
        assertThat(popup(t, t.owner(), "owner")).as("next page load").isTrue();
        assertThat(popup(t, t.manager(), "manager")).isTrue();
        now(D_2359);
        assertThat(popup(t, t.owner(), "owner")).isTrue();
        now(D1_0030);
        assertThat(popup(t, t.owner(), "owner")).as("still before the 03:00 deadline").isTrue();
        assertThat(pg.queryForObject("SELECT count(*) FROM paid_plans_announcement_state WHERE tenant_id = ? "
            + "AND user_id = ?", Integer.class, t.tenant(), t.manager())).isZero();
    }

    @Test
    void p2_post_refusals() {
        T t = tenant("2026-11-01T10:00:00Z");
        now(D_1200);
        assertThat(post(t.tenant(), t.worker(), "worker", "{\"action\":\"popup_seen\"}").getStatusCode().value())
            .isEqualTo(403);
        assertThat(post(t.tenant(), t.owner(), "owner", "{\"action\":\"bar_dismissed\"}").getStatusCode().value())
            .isEqualTo(400);
        assertThat(post(t.tenant(), t.owner(), "owner", "{}").getStatusCode().value()).isEqualTo(400);
        now(D1_0300);
        assertThat(post(t.tenant(), t.owner(), "owner", "{\"action\":\"popup_seen\"}").getStatusCode().value())
            .isEqualTo(404);
        assertThat(pg.queryForObject("SELECT count(*) FROM paid_plans_announcement_state WHERE tenant_id = ?",
            Integer.class, t.tenant())).isZero();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    T tenant(String createdAt) {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), createdAt);
    }

    T tenantWithId(UUID tenant, String createdAt) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, ?::timestamptz)", tenant,
            "PSD " + tenant.toString().substring(0, 6), createdAt);
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (gen_random_uuid(), ?, 'Main Warehouse', true, true)", tenant);
        return new T(tenant, user(tenant, "owner"), user(tenant, "manager"), user(tenant, "worker"));
    }

    UUID user(UUID tenant, String role) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, pin_code) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true, 'x')", id, tenant, role, role + "-" + id + "@test.local",
            role);
        return id;
    }

    int rows(T t) {
        return pg.queryForObject("SELECT count(*) FROM billing_subscriptions WHERE tenant_id = ?", Integer.class,
            t.tenant());
    }

    Entitlements.Effective effective(T t) {
        TransactionTemplate tx = new TransactionTemplate(txm);
        return TenantContext.runAs(t.tenant(), () -> tx.execute(s -> entitlements.effective(t.tenant())));
    }

    boolean popup(T t, UUID user, String role) {
        return me(t.tenant(), user, role).path(PaidStartDay.ME_KEY).path("showPopup").asBoolean();
    }

    JsonNode me(UUID tenant, UUID user, String role) {
        ResponseEntity<String> res = send(HttpMethod.GET, "/api/v1/me", tenant, user, role, null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res);
    }

    ResponseEntity<String> post(UUID tenant, UUID user, String role, String body) {
        return send(HttpMethod.POST, "/api/v1/me/paid-start-day", tenant, user, role, body);
    }

    ResponseEntity<String> send(HttpMethod method, String path, UUID tenant, UUID user, String role, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(jwt.issueAccessToken(user, tenant, role));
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
