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
 * Billing exemption (TRACED_BILLING_EXEMPT_TENANTS, 2026-12-10) — the WHOLE app as app_user, real HTTP, billing ON
 * for every tenant (traced.billing.enabled=true) so only the exemption keeps a store out. Each test has a non-exempt
 * control in the same state.
 *
 *   x1  a row-less exempt tenant at D+1 03:00 Cairo: unlimited (source exempt, like Max); the 03:00 job writes no row
 *   x2  /me: no announcement, paid-start-day, billing, trial or plan keys for any role; billingExempt for the owner
 *   x3  /billing endpoints → 409 BILLING_EXEMPT before the body; no attempt written
 *   x4  an existing (cancelled, period ended) row: untouched by the period-end job, trial end and the keep step;
 *       nothing held, no plan-hold Shopify claim; entitlements unlimited
 *   x5  the static rule + the parse error names the variable, never the value
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingExemptHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final List<UUID> BILLED = IntStream.range(0, 40).mapToObj(i -> UUID.randomUUID()).toList();
    static final UUID EXEMPT_A = UUID.fromString("e0000000-0000-4000-8000-00000000000a");
    static final UUID EXEMPT_B = UUID.fromString("e0000000-0000-4000-8000-00000000000b");
    static final UUID EXEMPT_C = UUID.fromString("e0000000-0000-4000-8000-00000000000c");
    static final UUID EXEMPT_D = UUID.fromString("e0000000-0000-4000-8000-00000000000d");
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
        r.add("traced.billing.enabled", () -> "true");   // billing on for EVERY tenant — the exemption still wins
        r.add("traced.billing.exempt-tenants", () -> EXEMPT_A + " , " + EXEMPT_B + "," + EXEMPT_C + "," + EXEMPT_D);
        r.add("traced.billing.plan-changes.dry-run", () -> "false");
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
    @Autowired com.traceability.billing.plan.PlanChangeSettings planChangeSettings;
    @Autowired com.traceability.billing.kashier.KashierProvider kashierProvider;
    @Autowired JdbcTemplate appJdbc;
    com.traceability.billing.plan.BillingScheduledChangeJob scheduledChanges;
    @Autowired com.traceability.billing.keep.PlanKeep keep;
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
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        scheduledChanges = new com.traceability.billing.plan.BillingScheduledChangeJob(kashierProvider,
            planChangeSettings, jobScheduler, owner, appJdbc, txm);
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

    // ── x: the exemption ────────────────────────────────────────────────────────

    @Test
    void x1_rowless_exempt_unlimitedAtD1_0300_noFreeRow() {
        trialSettings.setForTest(true, false, false);   // the 03:00 move switched on (not a dry run)
        T ex = tenantWithId(EXEMPT_A, "2026-11-01T10:00:00Z");
        T control = tenant("2026-11-01T10:00:00Z");
        now(D1_0300);
        Entitlements.Effective e = effective(ex);
        assertThat(e.source()).isEqualTo(Entitlements.SOURCE_EXEMPT);
        assertThat(e.limits().pieces()).isNull();
        assertThat(e.limits().users()).isNull();
        assertThat(e.limits().locations()).isNull();
        assertThat(e.features().analytics()).isTrue();
        assertThat(e.features().bazarPos()).isTrue();
        assertThat(effective(control).source()).as("control").isEqualTo(Entitlements.SOURCE_FREE);
        endService.runAt(D1_0300, "test");
        assertThat(rows(ex)).as("no Free row for an exempt tenant").isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_events WHERE tenant_id = ?", Integer.class,
            ex.tenant())).isZero();
        assertThat(pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class,
            control.tenant())).as("control moved").isEqualTo("free");
    }

    @Test
    void x2_me_noBars_noPopup_complimentaryForOwnerOnly() {
        T ex = tenantWithId(EXEMPT_B, "2026-11-01T10:00:00Z");
        T control = tenant("2026-11-01T10:00:00Z");
        now(Instant.parse("2026-12-09T10:00:00Z"));   // the day before: the announcement
        assertThat(me(control.tenant(), control.owner(), "owner").has(PaidPlansAnnouncement.ME_KEY)).isTrue();
        assertThat(me(ex.tenant(), ex.owner(), "owner").has(PaidPlansAnnouncement.ME_KEY)).isFalse();
        now(D_1200);
        assertThat(me(control.tenant(), control.owner(), "owner").has(PaidStartDay.ME_KEY)).isTrue();
        assertThat(me(control.tenant(), control.owner(), "owner").path("billing").asBoolean()).isTrue();
        for (String role : List.of("owner", "manager", "worker")) {
            UUID user = role.equals("owner") ? ex.owner() : role.equals("manager") ? ex.manager() : ex.worker();
            JsonNode m = me(ex.tenant(), user, role);
            for (String key : List.of(PaidStartDay.ME_KEY, PaidPlansAnnouncement.ME_KEY, "billing", "billingNotice",
                    "billingTrial", "planLimitNotice", "planUsage")) {
                assertThat(m.has(key)).as("%s %s", role, key).isFalse();
            }
            assertThat(m.path("billingExempt").asBoolean()).as(role).isEqualTo(role.equals("owner"));
        }
        assertThat(me(control.tenant(), control.owner(), "owner").has("billingExempt")).isFalse();
    }

    @Test
    void x3_billingEndpoints_409_BILLING_EXEMPT() throws Exception {
        T ex = tenantWithId(EXEMPT_C, "2026-11-01T10:00:00Z");
        T control = tenant("2026-11-01T10:00:00Z");
        now(D_1200);
        for (var call : List.of(
                new Object[]{HttpMethod.GET, "/api/v1/billing", null},
                new Object[]{HttpMethod.POST, "/api/v1/billing/checkout", "{\"planCode\":\"plus\",\"interval\":\"month\"}"},
                new Object[]{HttpMethod.GET, "/api/v1/billing/checkout/current", null},
                new Object[]{HttpMethod.POST, "/api/v1/billing/upgrade", "{}"})) {
            ResponseEntity<String> r = send((HttpMethod) call[0], (String) call[1], ex.tenant(), ex.owner(), "owner",
                (String) call[2]);
            assertThat(r.getStatusCode().value()).as("%s %s", call[0], call[1]).isEqualTo(409);
            assertThat(M.readTree(r.getBody()).path("code").asText()).isEqualTo("BILLING_EXEMPT");
        }
        assertThat(send(HttpMethod.GET, "/api/v1/billing", control.tenant(), control.owner(), "owner", null)
            .getStatusCode().value()).as("control").isEqualTo(200);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ?",
            Integer.class, ex.tenant())).isZero();
    }

    @Test
    void x4_existingRow_untouched_byJobs_entitlementsUnlimited() {
        T ex = tenantWithId(EXEMPT_D, "2026-11-01T10:00:00Z");
        // a trial past its end, a cancelled active plan past its period end, a past_due one: all left as they are
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
            + "current_period_start, current_period_end, cancel_at_period_end, cancel_source, cancel_requested_at) VALUES (?, 'active', "
            + "'plus', 'month', 1, 'test', now() - interval '40 days', now() - interval '10 days', true, 'owner', now() - interval '20 days')",
            ex.tenant());
        String before = pg.queryForObject("SELECT row_to_json(s)::text FROM billing_subscriptions s WHERE tenant_id = ?",
            String.class, ex.tenant());
        T control = tenant("2026-11-01T10:00:00Z");
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
            + "current_period_start, current_period_end, cancel_at_period_end, cancel_source, cancel_requested_at) VALUES (?, 'active', "
            + "'plus', 'month', 1, 'test', now() - interval '40 days', now() - interval '10 days', true, 'owner', now() - interval '20 days')",
            control.tenant());
        scheduledChanges.runOnce();
        endService.runAt(Instant.now(), "test");
        keep.settle(ex.tenant(), "cancel", "x4", null);
        assertThat(pg.queryForObject("SELECT row_to_json(s)::text FROM billing_subscriptions s WHERE tenant_id = ?",
            String.class, ex.tenant())).isEqualTo(before);
        assertThat(pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class,
            control.tenant())).as("control ended").isEqualTo("free");
        assertThat(effective(ex).source()).isEqualTo(Entitlements.SOURCE_EXEMPT);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_keep_runs WHERE tenant_id = ?", Integer.class,
            ex.tenant())).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = ?",
            Integer.class, ex.tenant())).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'",
            Integer.class, ex.tenant())).isZero();
    }

    @Test
    void x5_rollout_parsing_and_staticRule() {
        assertThat(BillingRollout.exempt(EXEMPT_A)).isTrue();
        assertThat(BillingRollout.exempt(EXEMPT_B)).isTrue();
        assertThat(BillingRollout.exempt(UUID.randomUUID())).isFalse();
        assertThat(BillingRollout.exempt(null)).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> BillingRollout.parse("nope", "TRACED_BILLING_EXEMPT_TENANTS"))
            .hasMessageContaining("TRACED_BILLING_EXEMPT_TENANTS").hasMessageNotContaining("nope");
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
