package com.traceability.billing;

import com.traceability.FlywayTestSupport;
import com.traceability.TestPostgres;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kashier billing S1 (V251) — the schema's guarantees, proven on a real Postgres with the real app_user role (no
 * BYPASSRLS). The owner connection here is postgres (superuser), used only to arrange fixtures and to prove the
 * ledger trigger refuses even the owner.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingSchemaTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static final List<String> TENANT_TABLES = List.of(
        "billing_customers", "billing_payment_methods", "billing_subscriptions", "billing_periods",
        "billing_charge_attempts", "billing_events", "billing_trial_claims");

    UUID tenantA;
    UUID tenantB;

    @BeforeAll
    void migrateAndSeed() throws Exception {
        FlywayTestSupport.configure()
            .dataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres")
            .locations("classpath:db/migration")
            .load()
            .migrate();
        tenantA = newTenant("Billing A");
        tenantB = newTenant("Billing B");
        seedOneOfEach(tenantA, "shop-a");
        seedOneOfEach(tenantB, "shop-b");
    }

    // ── P: plan catalog ─────────────────────────────────────────────────────────

    @Test
    void p1_planSeed_exactlySevenRows_minorUnits_limitsAndFeatures() throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection c = owner();
             ResultSet rs = c.createStatement().executeQuery("""
                 SELECT code, interval, version, amount_minor, currency, active::text AS active,
                        limits->>'pieces' AS pieces, limits->>'users' AS users, limits->>'locations' AS locations,
                        jsonb_typeof(limits->'pieces') AS pieces_type,
                        features->>'analytics' AS analytics, features->>'bazar_pos' AS bazar_pos,
                        features->>'returns_portal' AS returns_portal
                 FROM billing_plans ORDER BY amount_minor, interval""")) {
            while (rs.next()) {
                rows.add(String.join(" ", rs.getString("code"), rs.getString("interval"), rs.getString("version"),
                    rs.getString("amount_minor"), rs.getString("currency"), rs.getString("active"),
                    String.valueOf(rs.getString("pieces")), String.valueOf(rs.getString("users")),
                    String.valueOf(rs.getString("locations")), rs.getString("pieces_type"),
                    rs.getString("analytics"), rs.getString("bazar_pos"), rs.getString("returns_portal")));
            }
        }
        assertThat(rows).containsExactly(
            "free month 1 0 EGP true 150 1 1 number false false true",
            "plus month 1 99900 EGP true 1000 2 1 number false false true",
            "pro month 1 119900 EGP true 5000 5 3 number true true true",
            "max month 1 249900 EGP true null null null null true true true",
            "plus year 1 999000 EGP true 1000 2 1 number false false true",
            "pro year 1 1199000 EGP true 5000 5 3 number true true true",
            "max year 1 2499000 EGP true null null null null true true true");
    }

    @Test
    void p2_appUser_canReadPlans_butNeverWriteThem() throws Exception {
        assertThat(appCount(tenantA, ("SELECT count(*) FROM billing_plans"))).isEqualTo(7);
        assertRefused(tenantA, "INSERT INTO billing_plans (code, interval, version, amount_minor, limits, features) "
            + "VALUES ('plus','month',2,1,'{\"pieces\":1,\"users\":1,\"locations\":1}',"
            + "'{\"analytics\":false,\"bazar_pos\":false,\"returns_portal\":true}')");
        assertRefused(tenantA, "UPDATE billing_plans SET amount_minor = 1 WHERE code = 'plus'");
        assertRefused(tenantA, "UPDATE billing_plans SET active = false WHERE code = 'plus'");
        assertRefused(tenantA, "DELETE FROM billing_plans WHERE code = 'plus'");
    }

    @Test
    void p3_aPriceChangeIsANewVersion_neverAnUpdate_evenForTheOwner() throws Exception {
        assertThatThrownBy(() -> ownerExec("UPDATE billing_plans SET amount_minor = 1 WHERE code = 'plus' AND interval = 'month'"))
            .isInstanceOf(SQLException.class).hasMessageContaining("new version row");
        assertThatThrownBy(() -> ownerExec("DELETE FROM billing_plans WHERE code = 'max' AND interval = 'year'"))
            .isInstanceOf(SQLException.class).hasMessageContaining("never deleted");
        // only `active` may change — deactivating an old version is allowed (and put back)
        ownerExec("UPDATE billing_plans SET active = false WHERE code = 'pro' AND interval = 'year'");
        ownerExec("UPDATE billing_plans SET active = true WHERE code = 'pro' AND interval = 'year'");
        // the same (code, interval, version) twice is refused
        assertThatThrownBy(() -> ownerExec("INSERT INTO billing_plans (code, interval, version, amount_minor, limits, features) "
            + "VALUES ('plus','month',1,1,'{\"pieces\":1,\"users\":1,\"locations\":1}',"
            + "'{\"analytics\":false,\"bazar_pos\":false,\"returns_portal\":true}')"))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_plans_code_interval_version_key");
    }

    // ── R: RLS ──────────────────────────────────────────────────────────────────

    @Test
    void r1_everyTenantTable_isolatedByRls_withSameTenantPositiveControl() throws Exception {
        for (String t : TENANT_TABLES) {
            // owner sees both tenants' rows (so what A sees below is filtering, not an empty table)
            long ownA, ownB;
            try (Connection c = owner()) {
                ownA = count(c, "SELECT count(*) FROM " + t + " WHERE tenant_id = '" + tenantA + "'");
                ownB = count(c, "SELECT count(*) FROM " + t + " WHERE tenant_id = '" + tenantB + "'");
            }
            assertThat(ownA).as(t + " A fixture").isPositive();
            assertThat(ownB).as(t + " B fixture").isPositive();
            // positive control: tenant A sees every one of its own rows
            assertThat(appCount(tenantA, ("SELECT count(*) FROM " + t + " WHERE tenant_id = '" + tenantA + "'")))
                .as(t + " own rows visible").isEqualTo(ownA);
            // isolation: everything A sees is A's
            assertThat(appCount(tenantA, ("SELECT count(*) FROM " + t))).as(t + " only own rows").isEqualTo(ownA);
            assertThat(appCount(tenantA, ("SELECT count(*) FROM " + t + " WHERE tenant_id = '" + tenantB + "'")))
                .as(t + " other tenant hidden").isZero();
            // no tenant context at all: zero rows, no error
            assertThat(appCount(null, ("SELECT count(*) FROM " + t))).as(t + " no GUC").isZero();
        }
    }

    @Test
    void r2_appUserCannotWriteARowForAnotherTenant() throws Exception {
        assertRefused(tenantA, "INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES ('"
            + tenantB + "', 'live', 'cust-cross')");
        assertRefused(tenantA, "INSERT INTO billing_events (tenant_id, type, actor_type) VALUES ('"
            + tenantB + "', 'x', 'system')");
        assertRefused(tenantA, "INSERT INTO billing_trial_claims (shop_domain, tenant_id) VALUES ('cross.myshopify.com', '"
            + tenantB + "')");
    }

    @Test
    void r3_aChildRowCannotPointAtAnotherTenantsSubscriptionOrPeriod() throws Exception {
        UUID subB = id("SELECT id FROM billing_subscriptions WHERE tenant_id = '" + tenantB + "'");
        UUID periodB = id("SELECT id FROM billing_periods WHERE tenant_id = '" + tenantB + "'");
        assertThatThrownBy(() -> ownerExec("INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, "
            + "plan_code, interval, plan_version, amount_minor) VALUES ('" + tenantA + "', '" + subB
            + "', now() + interval '400 days', now() + interval '430 days', 'plus', 'month', 1, 99900)"))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_periods_subscription_fk");
        assertThatThrownBy(() -> ownerExec("INSERT INTO billing_charge_attempts (tenant_id, period_id, kind, merchant_order_id, "
            + "amount_minor, mode) VALUES ('" + tenantA + "', '" + periodB + "', 'renewal', 'cross-ref', 99900, 'live')"))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_charge_attempts_period_fk");
    }

    // ── U: charge-attempt uniques ───────────────────────────────────────────────

    @Test
    void u1_secondInFlightAttemptForAPeriod_refused() throws Exception {
        UUID period = newPeriod(tenantA, 1);
        asAppExec(tenantA, attemptSql(tenantA, period, "u1-a", "pending"));
        for (String status : List.of("pending", "failed_ambiguous", "needs_review")) {
            assertThatThrownBy(() -> asAppExec(tenantA, attemptSql(tenantA, period, "u1-" + status, status)))
                .as(status).isInstanceOf(SQLException.class).hasMessageContaining("billing_charge_attempts_one_in_flight");
        }
        // finished attempts don't block: a declined one, then a fresh attempt once the first settles
        asAppExec(tenantA, attemptSql(tenantA, period, "u1-declined", "declined"));
        asAppExec(tenantA, "UPDATE billing_charge_attempts SET status = 'failed' WHERE merchant_order_id = 'u1-a'");
        asAppExec(tenantA, attemptSql(tenantA, period, "u1-b", "pending"));
    }

    @Test
    void u2_secondSucceededAttemptForAPeriod_refused() throws Exception {
        UUID period = newPeriod(tenantA, 2);
        asAppExec(tenantA, attemptSql(tenantA, period, "u2-a", "succeeded"));
        assertThatThrownBy(() -> asAppExec(tenantA, attemptSql(tenantA, period, "u2-b", "succeeded")))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_charge_attempts_one_succeeded");
    }

    @Test
    void u3_merchantOrderIdReuse_refused_evenAcrossTenants() throws Exception {
        UUID periodA = newPeriod(tenantA, 3);
        UUID periodB = newPeriod(tenantB, 3);
        asAppExec(tenantA, attemptSql(tenantA, periodA, "u3-same-ref", "declined"));
        assertThatThrownBy(() -> asAppExec(tenantA, attemptSql(tenantA, periodA, "u3-same-ref", "queued")))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_charge_attempts_merchant_order_key");
        assertThatThrownBy(() -> asAppExec(tenantB, attemptSql(tenantB, periodB, "u3-same-ref", "queued")))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_charge_attempts_merchant_order_key");
    }

    @Test
    void u4_appUserCannotDeleteAnAttempt_andRenewalNeedsAPeriod() throws Exception {
        assertRefused(tenantA, "DELETE FROM billing_charge_attempts");
        assertThatThrownBy(() -> asAppExec(tenantA, "INSERT INTO billing_charge_attempts (tenant_id, kind, merchant_order_id, "
            + "amount_minor, mode) VALUES ('" + tenantA + "', 'renewal', 'u4-no-period', 99900, 'live')"))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_charge_attempts_period_shape");
        asAppExec(tenantA, "INSERT INTO billing_charge_attempts (tenant_id, kind, merchant_order_id, amount_minor, mode) "
            + "VALUES ('" + tenantA + "', 'card_verify', 'u4-verify', 100, 'test')");
    }

    // ── M: payment methods ──────────────────────────────────────────────────────

    @Test
    void m1_oneActivePaymentMethodPerTenantAndMode() throws Exception {
        UUID tenant = newTenant("Billing M1");
        asAppExec(tenant, pmSql(tenant, "live", "active"));
        assertThatThrownBy(() -> asAppExec(tenant, pmSql(tenant, "live", "active")))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_payment_methods_one_active");
        asAppExec(tenant, pmSql(tenant, "test", "active"));                       // other mode: fine
        asAppExec(tenant, "UPDATE billing_payment_methods SET status = 'replaced' WHERE mode = 'live'");
        asAppExec(tenant, pmSql(tenant, "live", "active"));                       // after replacing: fine
        UUID other = newTenant("Billing M1 other");
        asAppExec(other, pmSql(other, "live", "active"));                         // another tenant: fine
        assertRefused(tenant, "DELETE FROM billing_payment_methods");
        assertThatThrownBy(() -> asAppExec(tenant, "INSERT INTO billing_payment_methods (tenant_id, mode, card_token_encrypted, "
            + "agreement_id_encrypted) VALUES ('" + tenant + "', 'test', 'plain-token', 'v2:x')"))
            .as("an unencrypted token is refused").isInstanceOf(SQLException.class);
    }

    // ── L: append-only ledger ───────────────────────────────────────────────────

    @Test
    void l1_billingEvents_appUserCannotUpdateOrDelete_andTheTriggerRefusesEvenTheOwner() throws Exception {
        assertRefused(tenantA, "UPDATE billing_events SET reason = 'changed'");
        assertRefused(tenantA, "DELETE FROM billing_events");
        assertRefused(tenantA, "TRUNCATE billing_events");
        assertThatThrownBy(() -> ownerExec("UPDATE billing_events SET reason = 'changed'"))
            .isInstanceOf(SQLException.class).hasMessageContaining("append-only");
        assertThatThrownBy(() -> ownerExec("DELETE FROM billing_events"))
            .isInstanceOf(SQLException.class).hasMessageContaining("append-only");
        assertThatThrownBy(() -> ownerExec("TRUNCATE billing_events CASCADE"))
            .isInstanceOf(SQLException.class).hasMessageContaining("append-only");
        // a correction is a new row: app_user may INSERT
        asAppExec(tenantA, "INSERT INTO billing_events (tenant_id, type, actor_type, reason) "
            + "VALUES ('" + tenantA + "', 'correction', 'system', 'l1')");
    }

    @Test
    void l2_noApplicationCodeUpdatesOrDeletesBillingEvents() throws IOException {
        assertThat(sourcesContaining("UPDATE BILLING_EVENTS", "DELETE FROM BILLING_EVENTS", "TRUNCATE BILLING_EVENTS"))
            .as("no UPDATE / DELETE / TRUNCATE of billing_events in application code").isEmpty();
    }

    // ── W: one writer of billing_subscriptions ──────────────────────────────────

    @Test
    void w1_onlyBillingSubscriptionWriterWritesBillingSubscriptions() throws IOException {
        assertThat(sourcesContaining("INSERT INTO BILLING_SUBSCRIPTIONS", "UPDATE BILLING_SUBSCRIPTIONS",
                "DELETE FROM BILLING_SUBSCRIPTIONS"))
            .as("billing_subscriptions is written only by BillingSubscriptionWriter")
            .allMatch(p -> p.endsWith("BillingSubscriptionWriter.java"));
        assertThat(Files.exists(Path.of("src/main/java/com/traceability/billing/BillingSubscriptionWriter.java"))).isTrue();
        assertRefused(tenantA, "DELETE FROM billing_subscriptions");
    }

    // ── T: trial claims ─────────────────────────────────────────────────────────

    @Test
    void t1_sameShopDomain_secondTenantRefused() throws Exception {
        UUID first = newTenant("Trial first");
        UUID second = newTenant("Trial second");
        asAppExec(first, "INSERT INTO billing_trial_claims (shop_domain, tenant_id) VALUES ('trial-shop.myshopify.com', '" + first + "')");
        // the second tenant can't SEE the claim (RLS) but the global key still refuses it
        assertThat(appCount(second, ("SELECT count(*) FROM billing_trial_claims WHERE shop_domain = 'trial-shop.myshopify.com'")))
            .isZero();
        assertThatThrownBy(() -> asAppExec(second, "INSERT INTO billing_trial_claims (shop_domain, tenant_id) "
            + "VALUES ('trial-shop.myshopify.com', '" + second + "')"))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_trial_claims_pkey");
        // a claim is forever, and the domain is stored normalised
        assertRefused(first, "DELETE FROM billing_trial_claims");
        assertRefused(first, "UPDATE billing_trial_claims SET tenant_id = tenant_id");
        assertThatThrownBy(() -> asAppExec(second, "INSERT INTO billing_trial_claims (shop_domain, tenant_id) "
            + "VALUES ('Trial-Shop.myshopify.com', '" + second + "')"))
            .isInstanceOf(SQLException.class).hasMessageContaining("billing_trial_claims_shop_domain_check");
    }

    // ── B: BillingRollout never on for demo / review (simulated-courier) tenants ─

    @Test
    void b1_realMerchant_listed_isOn_positiveControl() throws Exception {
        UUID real = newTenant("Billing real");
        assertThat(rolloutOn(real, false, real.toString(), real)).isTrue();
        assertThat(rolloutOn(real, true, "", real)).isTrue();
    }

    @Test
    void b2_demoTenant_isOff_whateverTheListSays() throws Exception {
        UUID demo = newTenant("Billing demo");
        ownerExec("UPDATE tenants SET is_demo = true WHERE id = '" + demo + "'");
        assertThat(rolloutOn(demo, false, demo.toString(), demo)).isFalse();
        assertThat(rolloutOn(demo, true, "", demo)).isFalse();
    }

    @Test
    void b3_reviewSimulatedCourierTenant_isOff_whateverTheListSays() throws Exception {
        UUID review = newTenant("Billing review");
        ownerExec("INSERT INTO tenant_courier_simulation (tenant_id, note) VALUES ('" + review + "', 'billing test')");
        assertThat(rolloutOn(review, false, review.toString(), review)).isFalse();
        assertThat(rolloutOn(review, true, "", review)).isFalse();
    }

    @Test
    void b4_failsClosed_withNoOrAnotherTenantContext() throws Exception {
        UUID real = newTenant("Billing closed");
        assertThat(rolloutOn(null, false, real.toString(), real)).as("no tenant context").isFalse();
        assertThat(rolloutOn(tenantB, false, real.toString(), real)).as("another tenant's context").isFalse();
    }

    /** BillingRollout.on(asked) on the app_user pool, in a transaction with app.current_tenant = context. */
    boolean rolloutOn(UUID context, boolean everyone, String list, UUID asked) throws SQLException {
        Boolean on = asApp(context, c -> {
            SingleConnectionDataSource ds = new SingleConnectionDataSource(c, true);
            return new BillingRollout(everyone, list, new JdbcTemplate(ds)).on(asked);
        });
        return on;
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    interface SqlFn<T> { T apply(Connection c) throws SQLException; }

    Connection owner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
    }

    void ownerExec(String sql) throws SQLException {
        try (Connection c = owner()) { c.createStatement().execute(sql); }
    }

    UUID id(String sql) throws SQLException {
        try (Connection c = owner(); ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return (UUID) rs.getObject(1);
        }
    }

    /** app_user in a transaction with app.current_tenant set (null = no tenant context). */
    <T> T asApp(UUID tenant, SqlFn<T> fn) throws SQLException {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_user", "testpw")) {
            c.setAutoCommit(false);
            if (tenant != null) {
                try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.current_tenant', ?, true)")) {
                    ps.setString(1, tenant.toString());
                    ps.execute();
                }
            }
            try {
                T out = fn.apply(c);
                c.commit();
                return out;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    long appCount(UUID tenant, String sql) throws SQLException {
        Long n = asApp(tenant, c -> count(c, sql));
        return n;
    }

    void asAppExec(UUID tenant, String sql) throws SQLException {
        asApp(tenant, c -> c.createStatement().execute(sql));
    }

    void assertRefused(UUID tenant, String sql) {
        assertThatThrownBy(() -> asAppExec(tenant, sql)).as(sql).isInstanceOf(SQLException.class);
    }

    static long count(Connection c, String sql) throws SQLException {
        try (ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    UUID newTenant(String name) throws SQLException {
        return id("INSERT INTO tenants (name) VALUES ('" + name + "') RETURNING id");
    }

    void seedOneOfEach(UUID t, String shop) throws SQLException {
        ownerExec("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES ('" + t + "', 'live', 'cust-" + t + "')");
        ownerExec(pmSql(t, "live", "active"));
        ownerExec("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ends_at) "
            + "VALUES ('" + t + "', 'trialing', 'max', 'month', 1, now() + interval '14 days')");
        newPeriod(t, 0);
        UUID period = id("SELECT id FROM billing_periods WHERE tenant_id = '" + t + "'");
        ownerExec(attemptSql(t, period, "seed-" + t, "queued"));
        ownerExec("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type) "
            + "SELECT tenant_id, id, 'trial_started', 'system' FROM billing_subscriptions WHERE tenant_id = '" + t + "'");
        ownerExec("INSERT INTO billing_trial_claims (shop_domain, tenant_id) VALUES ('" + shop + ".myshopify.com', '" + t + "')");
    }

    /** A period n months out on the tenant's subscription (owner — billing_periods is only fixture here). */
    UUID newPeriod(UUID t, int n) throws SQLException {
        return id("INSERT INTO billing_periods (tenant_id, subscription_id, period_start, period_end, plan_code, interval, "
            + "plan_version, amount_minor) SELECT tenant_id, id, date '2027-01-01' + " + n + " * interval '1 month', "
            + "date '2027-02-01' + " + n + " * interval '1 month', 'plus', 'month', 1, 99900 "
            + "FROM billing_subscriptions WHERE tenant_id = '" + t + "' RETURNING id");
    }

    static String attemptSql(UUID t, UUID period, String ref, String status) {
        return "INSERT INTO billing_charge_attempts (tenant_id, period_id, kind, merchant_order_id, amount_minor, mode, status) "
            + "VALUES ('" + t + "', '" + period + "', 'renewal', '" + ref + "', 99900, 'live', '" + status + "')";
    }

    static String pmSql(UUID t, String mode, String status) {
        return "INSERT INTO billing_payment_methods (tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4, "
            + "brand, exp_month, exp_year, status) VALUES ('" + t + "', '" + mode + "', 'v2:token', 'v2:agreement', '4242', "
            + "'VISA', 12, 2030, '" + status + "')";
    }

    static List<String> sourcesContaining(String... needles) throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            return files.filter(p -> p.toString().endsWith(".java")).filter(p -> {
                try {
                    String src = Files.readString(p).replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
                    for (String n : needles) if (src.contains(n)) return true;
                    return false;
                } catch (IOException e) { throw new RuntimeException(e); }
            }).map(Path::toString).toList();
        }
    }
}
