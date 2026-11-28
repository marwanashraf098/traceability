package com.traceability;

import com.traceability.analytics.AnalyticsFloorOverrides;
import com.traceability.analytics.SettlementRefreshJob;
import com.traceability.integrations.bosta.BostaDelivery;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaIngestionHelper;
import com.traceability.integrations.bosta.ShipmentSettlement;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Settlement refresh order (2026-11-28, prod BROEK / Femine): deposits past their next_cashout_date were
 * read last — behind every never-read leg — and a run reads only a few legs per tenant before the shared
 * limiter runs dry, so 379 / 312 of them sat unread for a day. Fix 1: past-due deposits go before
 * never-read legs, oldest next_cashout_date first. Realistic fixtures: bare 10-digit tracking numbers,
 * settlement columns written by the real writer from a Bosta-shaped wallet.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class SettlementRefreshOrderTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
    }

    static final ZoneId CAIRO = ZoneId.of("Africa/Cairo");
    static final AtomicLong SEQ = new AtomicLong(7_300_000_000L + System.nanoTime() % 100_000_000L);

    @Autowired JdbcTemplate jdbc;
    @Autowired EncryptionService encryption;
    @Autowired AnalyticsFloorOverrides floorOverrides;
    @Autowired PlatformTransactionManager txm;

    final BostaGateway bosta = mock(BostaGateway.class);
    final BostaIngestionHelper ingestion = mock(BostaIngestionHelper.class);

    @AfterEach
    void clearContext() {
        TenantContext.clear();
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    static Instant ago(Duration d) {
        return Instant.now().minus(d);
    }

    static LocalDate today() {
        return LocalDate.now(CAIRO);
    }

    /** A bare 10-digit Bosta tracking number, as Bosta prints it. */
    static String tracking() {
        return String.valueOf(SEQ.incrementAndGet());
    }

    static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    final class T {
        final UUID id = UUID.randomUUID();
        final UUID store = UUID.randomUUID();

        T(String name) {
            jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, name);
            jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, orders_ingest_from) " +
                        "VALUES (?, ?, 'shopify', ?, 'connected', ?)",
                        store, id, "order-" + id + ".myshopify.com", ts(Instant.parse("2026-01-01T00:00:00Z")));
        }

        void bostaAccount() {
            jdbc.update("INSERT INTO courier_accounts (tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
                        "VALUES (?, 'bosta', ?, ?, 'active')", id, encryption.encrypt("k-" + id), "h-" + id);
        }

        UUID order(Instant placedAt) {
            UUID o = UUID.randomUUID();
            jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, raw) " +
                        "VALUES (?, ?, ?, ?, ?, 'delivered'::order_status, ?, '{}'::jsonb)",
                        o, id, store, "gid://shopify/Order/" + SEQ.incrementAndGet(), "#" + (SEQ.get() % 100000),
                        ts(placedAt));
            return o;
        }

        /** A delivered COD Send, delivered {@code deliveredAgo} ago; settlement columns by the real writer. */
        Leg delivered(Duration deliveredAgo, String raw) {
            UUID s = UUID.randomUUID();
            String tn = tracking();
            Instant deliveredAt = ago(deliveredAgo);
            jdbc.update("INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state, shipment_leg, raw, " +
                        "provider_state, delivered_at) VALUES (?, ?, ?, ?, 'delivered'::shipment_internal_state, 'forward', " +
                        "?::jsonb, (?::jsonb #>> '{state,code}')::int, ?)",
                        s, id, order(deliveredAt.minus(Duration.ofDays(2))), tn, raw, raw, ts(deliveredAt));
            ShipmentSettlement.apply(jdbc, s, ShipmentSettlementTest.json(raw));
            return new Leg(s, tn);
        }

        /** Delivered 3 days ago, Bosta hasn't settled it yet, never read by the refresh. */
        Leg neverRead() {
            return delivered(Duration.ofDays(3), SettlementPayloads.DELIVERED_UNSETTLED);
        }

        /** Deposited, Bosta's next_cashout_date = {@code next}, last read {@code readAgo} ago. */
        Leg pastDue(LocalDate next, Duration readAgo) {
            Leg l = delivered(Duration.ofDays(7), deposited(today().minusDays(5), next));
            jdbc.update("UPDATE shipments SET settlement_refreshed_at = ? WHERE id = ?", ts(ago(readAgo)), l.id());
            return l;
        }
    }

    record Leg(UUID id, String tn) {}

    /** A deposited COD Send (deposit = cod − fee) whose cash cycle says Bosta pays it on {@code next}. */
    static String deposited(LocalDate depositDay, LocalDate next) {
        return "{\"type\":{\"code\":10,\"value\":\"Send\"},\"state\":{\"code\":45},\"cod\":640,\"wallet\":{\"cashCycle\":{\"_id\":" +
               SEQ.incrementAndGet() + ",\"deposited_at\":\"" + depositDay.atTime(10, 0).atZone(CAIRO).toInstant() +
               "\",\"deposited_amt\":554.50,\"cod\":\"640.00\",\"bosta_fees\":\"85.50\"},\"cashout\":{\"next_cashout_date\":\"" +
               next + "T00:00:00.000Z\"}}}";
    }

    SettlementRefreshJob job(int perTenant, int perRun) {
        return new SettlementRefreshJob(
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()),
            jdbc, txm, encryption, bosta, ingestion, floorOverrides, Clock.system(CAIRO), perTenant, perRun, true);
    }

    /** Bosta answers with exactly what we hold (same state, type, wallet). */
    void bostaEchoesStored() {
        when(bosta.fetchDelivery(anyString(), anyString())).thenAnswer(inv -> {
            String tn = inv.getArgument(1);
            String raw = jdbc.queryForObject("SELECT raw::text FROM shipments WHERE tracking_number = ?", String.class, tn);
            return BostaDelivery.fromRaw(tn, ShipmentSettlementTest.json(raw));
        });
    }

    List<String> fetched() {
        List<String> tns = new ArrayList<>();
        mockingDetails(bosta).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("fetchDelivery"))
            .forEach(i -> tns.add((String) i.getArguments()[1]));
        return tns;
    }

    /** Only {@code keep} carry an active Bosta account in this class's database. */
    void onlyActive(T... keep) {
        List<UUID> ids = Arrays.stream(keep).map(t -> t.id).toList();
        jdbc.update("UPDATE courier_accounts SET status = 'disconnected' WHERE NOT (tenant_id = ANY (?))",
            (Object) ids.toArray(new UUID[0]));
    }

    // ── fix 1: past-due deposits before never-read legs ──────────────────────

    @Test
    void o1_pastDueDeposit_readBefore120NeverReadLegs() {
        T t = new T("Order-PastDueFirst");
        for (int i = 0; i < 120; i++) t.neverRead();
        Leg pastDue = t.pastDue(today().minusDays(2), Duration.ofHours(30));
        bostaEchoesStored();

        SettlementRefreshJob.RefreshResult r = job(100, 300).refreshTenant(t.id, "key");

        assertThat(r.selected()).isEqualTo(100);
        assertThat(fetched()).as("the past-due deposit is read first, inside the cap").first().isEqualTo(pastDue.tn());
        assertThat(fetched()).hasSize(100);
    }

    @Test
    void o2_amongPastDue_oldestNextCashoutDateFirst() {
        T t = new T("Order-OldestCashout");
        // Read order differs from cashout order: the newest cashout date was read longest ago.
        Leg nov1 = t.pastDue(today().minusDays(1), Duration.ofDays(4));
        Leg nov5 = t.pastDue(today().minusDays(5), Duration.ofHours(25));
        Leg nov3 = t.pastDue(today().minusDays(3), Duration.ofDays(2));
        for (int i = 0; i < 3; i++) t.neverRead();
        bostaEchoesStored();

        job(100, 300).refreshTenant(t.id, "key");

        assertThat(fetched()).hasSize(6);
        assertThat(fetched().subList(0, 3)).containsExactly(nov5.tn(), nov3.tn(), nov1.tn());
    }

    // ── fix 2: a 'none' leg waits 24 h after it finished ─────────────────────

    @Test
    void o3_noneLeg_terminal2hSkipped_terminal25hRead() {
        T t = new T("Order-NoneWaits");
        Leg fresh = t.delivered(Duration.ofHours(2), SettlementPayloads.DELIVERED_UNSETTLED);
        Leg dayOld = t.delivered(Duration.ofHours(25), SettlementPayloads.DELIVERED_UNSETTLED);
        bostaEchoesStored();

        SettlementRefreshJob.RefreshResult r = job(100, 300).refreshTenant(t.id, "key");

        assertThat(fetched()).containsExactly(dayOld.tn());
        assertThat(r.stillDue()).as("the fresh leg isn't due yet either").isZero();
        assertThat(jdbc.queryForObject("SELECT settlement_refreshed_at FROM shipments WHERE id = ?",
            Timestamp.class, fresh.id())).isNull();
    }

    @Test
    void o9_twoTenants_rotationStillAlternatesTheFirstTenant() {
        T a = new T("Order-RotA");
        T b = new T("Order-RotB");
        a.bostaAccount();
        b.bostaAccount();
        onlyActive(a, b);
        Set<String> aLegs = new HashSet<>(), bLegs = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            aLegs.add(a.pastDue(today().minusDays(2), Duration.ofDays(2)).tn());
            bLegs.add(b.pastDue(today().minusDays(2), Duration.ofDays(2)).tn());
        }
        bostaEchoesStored();
        SettlementRefreshJob job = job(2, 3);

        job.refreshAll();                       // run 1: 3 legs over both tenants, ≤ 2 per tenant
        List<String> run1 = new ArrayList<>(fetched());
        clearInvocations(bosta);
        job.refreshAll();                       // run 2: the other tenant starts
        List<String> run2 = new ArrayList<>(fetched());

        assertThat(run1).hasSize(3);
        assertThat(run2).hasSize(3);
        boolean run1StartsA = aLegs.contains(run1.get(0));
        boolean run2StartsA = aLegs.contains(run2.get(0));
        assertThat(run1StartsA).as("run 2 starts with the other tenant").isNotEqualTo(run2StartsA);
        assertThat(run1).anyMatch(aLegs::contains).anyMatch(bLegs::contains);
        assertThat(run2).anyMatch(aLegs::contains).anyMatch(bLegs::contains);
    }
}
