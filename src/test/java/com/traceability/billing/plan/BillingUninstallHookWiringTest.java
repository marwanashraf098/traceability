package com.traceability.billing.plan;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyImportJob;
import com.traceability.integrations.shopify.ShopifyReinstallAlerter;
import com.traceability.integrations.shopify.ShopifyWebhookProcessorJob;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeEach;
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

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Kashier S7a × Shopify 2.3.1 — billing's uninstall hook is wired ONLY to the APPLIED path of
 * {@code ShopifyWebhookProcessorJob.handleAppUninstalled} (the guarded UPDATE disconnected the store):
 * <ul>
 *   <li>u1 a late app/uninstalled (happened before the store's relink) is skipped / superseded → the hook is NEVER
 *       called; an uninstall after the relink applies → the hook is called ONCE with the row's connection type
 *       ('oauth', read before the disconnect).</li>
 *   <li>u2 a custom-app row's applied uninstall passes 'custom_app_cc' (the hook then changes nothing — l1); a repeat
 *       delivery to an already-disconnected row passes null.</li>
 * </ul>
 */
@SpringBootTest
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingUninstallHookWiringTest {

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
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ShopifyWebhookProcessorJob processorJob;

    @MockBean BillingLifecycle lifecycle;
    @MockBean EmailGateway emailGateway;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyImportJob importJob;
    @MockBean ShopifyReinstallAlerter reinstallAlerter;

    @BeforeEach
    void resetMocks() { reset(lifecycle); }

    @Test
    void u1_lateUninstall_noHook_appliedUninstall_hookOnceWithOauth() {
        UUID tenant = tenant("U1");
        String shop = "u1-shop.myshopify.com";
        UUID store = store(tenant, shop, "oauth");
        jdbc.update("UPDATE stores SET reconnected_at = now() - interval '5 minutes' WHERE id = ?", store);

        UUID late = event(tenant, shop, Instant.now().minusSeconds(600));
        processorJob.process(late, tenant);
        assertThat(status(store)).isEqualTo("connected");
        assertThat(jdbc.queryForObject("SELECT superseded_at FROM shopify_webhook_events WHERE id = ?",
                Timestamp.class, late)).as("the late uninstall was skipped").isNotNull();
        verify(lifecycle, never()).onShopUninstalled(any(), anyString(), any());

        UUID fresh = event(tenant, shop, Instant.now());
        processorJob.process(fresh, tenant);
        assertThat(status(store)).isEqualTo("disconnected");
        verify(lifecycle, times(1)).onShopUninstalled(eq(tenant), eq(shop), eq("oauth"));
        verifyNoMoreInteractions(lifecycle);
    }

    @Test
    void u2_customAppRow_passesItsType_repeatOnDisconnectedRow_passesNull() {
        UUID tenant = tenant("U2");
        String shop = "u2-shop.myshopify.com";
        UUID store = store(tenant, shop, "custom_app_cc");

        processorJob.process(event(tenant, shop, Instant.now()), tenant);
        assertThat(status(store)).isEqualTo("disconnected");
        verify(lifecycle, times(1)).onShopUninstalled(eq(tenant), eq(shop), eq("custom_app_cc"));

        processorJob.process(event(tenant, shop, Instant.now()), tenant);
        verify(lifecycle, times(1)).onShopUninstalled(eq(tenant), eq(shop), isNull());
    }

    private UUID tenant(String tag) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Uninstall hook " + tag);
        return id;
    }

    private UUID store(UUID tenant, String shop, String connectionType) {
        UUID id = UUID.randomUUID();
        boolean cc = "custom_app_cc".equals(connectionType);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, connection_type, " +
                "access_token_expires_at, client_id_encrypted, api_secret_encrypted) " +
                "VALUES (?, ?, ?, 'connected'::store_status, 'completed', ?, ?, ?, ?)",
            id, tenant, shop, connectionType, Timestamp.from(Instant.now().plusSeconds(3600)),
            cc ? "enc-client-id" : null, cc ? "enc-secret" : null);
        return id;
    }

    private UUID event(UUID tenant, String shop, Instant receivedAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO shopify_webhook_events (id, tenant_id, topic, shop_domain, webhook_id, payload_raw, received_at) " +
                "VALUES (?, ?, 'app/uninstalled', ?, ?, ?::jsonb, ?)",
            id, tenant, shop, "hook-" + id, "{\"shop_domain\":\"" + shop + "\"}", Timestamp.from(receivedAt));
        return id;
    }

    private String status(UUID store) {
        return jdbc.queryForObject("SELECT status::text FROM stores WHERE id = ?", String.class, store);
    }
}
