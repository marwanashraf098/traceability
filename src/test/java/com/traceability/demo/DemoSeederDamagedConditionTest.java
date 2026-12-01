package com.traceability.demo;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B1 decision 7 follow-up (2026-12-01): the demo reseed writes condition 'damaged' on every piece it seeds as damaged
 * (the transfer's condemned piece, the inspection-damaged pieces) and 'good' on every other — so running the condition
 * repair script and then reseeding never brings back a damaged piece with condition 'good'.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DemoSeederDamagedConditionTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("shopify.api-version",        () -> "2024-10");
        r.add("shopify.client-id",          () -> "test-client-id");
        r.add("shopify.client-secret",      () -> "test-client-secret");
        r.add("shopify.scopes",             () -> "read_products");
        r.add("shopify.webhook-base-url",   () -> "https://test.example.com");
        r.add("bosta.api-base-url",         () -> "https://app.bosta.co");
    }

    @MockBean JobScheduler                 jobScheduler;
    @MockBean ShopifyGateway               shopifyGateway;
    @MockBean ShopifyTokenProvider         tokenProvider;
    @MockBean DemoBootstrapStartupListener demoBootstrapStartupListener;

    @Autowired JdbcTemplate jdbc;
    @Autowired DemoSeeder   demoSeeder;

    @Test
    void d1_reseed_damagedPiecesHaveConditionDamaged_othersGood() {
        demoSeeder.ensureBootstrapped();
        demoSeeder.reseed();
        demoSeeder.reseed();   // a second reseed (after the repair would have run) changes nothing

        long damaged = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pieces WHERE tenant_id = ? AND status = 'damaged'", Long.class, DemoSeeder.DEMO_TENANT_ID);
        assertThat(damaged).as("the demo seeds damaged pieces").isGreaterThan(0);
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM pieces WHERE tenant_id = ? AND status = 'damaged' AND condition <> 'damaged'",
            Long.class, DemoSeeder.DEMO_TENANT_ID)).as("damaged demo pieces with condition good").isZero();
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM pieces WHERE tenant_id = ? AND status <> 'damaged' AND condition <> 'good'",
            Long.class, DemoSeeder.DEMO_TENANT_ID)).isZero();
        // The transfer's condemned piece in particular.
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM transfer_pieces tp JOIN pieces p ON p.id = tp.piece_id " +
            "WHERE tp.tenant_id = ? AND tp.outcome = 'condemned' AND p.condition = 'damaged'",
            Long.class, DemoSeeder.DEMO_TENANT_ID)).isGreaterThan(0);
    }
}
