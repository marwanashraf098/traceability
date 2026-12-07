package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import com.traceability.admin.billing.BillingHealthRules;
import com.traceability.admin.platform.FounderAlerts;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.billing.renewal.BillingRenewalSettings;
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
import org.springframework.boot.test.mock.mockito.SpyBean;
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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockingDetails;

/**
 * Super admin A5a — the renewal rule follows billing's OWN renewal switches (the {@link BillingRenewalSettings} bean the
 * renewal job reads — spied here, never a raw property). One overdue active subscription, three states end to end:
 * <ul>
 *   <li>renewals off ({@code KASHIER_RENEWALS_ENABLED=false}, billing's default): no alert (no row, no e-mail), no
 *       "renewal overdue" flag, Health › Billing "Renewals off — not charging"; an alert left open from before clears;</li>
 *   <li>dry run (on + dry run): the same, with "Renewals in dry run — not charging";</li>
 *   <li>charging (on, dry run off): the alert fires, the flag is shown, no info line; back to off → it clears.</li>
 * </ul>
 *
 * <p>Revert checks (2026-12-07): the gate removed from {@code BillingHealthRules.renewalOverdue(core, settings, now)};
 * the gate reduced to dry run only (off ignored); the info line removed — each red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminBillingRenewalsNotChargingHttpAppUserTest {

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
        // traced.billing.renewals.* deliberately NOT set: billing's defaults (off, dry run on); the states are stubbed.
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
    @SpyBean BillingRenewalSettings renewals;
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
        String email = "renewals-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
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

    void state(boolean enabled, boolean dryRun) {
        doReturn(enabled).when(renewals).enabled();
        doReturn(dryRun).when(renewals).dryRun();
    }

    int openRenewal() {
        return pg.queryForObject("SELECT count(*) FROM admin_alert_state WHERE rule_key = ? AND tenant_id = ? "
                + "AND resolved_at IS NULL", Integer.class, BillingHealthRules.RENEWAL_NOT_ATTEMPTED, tenant);
    }

    JsonNode billingSection() throws Exception {
        AdminHttp.Res health = http.get("/admin-api/health", cookie, ip);
        assertThat(health.status()).isEqualTo(200);
        return health.body().get("billing");
    }

    JsonNode row() throws Exception {
        for (JsonNode r : http.get("/admin-api/subscriptions", cookie, ip).body().get("merchants")) {
            if (r.get("tenantId").asText().equals(tenant.toString())) return r;
        }
        throw new AssertionError("row missing");
    }

    void notCharging(String switchText, String infoLine) throws Exception {
        snapshots.run(true);
        alerts.run();
        assertThat(openRenewal()).isZero();
        JsonNode b = billingSection();
        assertThat(b.get("switches").get("renewals").asText()).isEqualTo(switchText);
        assertThat(b.get("info")).hasSize(1);
        assertThat(b.get("info").get(0).asText()).isEqualTo(infoLine);
        for (JsonNode r : b.get("rules")) {
            if (r.get("rule").asText().equals(BillingHealthRules.RENEWAL_NOT_ATTEMPTED)) assertThat(r.get("firing")).isEmpty();
        }
        JsonNode row = row();
        assertThat(row.has("renewalOverdue")).isFalse();
        assertThat(row.get("nextRenewal")).isNotNull();
    }

    @Test
    void d1_off_dryRun_charging_off() throws Exception {
        assertThat(openRenewal()).isEqualTo(1);   // left open from before
        state(false, false);
        notCharging("off", "Renewals off — not charging");
        state(false, true);
        notCharging("off", "Renewals off — not charging");   // off wins
        state(true, true);
        notCharging("dry_run", "Renewals in dry run — not charging");
        assertThat(mockingDetails(emailGateway).getInvocations()).noneMatch(i -> i.toString().contains("Renewal"));

        state(true, false);
        snapshots.run(true);
        alerts.run();
        assertThat(openRenewal()).isEqualTo(1);
        JsonNode b = billingSection();
        assertThat(b.get("switches").get("renewals").asText()).isEqualTo("on");
        assertThat(b.get("info")).isEmpty();
        assertThat(row().get("renewalOverdue").asBoolean()).isTrue();

        state(false, true);
        alerts.run();
        assertThat(openRenewal()).isZero();
    }
}
