package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.admin.billing.BillingHealthRules;
import com.traceability.admin.platform.FounderAlerts;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockingDetails;

/**
 * Super admin A5a — renewals in dry run (billing's default: {@code traced.billing.renewals.dry-run} unset = true, read
 * through billing's own {@code BillingRenewalSettings}): an active subscription whose renewal is overdue raises NO
 * {@code billing_renewal_not_attempted} alert (no row, no e-mail), Health › Billing shows the one info line, and the
 * Subscriptions row carries no "renewal overdue" flag. An alert left open from before the switch clears.
 * The "dry run off → fires" side is {@code AdminSubscriptionsHttpAppUserTest.z1} (dry-run=false) + BillingHealthRulesTest.
 *
 * <p>Revert check (2026-12-07): the dry-run gate removed from {@code BillingHealthRules.renewalOverdue(core, settings,
 * now)} → d1 red (the alert fires).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminBillingDryRunHttpAppUserTest {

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
        // traced.billing.renewals.* deliberately NOT set: billing's defaults (dry run on).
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
    @Autowired FounderAlerts alerts;
    @Autowired MockMvc mvc;

    JdbcTemplate pg;
    AdminHttp http;
    String cookie;
    final String ip = "198.51.100.96";
    final UUID tenant = UUID.randomUUID();

    @BeforeAll
    void setUp() throws Exception {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        pg.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        String email = "dryrun-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
        var keys = http.enroll(email, ip);
        cookie = http.signIn(email, keys.get(0), ip).cookie();
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, 'Dry Run Co', '2026-11-01T10:00:00Z')", tenant);
        // Active yearly, live, period ended a day ago, no renewal attempt: overdue if the rule were checked.
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode, "
                + "current_period_start, current_period_end, anchor_at) VALUES (?, 'active', 'pro', 'year', 1, 'live', "
                + "now() - interval '366 days', now() - interval '1 day', now() - interval '366 days')", tenant);
        // An alert left open from before dry run was switched on.
        pg.update("INSERT INTO admin_alert_state (rule_key, tenant_id, first_fired_at, last_seen_at, details) "
                + "VALUES (?, ?, now() - interval '1 hour', now() - interval '5 minutes', '{}'::jsonb)",
                BillingHealthRules.RENEWAL_NOT_ATTEMPTED, tenant);
    }

    @Test
    void d1_dryRun_noAlert_infoLine_noRowFlag() throws Exception {
        snapshots.run(true);
        alerts.run();
        assertThat(pg.queryForObject("SELECT count(*) FROM admin_alert_state WHERE rule_key = ? AND resolved_at IS NULL",
                Integer.class, BillingHealthRules.RENEWAL_NOT_ATTEMPTED)).isZero();
        assertThat(mockingDetails(emailGateway).getInvocations()).noneMatch(i -> i.toString().contains("Renewal"));

        AdminHttp.Res health = http.get("/admin-api/health", cookie, ip);
        assertThat(health.status()).isEqualTo(200);
        JsonNode billing = health.body().get("billing");
        assertThat(billing.get("switches").get("renewals").asText()).isEqualTo("off");   // enabled unset → off
        assertThat(billing.get("info")).hasSize(1);
        assertThat(billing.get("info").get(0).asText()).isEqualTo("Renewals in dry run — not charging");
        for (JsonNode r : billing.get("rules")) {
            if (r.get("rule").asText().equals(BillingHealthRules.RENEWAL_NOT_ATTEMPTED)) {
                assertThat(r.get("firing")).isEmpty();
            }
        }

        JsonNode subs = http.get("/admin-api/subscriptions", cookie, ip).body();
        for (JsonNode row : subs.get("merchants")) {
            if (row.get("tenantId").asText().equals(tenant.toString())) {
                assertThat(row.has("renewalOverdue")).isFalse();
                assertThat(row.get("nextRenewal")).isNotNull();
            }
        }
    }
}
