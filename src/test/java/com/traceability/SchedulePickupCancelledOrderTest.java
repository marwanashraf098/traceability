package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaPickupService;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Schedule pickup never books the courier for a cancelled order (ClickUp 123ru7v3m7g follow-up, 2026-11-30). Since
 * the cancel fix an awaiting_pickup order cancelled in Traced or Shopify keeps status 'awaiting_pickup' with
 * cancel_requested_at until it is unpacked (FulfillService.cancelOrder — CancelledPackedOrdersTest k1 / k2); before,
 * it went straight to 'cancelled' and the stored-status filter left it out. Same rule as the pickup scan
 * (PackedOrderService.ORDER_CANCELLED_SQL). Runs on app_user (RLS on).
 *
 *   c1  flagged (#1414 shape: live 'created' Bosta waybill, cancel_requested_at) and Shopify-cancelled (raw
 *       cancelled_at) awaiting_pickup orders are not scheduled; the unflagged control is — manifest, parcel count,
 *       COD total and the count sent to Bosta createPickup agree
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchedulePickupCancelledOrderTest {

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

    static final ZoneId    CAIRO    = ZoneId.of("Africa/Cairo");
    static final Instant   PINNED   = LocalDate.of(2026, 11, 25).atTime(10, 0).atZone(CAIRO).toInstant();   // a Wednesday
    static final LocalDate THURSDAY = LocalDate.of(2026, 11, 26);

    @Autowired JdbcTemplate      jdbc;   // postgres — fixtures only
    @Autowired EncryptionService encryptionService;
    @Autowired ObjectMapper      mapper;
    @MockBean  BostaGateway      bostaGateway;
    @MockBean  JobScheduler      jobScheduler;
    @MockBean  Clock             clock;

    BostaPickupService service;   // on app_user
    final AtomicLong seq = new AtomicLong(1_591_247_000L);

    @BeforeAll
    void appUser() {
        DataSource appDs = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        service = new BostaPickupService(new JdbcTemplate(appDs), new DataSourceTransactionManager(appDs), bostaGateway,
            encryptionService, mapper, clock);
    }

    @BeforeEach
    void stubs() {
        reset(bostaGateway);
        when(clock.instant()).thenReturn(PINNED);
        when(clock.getZone()).thenReturn(CAIRO);
        when(bostaGateway.createPickup(any(), any(), any(), any(), anyInt())).thenReturn("PU-1");
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    @Test
    void c1_cancelledAwaitingPickupOrders_areNotScheduled_controlIs() {
        UUID tenant = tenant();
        UUID store = jdbc.queryForObject("SELECT id FROM stores WHERE tenant_id = ?", UUID.class, tenant);
        UUID control = order(tenant, store, "#1600", "350.00", "{}");
        String controlTn = leg(tenant, control);
        UUID flagged = order(tenant, store, "#1414", "1180.00", "{}");
        leg(tenant, flagged);
        jdbc.update("UPDATE orders SET cancel_requested_at = now() - interval '1 day' WHERE id = ?", flagged);
        UUID shopifyCancelled = order(tenant, store, "#3290", "640.00",
            "{\"name\": \"#3290\", \"cancelled_at\": \"2026-11-24T15:19:30+02:00\", \"financial_status\": \"voided\"}");
        leg(tenant, shopifyCancelled);

        BostaPickupService.PickupManifest m = TenantContext.runAs(tenant, () -> service.schedulePickup(tenant, THURSDAY));

        assertThat(m.shipments()).extracting(BostaPickupService.ManifestLine::trackingNumber).containsExactly(controlTn);
        assertThat(m.parcelCount()).isEqualTo(1);
        assertThat(m.totalCod()).isEqualByComparingTo(new BigDecimal("350.00"));
        verify(bostaGateway).createPickup(any(), any(), any(), any(), eq(1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pickup_shipments WHERE tenant_id = ?", Integer.class, tenant))
            .isEqualTo(1);
    }

    private UUID tenant() {
        UUID tenant = UUID.randomUUID();
        String tag = "spc-" + tenant.toString().substring(0, 6);
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant " + tag);
        jdbc.update("INSERT INTO users (tenant_id, name, email, password_hash, role) VALUES (?, 'Owner', ?, 'h', 'owner')",
            tenant, tag + "@test.local");
        jdbc.update("INSERT INTO stores (tenant_id, platform, shop_domain, status) VALUES (?, 'shopify', ?, 'disconnected')",
            tenant, tag + ".myshopify.com");
        jdbc.update("INSERT INTO courier_accounts (tenant_id, provider, api_key_encrypted, webhook_secret, status, " +
            "pickup_mode, awb_format, awb_lang, pickup_business_location_id) " +
            "VALUES (?, 'bosta', ?, 'h', 'active', 'TRACED_MANAGED', 'A4', 'ar', 'loc-1')",
            tenant, encryptionService.encrypt("key-" + tag));
        return tenant;
    }

    private UUID order(UUID tenant, UUID store, String number, String cod, String raw) {
        return jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, " +
            "cod_amount, placed_at, raw) VALUES (?, ?, ?, ?, 'awaiting_pickup'::order_status, 'cod', ?, now(), ?::jsonb) RETURNING id",
            UUID.class, tenant, store, "gid://shopify/Order/" + seq.incrementAndGet(), number, new BigDecimal(cod), raw);
    }

    /** A live Bosta forward waybill: 'created', bare 10-digit tracking number, the order's COD. */
    private String leg(UUID tenant, UUID order) {
        String tn = String.valueOf(seq.incrementAndGet());
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, cod_amount, " +
            "shipment_leg) VALUES (?, ?, 'bosta', ?, 'created'::shipment_internal_state, " +
            "(SELECT cod_amount FROM orders WHERE id = ?), 'forward')", tenant, order, tn, order);
        return tn;
    }
}
