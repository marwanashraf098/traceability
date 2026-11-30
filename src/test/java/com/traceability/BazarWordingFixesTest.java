package com.traceability;

import com.traceability.bazar.BazarDayService;
import com.traceability.bazar.BazarEndService;
import com.traceability.bazar.BazarException;
import com.traceability.bazar.BazarReportService;
import com.traceability.bazar.BazarSaleService;
import com.traceability.bazar.BazarService;
import com.traceability.inventory.UlidGenerator;
import com.traceability.tenancy.TenantContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bazar wording + small fixes (ClickUp 123ru7v3ayc), the two backend items. Each is RED without its fix.
 *   r11 the report's "N days aren't closed" counts only the days End event waits for (needs_close: open / changed
 *       after close, WITH money) — a day with no money isn't one; End event's own rule is unchanged
 *   l17 the sell / exchange piece lookup carries the piece's variant_id (the screens find its photo by it), in every
 *       state; nothing else in the response changes
 * Fixtures copied from BazarEndTest / BazarReturnExchangeTest (those files are not edited).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BazarWordingFixesTest {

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

    @Autowired BazarService       bazar;
    @Autowired BazarSaleService   sales;
    @Autowired BazarDayService    days;
    @Autowired BazarEndService    end;
    @Autowired BazarReportService report;
    @Autowired JdbcTemplate       jdbc;

    UUID tenantId, ownerId, workerId, mainId;
    UUID vA, vB;
    BazarSaleService.Actor owner, worker;
    int seq = 0;

    @BeforeAll
    void setup() {
        tenantId = UUID.randomUUID();
        mainId = UUID.randomUUID();
        UUID storeId = UUID.randomUUID(), shirt = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, bazar_enabled) VALUES (?, 'Bazar Wording Co', true)", tenantId);
        ownerId  = user("owner", "Owner Omar");
        workerId = user("worker", "Seller Sara");
        owner  = new BazarSaleService.Actor(ownerId, "owner");
        worker = new BazarSaleService.Actor(workerId, "worker");
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
            "VALUES (?, ?, 'shopify', 'bazar-wording.myshopify.com', 'disconnected')", storeId, tenantId);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
            "VALUES (?, ?, ?, 'PROD-BW-1', 'Linen Shirt', 'active')", shirt, tenantId, storeId);
        vA = variant(shirt, "M", "500.00");
        vB = variant(shirt, "L", "800.00");
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true)", mainId, tenantId);
    }

    @BeforeEach void ctx()   { TenantContext.set(tenantId); }
    @AfterEach  void clear() { TenantContext.clear(); }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private UUID user(String role, String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, ?, ?, 'h', ?::user_role)",
            id, tenantId, name, role + "-" + id + "@bazar-wording-test.com", role);
        return id;
    }

    private UUID variant(UUID productId, String title, String price) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, price) VALUES (?, ?, ?, ?, ?, ?::numeric)",
            id, tenantId, productId, "VAR-BW-" + title + "-" + id, title, price);
        return id;
    }

    private String piece(UUID variant) {
        String id = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 7, '0'), 'available', ?)",
            id, tenantId, variant, "PC-" + id, id, mainId);
        return id;
    }

    private String code(String pieceId) {
        return jdbc.queryForObject("SELECT short_code FROM pieces WHERE id = ?", String.class, pieceId);
    }

    private record Fixture(UUID eventId, List<String> pieces) {
        String p(int i) { return pieces.get(i); }
    }

    private Fixture live(UUID... variants) {
        Map<String, Object> ev = bazar.create(new BazarService.CreateEvent("Wording Bazar " + (++seq),
            LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3), null, "Wording Hall " + seq,
            List.of("cash", "card", "instapay"), List.of("owner", "manager", "worker"), null, null, null), ownerId);
        UUID eventId = (UUID) ev.get("id");
        List<String> pieces = new ArrayList<>();
        for (UUID v : variants) {
            String p = piece(v);
            assertThat(bazar.scanOut(eventId, "PC-" + p, ownerId, false).success()).isTrue();
            pieces.add(p);
        }
        bazar.markSent(eventId, ownerId);
        bazar.start(eventId, ownerId);
        return new Fixture(eventId, pieces);
    }

    private static String crid() { return "req-" + UUID.randomUUID(); }

    /** Moves everything of the event one Cairo day back (its start, its sales, its money rows) — BazarEndTest's. */
    private void shiftBackOneDay(Fixture f) {
        jdbc.update("UPDATE bazar_events SET started_at = started_at - interval '1 day' WHERE id = ?", f.eventId());
        jdbc.update("UPDATE bazar_sales SET sold_at = sold_at - interval '1 day', created_at = created_at - interval '1 day', " +
            "business_day = business_day - 1 WHERE event_id = ?", f.eventId());
        jdbc.update("UPDATE bazar_payments SET created_at = created_at - interval '1 day', business_day = business_day - 1 " +
            "WHERE sale_id IN (SELECT id FROM bazar_sales WHERE event_id = ?)", f.eventId());
    }

    // ── r11 ──────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void r11_daysNotClosed_countsOnlyDaysWithMoney_sameDaysEndEventWaitsFor() {
        Fixture f = live(vA, vB);
        sales.sell(f.eventId(), code(f.p(0)), crid(), "cash", worker);
        shiftBackOneDay(f);
        shiftBackOneDay(f);
        // Day 1 (two days ago): a sale, never closed. Day 2 (yesterday) and day 3 (today): no money, open.
        List<Map<String, Object>> list = (List<Map<String, Object>>) days.days(f.eventId(), owner).get("days");
        assertThat(list).hasSize(3);
        assertThat(list).extracting(d -> d.get("status")).containsOnly("open");
        assertThat(list).extracting(d -> d.get("needs_close")).containsExactly(true, false, false);

        Map<String, Object> nr = (Map<String, Object>) report.report(f.eventId(), owner).get("money_not_received");
        assertThat(nr.get("days_not_closed")).as("only the day with money still needs closing").isEqualTo(1);
        assertThat(nr.get("days_closed")).isEqualTo(0);

        // End event's own rule (unchanged): it waits for exactly that one day.
        try {
            end.end(f.eventId(), owner);
            throw new AssertionError("expected BAZAR_DAYS_NOT_CLOSED");
        } catch (BazarException e) {
            assertThat(e.code()).isEqualTo(BazarException.Code.BAZAR_DAYS_NOT_CLOSED);
            assertThat((List<Map<String, Object>>) e.details().get("days")).hasSize(1);
        }

        // sales_by_day unchanged: still every day, same keys, no needs_close key added.
        List<Map<String, Object>> byDay = (List<Map<String, Object>>) report.report(f.eventId(), owner).get("sales_by_day");
        assertThat(byDay).hasSize(3);
        assertThat(byDay.get(0).keySet())
            .containsExactly("business_day", "day_number", "sales", "revenue", "money_in", "status");
    }

    // ── l17 ──────────────────────────────────────────────────────────────────

    @Test
    void l17_lookupPiece_carriesTheVariantId_inEveryState() {
        Fixture f = live(vA, vB);
        String forSale = f.p(1), sold = f.p(0);
        sales.sell(f.eventId(), code(sold), crid(), "cash", worker);

        Map<String, Object> a = sales.lookupPiece(f.eventId(), code(forSale), worker);
        assertThat(a.get("state")).isEqualTo("for_sale");
        assertThat(a.get("variant_id")).isEqualTo(vB);
        Map<String, Object> b = sales.lookupPiece(f.eventId(), code(sold), worker);
        assertThat(b.get("state")).isEqualTo("sold");
        assertThat(b.get("variant_id")).isEqualTo(vA);
        Map<String, Object> c = sales.lookupPiece(f.eventId(), code(piece(vA)), worker);
        assertThat(c.get("state")).isEqualTo("not_here");
        assertThat(c.get("variant_id")).isEqualTo(vA);

        // Only that key was added.
        assertThat(a.keySet()).containsExactly(
            "piece_id", "piece_code", "variant_id", "product_title", "variant_title", "price", "state", "sale", "damaged");
    }
}
