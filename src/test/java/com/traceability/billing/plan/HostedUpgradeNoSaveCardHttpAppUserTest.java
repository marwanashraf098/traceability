package com.traceability.billing.plan;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.TestPostgres;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Hosted upgrades (2026-12-11) with KASHIER_SAVE_CARD_ENABLED=false — even a store with an active card pays on the
 * hosted page; nothing is saved or replaced. Whole app as app_user.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostedUpgradeNoSaveCardHttpAppUserTest extends HostedUpgradeTestBase {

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
        commonProps(r, POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), false);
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
    void n1_saveCardOff_withACard_stillHosted_paid_switches_noCardSavedOrReplaced() {
        Fixture f = midPeriod("pro", "month", 14, 16, true);
        JsonNode q = quote(f, "max", "month");
        assertThat(q.get("hosted").asBoolean()).isTrue();
        long amount = q.get("chargeMinor").asLong();
        assertThat(json(upgrade(f, "max", "month", amount)).get("status").asText()).isEqualTo("redirect");
        paid(created.get(0), true);   // even if Kashier sent a token, save card is off: nothing is kept
        reconcileJob.reconcile();
        Map<String, Object> s = sub(f);
        assertThat(s.get("plan_code")).isEqualTo("max");
        assertThat(ts(s.get("current_period_end"))).isEqualTo(f.periodEnd().toInstant());
        assertThat(pg.queryForObject("SELECT status FROM billing_payment_methods WHERE id = ?", String.class, f.pm()))
                .isEqualTo("active");
        assertThat(count("SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ?", f.tenant())).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT amount_minor FROM billing_receipts WHERE tenant_id = ?", Long.class,
                f.tenant())).isEqualTo(amount);
        verify(kashier, never()).pay(anyString(), any(), any(), anyString());
    }

    @Test
    void n2_saveCardOff_noCard_monthlyToYearly() {
        Fixture f = midPeriod("plus", "month", 10, 21, false);
        JsonNode q = quote(f, "plus", "year");
        assertThat(q.get("hosted").asBoolean()).isTrue();
        assertThat(json(upgrade(f, "plus", "year", q.get("chargeMinor").asLong())).get("status").asText())
                .isEqualTo("redirect");
        paid(created.get(0), false);
        reconcileJob.reconcile();
        assertThat(sub(f).get("interval")).isEqualTo("year");
        assertThat(sub(f).get("plan_code")).isEqualTo("plus");
    }
}
