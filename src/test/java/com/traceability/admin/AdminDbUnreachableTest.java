package com.traceability.admin;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A1b review item 1 — the admin database itself unreachable (ADMIN_DB_URL points at a closed port):
 *   n1 the app context starts, the admin pool opened nothing, and admin requests (login + a cookie lookup) answer a
 *      clean 503 ADMIN_UNAVAILABLE.
 * The NOLOGIN case (right after the deploy) is {@link AdminDbUnavailableTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AdminDbUnreachableTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
    }

    /** A port nothing listens on: bound then released (no fixed port). */
    static final int CLOSED_PORT;

    static {
        try (ServerSocket s = new ServerSocket(0)) {
            CLOSED_PORT = s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add(AdminSettings.HOST, () -> AdminHttp.HOST);
        r.add(AdminSettings.ORIGIN, () -> AdminHttp.ORIGIN);
        r.add(AdminSettings.RP_ID, () -> AdminHttp.HOST);
        r.add(AdminSettings.PEPPER, () -> AdminHttp.PEPPER);
        r.add(AdminSettings.DB_URL, () -> "jdbc:postgresql://127.0.0.1:" + CLOSED_PORT + "/traceability_test");
        r.add(AdminSettings.DB_PASSWORD, () -> AdminHttp.DB_PASSWORD);
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired AdminDb adminDb;

    @Test
    void n1_appStarts_adminRequestsAre503() throws Exception {
        assertThat(adminDb.available()).isTrue();
        assertThat(adminDb.poolStarted()).as("no admin connection at startup").isFalse();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);

        AdminHttp http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
        AdminHttp.Res login = http.post("/admin-api/auth/login/password",
                Map.of("email", "nobody@founders.test", "password", AdminHttp.PASSWORD), null, "198.51.100.8");
        assertThat(login.status()).as(login.raw()).isEqualTo(503);
        assertThat(login.body().get("code").asText()).isEqualTo("ADMIN_UNAVAILABLE");

        AdminHttp.Res session = http.get("/admin-api/auth/session", AdminTokens.newToken(), null);
        assertThat(session.status()).as(session.raw()).isEqualTo(503);
        assertThat(session.body().get("code").asText()).isEqualTo("ADMIN_UNAVAILABLE");
    }
}
