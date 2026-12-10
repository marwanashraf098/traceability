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
 * Step 0 (2026-12-10): the existing merchants' paid start date is {@code traced.billing.paid-start-date}
 * (TRACED_BILLING_PAID_START_DATE). Set to 2026-12-14 here, EVERY reader follows it: Entitlements rule 5 (nobody Free
 * on 11 Dec; Free at 15 Dec 03:00 Cairo), the trial-end job's move, /me paidStartDay on 14 Dec with its deadline, the
 * announcement up to 13 Dec (launchDate 2026-12-14) and the signup rule max(date, signup + 14).
 *
 * Revert checks (run 2026-12-10): BillingLaunch ignoring the configured date (always 2026-12-10) → c1–c5 red; the
 * EnvironmentPostProcessor registration removed from spring.factories → c6 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaidStartDateConfigHttpAppUserTest {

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
        r.add("traced.billing.paid-start-date", () -> "2026-12-14");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    // Cairo = UTC+2 in December. D = 14 Dec 2026 (Monday).
    static final Instant DEC11_1200 = Instant.parse("2026-12-11T10:00:00Z");
    static final Instant DEC13_1200 = Instant.parse("2026-12-13T10:00:00Z");
    static final Instant D_1200 = Instant.parse("2026-12-14T10:00:00Z");
    static final Instant D1_0259 = Instant.parse("2026-12-15T00:59:00Z");
    static final Instant D1_0300 = Instant.parse("2026-12-15T01:00:00Z");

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

    @Test
    void c1_entitlements_nobodyFreeOnThe11th_freeAt15DecThreeAm() {
        paidStartDay.setEnabledForTest(false);
        T t = tenant("2026-11-01T10:00:00Z");
        for (Instant at : List.of(Instant.parse("2026-12-11T01:00:00Z"), DEC11_1200, D_1200, D1_0259)) {
            now(at);
            assertThat(effective(t).source()).as("at %s", at).isEqualTo(Entitlements.SOURCE_BEFORE_PAID_START);
        }
        now(D1_0300);
        assertThat(effective(t).source()).isEqualTo(Entitlements.SOURCE_FREE);
    }

    @Test
    void c2_job_movesOnlyFrom15DecThreeAm() {
        trialSettings.setForTest(true, false, false);
        T t = tenant("2026-11-01T10:00:00Z");
        endService.runAt(Instant.parse("2026-12-11T01:00:00Z"), "test");   // the old 10 Dec deadline
        endService.runAt(D1_0259, "test");
        assertThat(rows(t)).isZero();
        endService.runAt(D1_0300, "test");
        assertThat(pg.queryForObject("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("free");
        assertThat(pg.queryForObject("SELECT details->>'paid_start_date' FROM billing_events WHERE tenant_id = ? "
            + "AND type = 'moved_to_free_at_paid_start'", String.class, t.tenant())).isEqualTo("2026-12-14");
    }

    @Test
    void c3_banner_on14Dec_notOn11Dec_announcementBefore() {
        T t = tenant("2026-11-01T10:00:00Z");
        now(DEC11_1200);
        JsonNode on11 = me(t.tenant(), t.owner(), "owner");
        assertThat(on11.has(PaidStartDay.ME_KEY)).isFalse();
        JsonNode ann = on11.path(PaidPlansAnnouncement.ME_KEY);
        assertThat(ann.path("paidStartDate").asText()).isEqualTo("2026-12-14");
        assertThat(ann.path("launchDate").asText()).isEqualTo("2026-12-14");
        now(DEC13_1200);
        assertThat(me(t.tenant(), t.owner(), "owner").has(PaidPlansAnnouncement.ME_KEY)).isTrue();
        now(D_1200);
        JsonNode on14 = me(t.tenant(), t.owner(), "owner");
        assertThat(on14.has(PaidPlansAnnouncement.ME_KEY)).isFalse();
        JsonNode day = on14.path(PaidStartDay.ME_KEY);
        assertThat(day.path("paidStartDate").asText()).isEqualTo("2026-12-14");
        assertThat(day.path("deadline").asText()).isEqualTo("2026-12-15T01:00:00Z");
        assertThat(day.path("deadlineText").path("en").asText()).isEqualTo("tonight at 3:00 AM (Cairo time)");
        now(Instant.parse("2026-12-13T22:00:00Z"));   // 14 Dec 00:00 Cairo, 27 h left → the long form
        assertThat(me(t.tenant(), t.owner(), "owner").path(PaidStartDay.ME_KEY).path("deadlineText").path("en").asText())
            .isEqualTo("3:00 AM (Cairo time) on Tuesday 15 December");
        now(D1_0300);
        assertThat(me(t.tenant(), t.owner(), "owner").has(PaidStartDay.ME_KEY)).isFalse();
    }

    @Test
    void c4_signupRule_maxOfTheDateAndSignupPlus14() {
        assertThat(BillingLaunch.paidPlansStart()).isEqualTo(java.time.LocalDate.of(2026, 12, 14));
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-11-20T10:00:00Z")))
            .isEqualTo(java.time.LocalDate.of(2026, 12, 14));   // 20 Nov + 14 = 4 Dec → the configured 14 Dec
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-12-05T10:00:00Z")))
            .isEqualTo(java.time.LocalDate.of(2026, 12, 19));
        T late = tenant("2026-12-05T10:00:00Z");
        now(Instant.parse("2026-12-19T10:00:00Z"));
        assertThat(me(late.tenant(), late.owner(), "owner").path(PaidStartDay.ME_KEY).path("paidStartDate").asText())
            .isEqualTo("2026-12-19");
    }

    @Test
    void c5_malformedDate_stopsStartup_namingTheVariableOnly() {
        var env = new org.springframework.mock.env.MockEnvironment().withProperty(BillingLaunchConfig.PROPERTY, "14/12/2026");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> BillingLaunchConfig.apply(env))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("TRACED_BILLING_PAID_START_DATE").hasMessageNotContaining("14/12/2026");
        assertThat(BillingLaunch.paidPlansStart()).as("a refused value changes nothing")
            .isEqualTo(java.time.LocalDate.of(2026, 12, 14));
    }

    @Test
    void c6_appliedBeforeAnyBean_registeredAsEnvironmentPostProcessor() throws Exception {
        String factories = Files.readString(Path.of("src/main/resources/META-INF/spring.factories"));
        assertThat(factories).contains("com.traceability.billing.BillingLaunchConfig");
        assertThat(new BillingLaunchConfig()).isInstanceOf(org.springframework.boot.env.EnvironmentPostProcessor.class);
    }

    @Test
    void c7_defaultIs10Dec_inTheYamlAndTheCode() throws Exception {
        String yml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(yml).contains("paid-start-date: ${TRACED_BILLING_PAID_START_DATE:2026-12-10}");
        assertThat(BillingLaunch.DEFAULT_PAID_PLANS_START).isEqualTo(java.time.LocalDate.of(2026, 12, 10));
        assertThat(BillingLaunchConfig.apply(new org.springframework.mock.env.MockEnvironment()))
            .isEqualTo(java.time.LocalDate.of(2026, 12, 10));
        BillingLaunchConfig.apply(new org.springframework.mock.env.MockEnvironment()
            .withProperty(BillingLaunchConfig.PROPERTY, "2026-12-14"));   // back to this class's value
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
