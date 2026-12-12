package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.inventory.ExceptionService;
import com.traceability.inventory.FulfillService;
import com.traceability.inventory.PackedOrderService;
import com.traceability.inventory.RepackNeeded;
import com.traceability.inventory.ShipmentLinkService;
import com.traceability.notifications.EmailGateway;
import com.traceability.notifications.ExceptionImmediateAlertJob;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Repack needed (ClickUp 123ru7v2cc2, approved 2026-12-01) — S1, the rule.
 *   r1  size swap 36 → 38 after packing (queue mode): repack_needed alert (HIGH, condition-only, unpack link, the change by
 *       product name), the packed list's 'repack' reason + change, the banner endpoint; no shopify_edit_conflict alert.
 *   r2  item added / r3 item removed / r4 quantity up and down — each a repack with its own change text.
 *   r5  edit reverted (36 → 38 → 36, Shopify adds a new 36 line): matches by variant → nothing.
 *   r6  edit mid-pick, then the pack completes against the new lines → no repack; the old alert clears once packed.
 *   r7  two edits in a row: the change follows the latest lines; the alert key changes with the needed contents.
 *   r8  Lookup exchange replacement and Shopify-exchange shadow orders are never repack-needed.
 *   r9  an edit after the parcel left (pickup closed) → nothing, and the old alert clears.
 *   r10 waybill packing mode: same rule, same reason.
 *   r11 BRK-47705-EG regression: status says awaiting_pickup, no packed piece of it here (its piece packed for another
 *       order), waybill delivered → no alert, not on the list, not in the banner.
 *   r13 unpack → repack loop: the alert and the reason clear.
 *   r14 a worker may unpack a repack-needed order; any other packed order is 403 with nothing changed.
 *   r15 immediate email: once per mismatch; a later edit that changes what the order needs emails again.
 *   r12 lines Traced doesn't manage (a gift card; a variant with no piece that isn't stocked at the Traced location)
 *       are left out on both sides.
 *   r16 swap to a managed size with no pieces yet (stocked at the Traced location) → alert, naming the new size.
 *   r17 a line added for a managed variant with no pieces → alert (the box is missing it).
 *   r18 the old edit-conflict alert clears itself on a cancelled order.
 *   x1  app_user under RLS: the detector and the banner see only the caller's tenant (positive + negative control).
 * S2 — hand-over refusals:
 *   p1  pickup scan refuses a repack-needed parcel (REPACK_NEEDED, nothing recorded) — Bosta waybill.
 *   p2  a parcel scanned, then edited: close leaves it out (reason repack_needed), pieces stay packed — Bosta waybill.
 *   p3  the same scan refusal and close left-out on an own-courier (generic) waybill.
 *   p4  self-pickup counter hand-over: 409 REPACK_NEEDED, nothing moves; an unedited order still hands over.
 *   p5  Schedule pickup, every parcel needs a repack → 409 REPACK_NEEDED, nothing booked.
 *   p6  Schedule pickup, some need a repack and one is cancelled → the rest booked; each skipped parcel with its
 *       own reason; the message names the repack ones only, each with its Packed-list link.
 *   p7  Schedule pickup with nothing to skip: no skipped keys in the answer.
 * S3:
 *   d1  the order drawer's repackNeeded block: present only while the order needs a repack.
 * No Shopify and no Bosta call in any of them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RepackNeededTest {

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

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate     jdbc;   // postgres — fixtures only
    @Autowired JwtService       jwt;
    @Autowired FulfillService   fulfill;
    @Autowired ExceptionService exceptionService;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @MockBean  BostaGateway     bostaGateway;
    @MockBean  ShopifyGateway   shopifyGateway;
    @MockBean  JobScheduler     jobScheduler;
    @MockBean  EmailGateway     emailGateway;

    JdbcTemplate appJdbc;
    TransactionTemplate appTx;
    ExceptionService appExceptions;
    ExceptionImmediateAlertJob immediateJob;   // built by hand: the JobRunr server stays off in this class

    @BeforeAll
    void appUser() {
        TenantAwareDataSource ds = new TenantAwareDataSource(
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        appJdbc = new JdbcTemplate(ds);
        appTx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        ShipmentLinkService link = new ShipmentLinkService(appJdbc, null, null, null, null, null, null, null, null);
        appExceptions = new ExceptionService(appJdbc, Clock.systemUTC(), link);
        immediateJob = new ExceptionImmediateAlertJob(dataSource, jdbc, exceptionService, emailGateway, txm);
    }

    @BeforeEach
    void resetMocks() { reset(bostaGateway, shopifyGateway, emailGateway); }

    @AfterEach
    void clear() { TenantContext.clear(); }

    /**
     * One tenant: "Raw Denim" in sizes 36 / 38 / 40 with pieces, size 42 stocked at the Traced location in Shopify but
     * never a piece (managed), a "Gift card" stocked there too (never managed: gift card), and a "Gift wrap" variant
     * Traced neither has a piece of nor is stocked at its location (not managed).
     */
    final class Shop {
        final PackFixtures f;
        final UUID manager, worker;
        final String managerToken, workerToken;
        final UUID v36, v38, v40, v42, giftCard, giftWrap;
        Shop(String name) {
            f = new PackFixtures(jdbc, name);
            manager = f.user("Mona", "manager");
            worker = f.user("Ahmed", "worker");
            managerToken = jwt.issueAccessToken(manager, f.tenant, "manager");
            workerToken = jwt.issueAccessToken(worker, f.tenant, "worker");
            UUID denim = product("Raw Denim");
            v36 = variant(denim, "36");
            v38 = variant(denim, "38");
            v40 = variant(denim, "40");
            v42 = variant(denim, "42");
            UUID card = product("Gift card");
            jdbc.update("UPDATE products SET raw = '{\"product_type\": \"Gift Card\"}'::jsonb WHERE id = ?", card);
            giftCard = variant(card, "Default Title");
            giftWrap = variant(product("Gift wrap"), "Default Title");
            // Stock on the shelf: sizes 36 / 38 / 40 have pieces; 42, the gift card and the gift wrap never had one.
            piece(v36); piece(v38); piece(v40);
            // The Traced Main Warehouse, linked to Shopify location 9001; 42 and the gift card are stocked there.
            jdbc.update("INSERT INTO locations (tenant_id, name, is_fulfillment, shopify_location_id) " +
                        "VALUES (?, 'Traced Main', true, 'gid://shopify/Location/9001')", f.tenant);
            for (UUID v : List.of(v42, giftCard)) {
                jdbc.update("INSERT INTO variant_shopify_levels (tenant_id, variant_id, location_id, available) " +
                            "VALUES (?, ?, '9001', 3)", f.tenant, v);
            }
        }
        UUID product(String title) {
            return jdbc.queryForObject(
                "INSERT INTO products (tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'active') RETURNING id",
                UUID.class, f.tenant, f.store, "gid://shopify/Product/" + UUID.randomUUID(), title);
        }
        UUID variant(UUID product, String title) {
            return jdbc.queryForObject(
                "INSERT INTO variants (tenant_id, product_id, external_id, sku, title) VALUES (?, ?, ?, ?, ?) RETURNING id",
                UUID.class, f.tenant, product, "gid://shopify/ProductVariant/" + UUID.randomUUID(),
                "SKU-" + UUID.randomUUID().toString().substring(0, 8), title);
        }
        /** An order with one line per (variant, qty), a 'created' forward leg. */
        Order order(String number, Object... variantQty) {
            UUID id = f.order(number, 1);
            for (int i = 0; i < variantQty.length; i += 2) line(id, (UUID) variantQty[i], (Integer) variantQty[i + 1]);
            return new Order(id, f.forward(id));
        }
        UUID line(UUID orderId, UUID variant, int qty) {
            return jdbc.queryForObject(
                "INSERT INTO order_items (tenant_id, order_id, variant_id, quantity, external_id) VALUES (?, ?, ?, ?, ?) RETURNING id",
                UUID.class, f.tenant, orderId, variant, qty, "gid://shopify/LineItem/" + UUID.randomUUID());
        }
        String piece(UUID variant) { return f.piece(variant, worker); }
        void scan(Order o, String code) {
            Map<?, ?> r = call(workerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/scan", Map.of("barcode", code)).getBody();
            assertThat(r.get("success")).as("scan " + code + " → " + r).isEqualTo(true);
        }
        void complete(Order o) {
            assertThat(call(workerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/complete", Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        }
        /** Queue mode: one piece per needed unit, Complete. */
        void pack(Order o) {
            for (Map<String, Object> l : jdbc.queryForList(
                    "SELECT variant_id, quantity FROM order_items WHERE order_id = ? AND quantity > 0", o.id())) {
                for (int i = 0; i < ((Number) l.get("quantity")).intValue(); i++) scan(o, piece((UUID) l.get("variant_id")));
            }
            complete(o);
        }
        /** Shopify edit after packing, as orders/updated stores it: the line's CURRENT quantity, + the edit signal. */
        void setQty(Order o, UUID variant, int qty) {
            jdbc.update("UPDATE order_items SET quantity = ? WHERE order_id = ? AND variant_id = ?", qty, o.id(), variant);
            flag(o);
        }
        void addLine(Order o, UUID variant, int qty) {
            line(o.id(), variant, qty);
            flag(o);
        }
        void flag(Order o) {
            jdbc.update("UPDATE orders SET shopify_edit_conflict_at = COALESCE(shopify_edit_conflict_at, now()), " +
                        "shopify_edit_conflict_diff = '{}' WHERE id = ?", o.id());
        }
        ResponseEntity<Map> unpack(String token, Order o) {
            return call(token, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/unpack-order", Map.of());
        }
    }

    record Order(UUID id, String tracking) {}

    // ── r1 ────────────────────────────────────────────────────────────────────

    @Test
    void r1_sizeSwapAfterPacking_raisesRepackNeeded_withTheChangeByName_onAlertListAndBanner() {
        Shop s = new Shop("R1");
        Order o = s.order("#R1", s.v36, 1);
        s.pack(o);
        assertThat(repackAlerts(s)).isEmpty();
        assertThat(banner(s).get("count")).isEqualTo(0);

        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);

        List<Map<String, Object>> alerts = repackAlerts(s);
        assertThat(alerts).hasSize(1);
        Map<String, Object> a = alerts.get(0);
        assertThat(a.get("severity")).isEqualTo("HIGH");
        assertThat(a.get("order_number")).isEqualTo("#R1");
        assertThat(a.get("clearsWhen")).isEqualTo("ORDER_REPACKED");
        assertThat(a.get("unpackUrl")).isEqualTo("/fulfill?tab=packed&order=" + o.id() + "&unpack=1");
        assertThat((String) a.get("descriptionEn"))
            .contains("#R1").contains("Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 38 ×1");
        assertThat((String) a.get("descriptionAr")).contains("في الصندوق: Raw Denim - 36 ×1");
        assertThat(alertsOf(s, "shopify_edit_conflict")).as("no double alert").isEmpty();

        Map<String, Object> row = packedRow(s, o);
        assertThat(row.get("reason")).isEqualTo("repack");
        assertThat(((Map<?, ?>) row.get("repackChange")).get("textEn"))
            .isEqualTo("Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 38 ×1");

        Map<String, Object> b = banner(s);
        assertThat(b.get("count")).isEqualTo(1);
        @SuppressWarnings("unchecked") Map<String, Object> bo = (Map<String, Object>) ((List<?>) b.get("orders")).get(0);
        assertThat(bo.get("orderNumber")).isEqualTo("#R1");
        assertThat(bo).doesNotContainKey("signature");
        verifyNoInteractions(bostaGateway, shopifyGateway);
    }

    // ── r2 / r3 / r4 ──────────────────────────────────────────────────────────

    @Test
    void r2_itemAdded() {
        Shop s = new Shop("R2");
        Order o = s.order("#R2", s.v36, 1);
        s.pack(o);
        s.addLine(o, s.v40, 1);
        assertThat(changeText(s, o)).isEqualTo("Box has: nothing · Order now: Raw Denim - 40 ×1");
    }

    @Test
    void r3_itemRemoved() {
        Shop s = new Shop("R3");
        Order o = s.order("#R3", s.v36, 1, s.v40, 1);
        s.pack(o);
        s.setQty(o, s.v40, 0);
        assertThat(changeText(s, o)).isEqualTo("Box has: Raw Denim - 40 ×1 · Order now: nothing");
    }

    @Test
    void r4_quantityUpAndDown() {
        Shop s = new Shop("R4");
        Order up = s.order("#R4-UP", s.v36, 1);
        s.pack(up);
        s.setQty(up, s.v36, 2);
        Order down = s.order("#R4-DOWN", s.v36, 2);
        s.pack(down);
        s.setQty(down, s.v36, 1);
        assertThat(changeText(s, up)).isEqualTo("Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 36 ×2");
        assertThat(changeText(s, down)).isEqualTo("Box has: Raw Denim - 36 ×2 · Order now: Raw Denim - 36 ×1");
        assertThat(banner(s).get("count")).isEqualTo(2);
    }

    // ── r5 ────────────────────────────────────────────────────────────────────

    @Test
    void r5_editReverted_newLineSameVariant_matchesByVariant_noAlert() {
        Shop s = new Shop("R5");
        Order o = s.order("#R5", s.v36, 1);
        s.pack(o);
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        assertThat(repackAlerts(s)).hasSize(1);
        // Reverted in Shopify: the 38 line goes to 0 and a NEW 36 line is added (the original 36 line stays at 0).
        jdbc.update("UPDATE order_items SET quantity = 0 WHERE order_id = ? AND variant_id = ?", o.id(), s.v38);
        s.line(o.id(), s.v36, 1);
        assertThat(repackAlerts(s)).as("cleared by itself").isEmpty();
        assertThat(packedRow(s, o).get("reason")).isNull();
        assertThat(packedRow(s, o)).doesNotContainKey("repackChange");
        assertThat(banner(s).get("count")).isEqualTo(0);
    }

    // ── r6 ────────────────────────────────────────────────────────────────────

    @Test
    void r6_editMidPick_thenPackCompleted_noRepack_andTheOldAlertClearsOncePacked() {
        Shop s = new Shop("R6");
        Order o = s.order("#R6", s.v36, 1, s.v40, 1);
        s.scan(o, s.piece(s.v36));
        String line36 = jdbc.queryForObject("SELECT external_id FROM order_items WHERE order_id = ? AND variant_id = ?",
            String.class, o.id(), s.v36);
        // orders/updated while picking: the 36 line is removed (allocation released, alert raised), a 38 line added.
        TenantContext.runAs(s.f.tenant, () -> {
            fulfill.handleShopifyLineItemEdit(o.id(), status(o.id()), "{\"removed\":[\"" + line36 + "\"]}", List.of(line36), Map.of());
            return null;
        });
        jdbc.update("UPDATE order_items SET quantity = 0 WHERE order_id = ? AND variant_id = ?", o.id(), s.v36);
        s.line(o.id(), s.v38, 1);
        assertThat(alertsOf(s, "shopify_edit_conflict")).as("while picking: the old alert").hasSize(1);

        s.scan(o, s.piece(s.v38));
        s.scan(o, s.piece(s.v40));
        s.complete(o);
        assertThat(repackAlerts(s)).as("packed against the current lines").isEmpty();
        assertThat(alertsOf(s, "shopify_edit_conflict")).as("packed and matching: cleared").isEmpty();
        assertThat(jdbc.queryForObject("SELECT shopify_edit_conflict_at IS NOT NULL FROM orders WHERE id = ?",
            Boolean.class, o.id())).as("the columns stay as history").isTrue();
    }

    // ── r7 ────────────────────────────────────────────────────────────────────

    @Test
    void r7_twoEditsInARow_theChangeFollowsTheLatestLines_andTheKeyChanges() {
        Shop s = new Shop("R7");
        Order o = s.order("#R7", s.v36, 1);
        s.pack(o);
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        String key1 = (String) repackAlerts(s).get(0).get("subject_key");
        assertThat(key1).startsWith("repack_needed:order:" + o.id() + ":");
        assertThat((String) repackAlerts(s).get(0).get("subject_key")).as("same mismatch, same key").isEqualTo(key1);

        s.setQty(o, s.v38, 0);
        s.addLine(o, s.v40, 1);
        assertThat(changeText(s, o)).isEqualTo("Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 40 ×1");
        assertThat((String) repackAlerts(s).get(0).get("subject_key")).as("needed contents changed").isNotEqualTo(key1);
    }

    // ── r8 ────────────────────────────────────────────────────────────────────

    @Test
    void r8_lookupReplacementAndShadowOrders_areNeverRepackNeeded() {
        Shop s = new Shop("R8");
        Order lookupEx = s.order("#R8-LOOKUP", s.v36, 1);
        s.pack(lookupEx);
        UUID original = s.f.order("#R8-ORIG", 3);
        jdbc.update("INSERT INTO return_requests (tenant_id, order_id, type, status, reference, origin, replacement_order_id) " +
                    "VALUES (?, ?, 'exchange', 'approved', 'RR-REPKLX', 'lookup', ?)", s.f.tenant, original, lookupEx.id());
        s.setQty(lookupEx, s.v36, 0);
        s.addLine(lookupEx, s.v38, 1);

        // A shadow order with a packed piece whose line was then lowered (packed directly — shadows aren't edited by Shopify).
        UUID shadow = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, origin, placed_at) " +
            "VALUES (?, ?, ?, '#R8-X1', 'awaiting_pickup', 'shopify_exchange', now()) RETURNING id",
            UUID.class, s.f.tenant, s.f.store, "internal:shopify-exchange:" + UUID.randomUUID());
        UUID line = s.line(shadow, s.v36, 0);
        String pc = s.f.pieceId(s.piece(s.v36));
        jdbc.update("UPDATE pieces SET status = 'packed' WHERE id = ?", pc);
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status, allocated_by) VALUES (?, ?, ?, 'packed', ?)",
            s.f.tenant, line, pc, s.worker);

        assertThat(repackAlerts(s)).isEmpty();
        assertThat(banner(s).get("count")).isEqualTo(0);
        assertThat(packedRow(s, lookupEx).get("reason")).isNull();
    }

    // ── r9 ────────────────────────────────────────────────────────────────────

    @Test
    void r9_editAfterTheParcelLeft_nothing_andTheOldAlertClears() {
        Shop s = new Shop("R9");
        Order o = s.order("#R9", s.v36, 1);
        s.pack(o);
        link(s, o);
        UUID pickup = openPickup(s);
        assertThat(call(s.workerToken, HttpMethod.POST, "/api/v1/pickup-sessions/" + pickup + "/scans",
            Map.of("trackingNumber", o.tracking())).getBody().get("outcome")).isEqualTo("ACCEPTED");
        assertThat(call(s.workerToken, HttpMethod.POST, "/api/v1/pickup-sessions/" + pickup + "/close", Map.of())
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        assertThat(repackAlerts(s)).isEmpty();
        assertThat(alertsOf(s, "shopify_edit_conflict")).as("left custody: cleared").isEmpty();
        assertThat(banner(s).get("count")).isEqualTo(0);
    }

    // ── r10 ───────────────────────────────────────────────────────────────────

    @Test
    void r10_waybillMode_sameRule() {
        Shop s = new Shop("R10");
        jdbc.update("UPDATE tenants SET pick_pack_mode = 'waybill_scan' WHERE id = ?", s.f.tenant);
        Order o = s.order("#R10", s.v36, 1);
        String p = s.piece(s.v36);
        UUID session = UUID.fromString((String) packPost(s, "", null).get("id"));
        assertThat(packPost(s, "/" + session + "/waybill", Map.of("code", o.tracking())).get("result")).isEqualTo("opened");
        assertThat(packPost(s, "/" + session + "/orders/" + o.id() + "/scan", Map.of("code", p)).get("status"))
            .isEqualTo("completed");
        assertThat(status(o.id())).isEqualTo("awaiting_pickup");
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        assertThat(packedRow(s, o).get("reason")).isEqualTo("repack");
        assertThat(repackAlerts(s)).hasSize(1);
    }

    // ── r11 ───────────────────────────────────────────────────────────────────

    @Test
    void r11_brk47705_statusAwaitingPickup_pieceRepackedForAnotherOrder_waybillDelivered_noAlert() {
        Shop s = new Shop("R11");
        Order a = s.order("#BRK-47705-EG", s.v36, 1);
        s.pack(a);
        link(s, a);
        String pieceId = jdbc.queryForObject("SELECT a.piece_id FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id " +
            "WHERE oi.order_id = ? AND a.status = 'packed'", String.class, a.id());
        // Edited 36 → 38 in Shopify; the parcel came back, the 36 was restocked and its allocation released.
        s.setQty(a, s.v36, 0);
        s.addLine(a, s.v38, 1);
        jdbc.update("UPDATE allocations SET status = 'released' WHERE piece_id = ? AND status = 'packed'", pieceId);
        jdbc.update("UPDATE pieces SET status = 'available' WHERE id = ?", pieceId);
        // The waybill went out and was delivered (with what Traced can't tell).
        UUID leg = jdbc.queryForObject("SELECT id FROM shipments WHERE tracking_number = ?", UUID.class, a.tracking());
        jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, occurred_at) " +
                    "VALUES (?, ?, 'with_courier', now() - interval '2 days'), (?, ?, 'delivered', now() - interval '1 day')",
                    s.f.tenant, leg, s.f.tenant, leg);
        jdbc.update("UPDATE shipments SET internal_state = 'delivered' WHERE id = ?", leg);
        // The same 36 piece is packed for another order.
        Order b = s.order("#BRK-47784-EG", s.v36, 1);
        s.scan(b, jdbc.queryForObject("SELECT short_code FROM pieces WHERE id = ?", String.class, pieceId));
        s.complete(b);
        assertThat(status(a.id())).as("the stored status still says awaiting_pickup").isEqualTo("awaiting_pickup");

        assertThat(repackAlerts(s)).isEmpty();
        assertThat(packedOrderIds(s)).doesNotContain(a.id().toString()).contains(b.id().toString());
        assertThat(packedRow(s, b).get("reason")).isNull();
        assertThat(banner(s).get("count")).isEqualTo(0);
        assertThat(alertsOf(s, "shopify_edit_conflict")).as("left custody: cleared").isEmpty();
    }

    // ── r12 ───────────────────────────────────────────────────────────────────

    @Test
    void r12_untrackedLines_leftOutOnBothSides() {
        Shop s = new Shop("R12");
        Order o = s.order("#R12", s.v36, 1);
        s.pack(o);
        // Added after packing: lines Traced doesn't manage — a gift card (stocked at the Traced location, but a gift
        // card) and a gift wrap (no piece ever, not stocked at the Traced location).
        s.addLine(o, s.giftCard, 1);
        s.addLine(o, s.giftWrap, 1);
        assertThat(repackAlerts(s)).isEmpty();
        assertThat(packedRow(s, o).get("reason")).isNull();
        assertThat(banner(s).get("count")).isEqualTo(0);

        // A real change next to them is still caught, and the untracked lines never appear in it.
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        assertThat(changeText(s, o)).isEqualTo("Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 38 ×1");
    }

    // ── r16 / r17 ─────────────────────────────────────────────────────────────

    /** A swap to a managed size Traced has never had a piece of still alerts, and names the new size. */
    @Test
    void r16_swapToAManagedSizeWithNoPiecesYet_alerts() {
        Shop s = new Shop("R16");
        Order o = s.order("#R16", s.v36, 1);
        s.pack(o);
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v42, 1);
        assertThat(changeText(s, o)).isEqualTo("Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 42 ×1");
        assertThat(repackAlerts(s)).hasSize(1);
        assertThat(banner(s).get("count")).isEqualTo(1);
    }

    /** A line added for a managed variant with no pieces yet: the box is missing it. */
    @Test
    void r17_lineAddedForAManagedVariantWithNoPieces_alerts() {
        Shop s = new Shop("R17");
        Order o = s.order("#R17", s.v36, 1);
        s.pack(o);
        s.addLine(o, s.v42, 1);
        assertThat(changeText(s, o)).isEqualTo("Box has: nothing · Order now: Raw Denim - 42 ×1");
        assertThat(repackAlerts(s)).hasSize(1);
        assertThat(packedRow(s, o).get("reason")).isEqualTo("repack");
    }

    // ── r18 ───────────────────────────────────────────────────────────────────

    /** The old edit-conflict alert clears itself once the order is cancelled (BRK-48400-EG); the columns stay. */
    @Test
    void r18_editConflictAlert_clearsOnCancel() {
        Shop s = new Shop("R18");
        Order o = s.order("#R18", s.v36, 1);
        s.flag(o);
        assertThat(alertsOf(s, "shopify_edit_conflict")).hasSize(1);
        jdbc.update("UPDATE orders SET status = 'cancelled' WHERE id = ?", o.id());
        assertThat(alertsOf(s, "shopify_edit_conflict")).as("cancelled: cleared").isEmpty();
        assertThat(jdbc.queryForObject("SELECT shopify_edit_conflict_at IS NOT NULL FROM orders WHERE id = ?",
            Boolean.class, o.id())).as("history kept").isTrue();
    }

    // ── r13 ───────────────────────────────────────────────────────────────────

    @Test
    void r13_unpackThenRepack_clearsTheAlertAndTheReason() {
        Shop s = new Shop("R13");
        Order o = s.order("#R13", s.v36, 1);
        s.pack(o);
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        assertThat(repackAlerts(s)).hasSize(1);

        assertThat(s.unpack(s.managerToken, o).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(repackAlerts(s)).as("unpacked: nothing in a box").isEmpty();
        assertThat(banner(s).get("count")).isEqualTo(0);

        s.pack(o);
        assertThat(repackAlerts(s)).isEmpty();
        assertThat(packedRow(s, o).get("reason")).isNull();
        assertThat(alertsOf(s, "shopify_edit_conflict")).isEmpty();
    }

    // ── r14 ───────────────────────────────────────────────────────────────────

    @Test
    void r14_workerMayUnpackOnlyARepackNeededOrder() {
        Shop s = new Shop("R14");
        Order plain = s.order("#R14-PLAIN", s.v36, 1);
        s.pack(plain);
        ResponseEntity<Map> refused = s.unpack(s.workerToken, plain);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(status(plain.id())).as("nothing changed").isEqualTo("packed");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM piece_events WHERE order_id = ? AND event_type = 'unpacked'",
            Integer.class, plain.id())).isZero();

        Order edited = s.order("#R14-EDITED", s.v36, 1);
        s.pack(edited);
        s.setQty(edited, s.v36, 0);
        s.addLine(edited, s.v38, 1);
        ResponseEntity<Map> ok = s.unpack(s.workerToken, edited);
        assertThat(ok.getStatusCode()).as(String.valueOf(ok.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(status(edited.id())).isEqualTo("new");
        assertThat(jdbc.queryForObject("SELECT actor_user_id FROM audit_log WHERE action = 'order_unpacked' AND target_id = ?",
            UUID.class, edited.id().toString())).isEqualTo(s.worker);

        assertThat(s.unpack(s.managerToken, plain).getStatusCode()).as("owner / manager unchanged").isEqualTo(HttpStatus.OK);
    }

    // ── r15 ───────────────────────────────────────────────────────────────────

    @Test
    void r15_immediateEmail_oncePerMismatch_againWhenWhatIsNeededChanges() {
        Shop s = new Shop("R15");
        Order o = s.order("#R15-MAIL", s.v36, 1);
        s.pack(o);
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);

        immediateJob.run();
        assertThat(emailsMentioning("#R15-MAIL")).isEqualTo(1);
        immediateJob.run();
        assertThat(emailsMentioning("#R15-MAIL")).as("same mismatch: not again").isEqualTo(1);

        s.setQty(o, s.v38, 0);
        s.addLine(o, s.v40, 1);
        immediateJob.run();
        assertThat(emailsMentioning("#R15-MAIL")).as("what the order needs changed: a new email").isEqualTo(2);
    }

    // ── x1 ────────────────────────────────────────────────────────────────────

    @Test
    void x1_appUser_underRls_detectorAndBannerSeeOnlyTheCallersTenant() {
        Shop mine = new Shop("X1a");
        Shop theirs = new Shop("X1b");
        Order m = mine.order("#X1-MINE", mine.v36, 1);
        mine.pack(m);
        mine.setQty(m, mine.v36, 0);
        mine.addLine(m, mine.v38, 1);
        Order t = theirs.order("#X1-THEIRS", theirs.v36, 1);
        theirs.pack(t);
        theirs.setQty(t, theirs.v36, 0);
        theirs.addLine(t, theirs.v38, 1);

        List<String> detector = TenantContext.runAs(mine.f.tenant, () -> appTx.execute(st -> appExceptions.detectAllOpen()))
            .stream().filter(e -> "repack_needed".equals(e.get("type"))).map(e -> (String) e.get("order_number")).toList();
        assertThat(detector).as("positive control: own order").containsExactly("#X1-MINE");

        RepackNeeded.Summary banner = TenantContext.runAs(mine.f.tenant,
            () -> appTx.execute(st -> new PackedOrderService(appJdbc).repackNeeded()));
        assertThat(banner.orders()).extracting(RepackNeeded.Order::orderNumber).containsExactly("#X1-MINE");

        // Another tenant's id asked for under my context: RLS hides it.
        List<RepackNeeded.Order> cross = TenantContext.runAs(mine.f.tenant,
            () -> appTx.execute(st -> RepackNeeded.list(appJdbc, theirs.f.tenant)));
        assertThat(cross).isEmpty();
        Boolean crossOne = TenantContext.runAs(mine.f.tenant,
            () -> appTx.execute(st -> RepackNeeded.needsRepack(appJdbc, theirs.f.tenant, t.id())));
        assertThat(crossOne).isFalse();
        Boolean ownOne = TenantContext.runAs(mine.f.tenant,
            () -> appTx.execute(st -> RepackNeeded.needsRepack(appJdbc, mine.f.tenant, m.id())));
        assertThat(ownOne).as("positive control").isTrue();
    }

    // ── S2: p1–p7 ─────────────────────────────────────────────────────────────

    /** Packed + waybill linked (awaiting_pickup), then a size swap in Shopify. */
    private Order packedLinkedThenEdited(Shop s, String number) {
        Order o = s.order(number, s.v36, 1);
        s.pack(o);
        link(s, o);
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        return o;
    }

    private Object scanOutcome(Shop s, UUID pickup, String tracking) {
        return call(s.workerToken, HttpMethod.POST, "/api/v1/pickup-sessions/" + pickup + "/scans",
            Map.of("trackingNumber", tracking)).getBody().get("outcome");
    }

    private int pickupRows(UUID pickup) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pickup_shipments WHERE pickup_id = ?", Integer.class, pickup);
    }

    private String pieceStatusOf(Order o) {
        return jdbc.queryForObject("SELECT p.status::text FROM pieces p JOIN allocations a ON a.piece_id = p.id " +
            "JOIN order_items oi ON oi.id = a.order_item_id WHERE oi.order_id = ? AND a.status = 'packed' LIMIT 1",
            String.class, o.id());
    }

    @Test
    void p1_pickupScan_refusesARepackNeededParcel_bosta() {
        Shop s = new Shop("P1");
        Order o = packedLinkedThenEdited(s, "#P1");
        UUID pickup = openPickup(s);
        assertThat(scanOutcome(s, pickup, o.tracking())).isEqualTo("REPACK_NEEDED");
        assertThat(pickupRows(pickup)).as("nothing recorded").isZero();
        // Unpack + repack to the new lines → the same parcel is accepted.
        assertThat(s.unpack(s.managerToken, o).getStatusCode()).isEqualTo(HttpStatus.OK);
        s.pack(o);
        link(s, o);
        assertThat(scanOutcome(s, pickup, o.tracking())).isEqualTo("ACCEPTED");
        verifyNoInteractions(bostaGateway, shopifyGateway);
    }

    @SuppressWarnings("unchecked")
    private void assertClosedLeavingOut(Shop s, UUID pickup, Order edited, Order fine) {
        ResponseEntity<Map> close = call(s.workerToken, HttpMethod.POST, "/api/v1/pickup-sessions/" + pickup + "/close", Map.of());
        assertThat(close.getStatusCode()).as(String.valueOf(close.getBody())).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> leftOut = (List<Map<String, Object>>) close.getBody().get("leftOut");
        assertThat(leftOut).hasSize(1);
        assertThat(leftOut.get(0).get("trackingNumber")).isEqualTo(edited.tracking());
        assertThat(leftOut.get(0).get("reason")).isEqualTo("repack_needed");
        assertThat(close.getBody().get("shipmentsClosed")).isEqualTo(1);
        assertThat(pieceStatusOf(edited)).as("left out: still here, untouched").isEqualTo("awaiting_pickup");
        assertThat(pieceStatusOf(fine)).isEqualTo("with_courier");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'pickup_leg_left_out' " +
            "AND metadata ->> 'reason' = 'repack_needed' AND metadata ->> 'tracking_number' = ?", Integer.class,
            edited.tracking())).isOne();
        assertThat(repackAlerts(s)).as("still here, still needs a repack").extracting(a -> a.get("order_number"))
            .contains(jdbc.queryForObject("SELECT number FROM orders WHERE id = ?", String.class, edited.id()));
    }

    @Test
    void p2_pickupClose_leavesOutAParcelEditedAfterItsScan_bosta() {
        Shop s = new Shop("P2");
        Order edited = s.order("#P2-E", s.v36, 1);
        s.pack(edited);
        link(s, edited);
        Order fine = s.order("#P2-F", s.v40, 1);
        s.pack(fine);
        link(s, fine);
        UUID pickup = openPickup(s);
        assertThat(scanOutcome(s, pickup, edited.tracking())).isEqualTo("ACCEPTED");
        assertThat(scanOutcome(s, pickup, fine.tracking())).isEqualTo("ACCEPTED");
        s.setQty(edited, s.v36, 0);
        s.addLine(edited, s.v38, 1);
        assertClosedLeavingOut(s, pickup, edited, fine);
        verifyNoInteractions(bostaGateway, shopifyGateway);
    }

    /** The tenant ships with its own courier: its waybills are generic (carrier Aramex). */
    private void ownCourier(Shop s, Order... orders) {
        jdbc.update("UPDATE tenants SET generic_courier_enabled = true WHERE id = ?", s.f.tenant);
        for (Order o : orders) {
            jdbc.update("UPDATE shipments SET provider = 'generic', carrier_name = 'Aramex', tracking_key = tracking_number " +
                        "WHERE tracking_number = ?", o.tracking());
        }
    }

    @Test
    void p3_ownCourier_scanRefusal_andCloseLeftOut() {
        Shop s = new Shop("P3");
        Order refused = packedLinkedThenEdited(s, "#P3-R");
        Order edited = s.order("#P3-E", s.v36, 1);
        s.pack(edited);
        link(s, edited);
        Order fine = s.order("#P3-F", s.v40, 1);
        s.pack(fine);
        link(s, fine);
        ownCourier(s, refused, edited, fine);

        UUID pickup = openPickup(s);
        assertThat(scanOutcome(s, pickup, refused.tracking())).isEqualTo("REPACK_NEEDED");
        assertThat(scanOutcome(s, pickup, edited.tracking())).isEqualTo("ACCEPTED");
        assertThat(scanOutcome(s, pickup, fine.tracking())).isEqualTo("ACCEPTED");
        s.setQty(edited, s.v36, 0);
        s.addLine(edited, s.v38, 1);
        assertClosedLeavingOut(s, pickup, edited, fine);
        verifyNoInteractions(bostaGateway, shopifyGateway);
    }

    @Test
    @SuppressWarnings("unchecked")
    void p4_selfPickupCounter_refusesARepackNeededOrder() {
        Shop s = new Shop("P4");
        Order edited = s.order("#P4-E", s.v36, 1);
        Order fine = s.order("#P4-F", s.v40, 1);
        jdbc.update("UPDATE orders SET is_self_pickup = true WHERE id IN (?, ?)", edited.id(), fine.id());
        s.pack(edited);
        s.pack(fine);
        assertThat(status(edited.id())).isEqualTo("self_pickup_pending");
        s.setQty(edited, s.v36, 0);
        s.addLine(edited, s.v38, 1);

        ResponseEntity<Map> r = call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + edited.id() + "/handover", Map.of());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("REPACK_NEEDED");
        assertThat(r.getBody().get("message_en")).isEqualTo("Order changed in Shopify — unpack and repack, don't hand over.");
        assertThat((String) r.getBody().get("message_ar")).contains("Shopify");
        assertThat(status(edited.id())).as("nothing moved").isEqualTo("self_pickup_pending");
        assertThat(pieceStatusOf(edited)).isEqualTo("packed");

        assertThat(call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + fine.id() + "/handover", Map.of())
            .getStatusCode()).as("positive control").isEqualTo(HttpStatus.OK);
        assertThat(status(fine.id())).isEqualTo("delivered");
    }

    @Test
    @SuppressWarnings("unchecked")
    void p4b_selfPickupHandover_retryAfterDroppedConnection_sameAnswer_writesNothing() {
        Shop s = new Shop("P4B");
        Order o = s.order("#P4B-1", s.v40, 2);
        jdbc.update("UPDATE orders SET is_self_pickup = true WHERE id = ?", o.id());
        s.pack(o);
        assertThat(status(o.id())).isEqualTo("self_pickup_pending");

        ResponseEntity<Map> first = call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/handover", Map.of());
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) first.getBody().get("deliveredPieces")).intValue()).isEqualTo(2);
        assertThat(status(o.id())).isEqualTo("delivered");
        Integer eventsAfterFirst = jdbc.queryForObject(
            "SELECT COUNT(*) FROM piece_events WHERE order_id = ?", Integer.class, o.id());

        // The reply was lost: the counter asks again.
        ResponseEntity<Map> retry = call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/handover", Map.of());
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) retry.getBody().get("deliveredPieces")).intValue()).as("same count").isEqualTo(2);
        assertThat(retry.getBody().get("orderStatus")).isEqualTo("delivered");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM piece_events WHERE order_id = ?", Integer.class, o.id()))
            .as("no new ledger rows").isEqualTo(eventsAfterFirst);

        // A delivered order that was never a self-pickup hand-over stays 409.
        Order courier = s.order("#P4B-2", s.v40, 1);
        jdbc.update("UPDATE orders SET status = 'delivered'::order_status WHERE id = ?", courier.id());
        assertThat(call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + courier.id() + "/handover", Map.of())
            .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    /**
     * PR #20 review round 2, item 2: an order with no tracked pieces — its hand-over delivers 0 pieces, so no 'handover'
     * ledger event exists. The hand-over is still recorded (one audit_log row, pieces 0) and a retry gets the same 200
     * with 0, writing nothing again. Before the fix the retry was 409 and the counter said it wasn't recorded.
     */
    @Test
    @SuppressWarnings("unchecked")
    void p4c_selfPickupHandover_noTrackedPieces_retryGets200WithZero_writesNothingTwice() {
        Shop s = new Shop("P4C");
        Order o = s.order("#P4C-1", s.v40, 1);
        // Nothing allocated or packed: a self-pickup order whose lines Traced doesn't track.
        jdbc.update("UPDATE orders SET is_self_pickup = true, status = 'self_pickup_pending'::order_status WHERE id = ?", o.id());
        String handoverAudit = "SELECT COUNT(*) FROM audit_log WHERE action = 'self_pickup_handover' AND target_id = ?";

        ResponseEntity<Map> first = call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/handover", Map.of());
        assertThat(first.getStatusCode()).as(String.valueOf(first.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(((Number) first.getBody().get("deliveredPieces")).intValue()).isZero();
        assertThat(status(o.id())).isEqualTo("delivered");
        assertThat(jdbc.queryForObject(handoverAudit, Integer.class, o.id().toString())).as("the hand-over is recorded").isOne();
        assertThat(jdbc.queryForObject("SELECT metadata ->> 'pieces' FROM audit_log WHERE action = 'self_pickup_handover' " +
            "AND target_id = ?", String.class, o.id().toString())).isEqualTo("0");

        // The reply was lost: the counter asks again.
        ResponseEntity<Map> retry = call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/handover", Map.of());
        assertThat(retry.getStatusCode()).as(String.valueOf(retry.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(((Number) retry.getBody().get("deliveredPieces")).intValue()).as("same count").isZero();
        assertThat(retry.getBody().get("orderStatus")).isEqualTo("delivered");
        assertThat(jdbc.queryForObject(handoverAudit, Integer.class, o.id().toString())).as("not recorded twice").isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM piece_events WHERE order_id = ?", Integer.class, o.id()))
            .as("no ledger rows").isZero();

        // A delivered self-pickup order with no hand-over record (never handed over here) stays 409.
        Order other = s.order("#P4C-2", s.v40, 1);
        jdbc.update("UPDATE orders SET is_self_pickup = true, status = 'delivered'::order_status WHERE id = ?", other.id());
        assertThat(call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + other.id() + "/handover", Map.of())
            .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    private void simulated(Shop s) {
        jdbc.update("INSERT INTO tenant_courier_simulation (tenant_id, note) VALUES (?, 'test')", s.f.tenant);
    }

    private static LocalDate workingDay() {
        LocalDate d = LocalDate.now().plusDays(1);
        return d.getDayOfWeek() == java.time.DayOfWeek.FRIDAY ? d.plusDays(1) : d;
    }

    private ResponseEntity<Map> schedule(Shop s) {
        return call(s.managerToken, HttpMethod.POST, "/api/v1/bosta/pickup/schedule",
            Map.of("scheduledDate", workingDay().toString()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void p5_schedulePickup_allNeedARepack_failsWithRepackNeeded_nothingBooked() {
        Shop s = new Shop("P5");
        simulated(s);
        Order a = packedLinkedThenEdited(s, "#P5-A");
        Order b = packedLinkedThenEdited(s, "#P5-B");

        ResponseEntity<Map> r = schedule(s);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code")).isEqualTo("REPACK_NEEDED");
        assertThat((String) r.getBody().get("message_en"))
            .startsWith("Not scheduled: ").contains("#P5-A").contains("#P5-B")
            .endsWith(" — edited in Shopify after packing. Unpack and repack them first.");
        assertThat((String) r.getBody().get("message_ar")).contains("#P5-A").contains("#P5-B");
        List<Map<String, Object>> details = (List<Map<String, Object>>) r.getBody().get("details");
        assertThat(details).extracting(d -> d.get("reason")).containsOnly("REPACK_NEEDED");
        assertThat(details).extracting(d -> d.get("packedListUrl")).containsExactlyInAnyOrder(
            "/fulfill?tab=packed&order=" + a.id() + "&unpack=1", "/fulfill?tab=packed&order=" + b.id() + "&unpack=1");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pickups WHERE tenant_id = ?", Integer.class, s.f.tenant))
            .as("nothing booked").isZero();
        verifyNoInteractions(bostaGateway, shopifyGateway);
    }

    @Test
    @SuppressWarnings("unchecked")
    void p6_schedulePickup_someNeedARepack_andOneCancelled_restBooked_eachSkippedWithItsOwnReason() {
        Shop s = new Shop("P6");
        simulated(s);
        Order repack = packedLinkedThenEdited(s, "#P6-R");
        Order cancelled = s.order("#P6-C", s.v40, 1);
        s.pack(cancelled);
        link(s, cancelled);
        jdbc.update("UPDATE orders SET cancel_requested_at = now() WHERE id = ?", cancelled.id());
        Order fine = s.order("#P6-F", s.v40, 1);
        s.pack(fine);
        link(s, fine);

        ResponseEntity<Map> r = schedule(s);
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        Map<String, Object> m = r.getBody();
        assertThat(m.get("parcelCount")).isEqualTo(1);
        assertThat((List<Map<String, Object>>) m.get("shipments")).extracting(l -> l.get("orderNumber")).containsExactly("#P6-F");
        List<Map<String, Object>> skipped = (List<Map<String, Object>>) m.get("skipped");
        assertThat(skipped).hasSize(2);
        Map<String, Object> rs = skipped.stream().filter(k -> "#P6-R".equals(k.get("orderNumber"))).findFirst().orElseThrow();
        Map<String, Object> cs = skipped.stream().filter(k -> "#P6-C".equals(k.get("orderNumber"))).findFirst().orElseThrow();
        assertThat(rs.get("reason")).isEqualTo("REPACK_NEEDED");
        assertThat(rs.get("packedListUrl")).isEqualTo("/fulfill?tab=packed&order=" + repack.id() + "&unpack=1");
        assertThat(cs.get("reason")).isEqualTo("ORDER_CANCELLED");
        assertThat(cs).doesNotContainKey("packedListUrl");
        assertThat(m.get("skippedMessageEn"))
            .isEqualTo("Not scheduled: #P6-R — edited in Shopify after packing. Unpack and repack them first.");
        assertThat((String) m.get("skippedMessageAr")).contains("#P6-R").doesNotContain("#P6-C");
        UUID pickupId = UUID.fromString((String) m.get("pickupId"));
        assertThat(pickupRows(pickupId)).isOne();
        verifyNoInteractions(bostaGateway, shopifyGateway);
    }

    @Test
    void p7_schedulePickup_nothingToSkip_answerHasNoSkippedKeys() {
        Shop s = new Shop("P7");
        simulated(s);
        Order fine = s.order("#P7-F", s.v40, 1);
        s.pack(fine);
        link(s, fine);
        ResponseEntity<Map> r = schedule(s);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsOnlyKeys("pickupId", "scheduledDate", "mode", "providerPickupId",
            "alreadyExistsMessage", "shipments", "totalCod", "parcelCount");
    }

    // ── S3: d1 ────────────────────────────────────────────────────────────────

    /** The order drawer carries the change while the order needs a repack; the key is absent otherwise. */
    @Test
    @SuppressWarnings("unchecked")
    void d1_orderDrawer_repackNeeded_presentOnlyWhileItApplies() {
        Shop s = new Shop("D1");
        Order o = s.order("#D1", s.v36, 1);
        s.pack(o);
        assertThat(call(s.managerToken, HttpMethod.GET, "/api/v1/orders/" + o.id(), null).getBody())
            .doesNotContainKey("repackNeeded");
        s.setQty(o, s.v36, 0);
        s.addLine(o, s.v38, 1);
        Map<String, Object> d = call(s.managerToken, HttpMethod.GET, "/api/v1/orders/" + o.id(), null).getBody();
        assertThat(((Map<String, Object>) d.get("repackNeeded")).get("textEn"))
            .isEqualTo("Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 38 ×1");
        assertThat(s.unpack(s.managerToken, o).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(s.managerToken, HttpMethod.GET, "/api/v1/orders/" + o.id(), null).getBody())
            .as("unpacked: gone").doesNotContainKey("repackNeeded");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private int emailsMentioning(String number) {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(emailGateway, atLeast(0)).send(anyString(), anyString(), body.capture());
        return (int) body.getAllValues().stream().filter(b -> b.contains(number)).count();
    }

    private void link(Shop s, Order o) {
        assertThat(call(s.workerToken, HttpMethod.POST, "/api/v1/fulfill/" + o.id() + "/link",
            Map.of("trackingNumber", o.tracking())).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private UUID openPickup(Shop s) {
        Map<?, ?> r = call(s.workerToken, HttpMethod.POST, "/api/v1/pickup-sessions",
            Map.of("scheduledDate", LocalDate.now().toString(), "scheduledTimeSlot", "10-12")).getBody();
        return UUID.fromString((String) r.get("sessionId"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> packPost(Shop s, String path, Object body) {
        ResponseEntity<Map> r = call(s.workerToken, HttpMethod.POST, "/api/v1/pack-sessions" + path, body);
        assertThat(r.getStatusCode()).as(path + " → " + r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private List<Map<String, Object>> repackAlerts(Shop s) { return alertsOf(s, "repack_needed"); }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> alertsOf(Shop s, String type) {
        Map<String, Object> page = call(s.managerToken, HttpMethod.GET, "/api/v1/exceptions?type=" + type, null).getBody();
        return (List<Map<String, Object>>) page.get("items");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> banner(Shop s) {
        return call(s.workerToken, HttpMethod.GET, "/api/v1/fulfill/repack-needed", null).getBody();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> packedList(Shop s) {
        ResponseEntity<List> r = rest.exchange("http://localhost:" + port + "/api/v1/fulfill/packed", HttpMethod.GET,
            new HttpEntity<>(headers(s.workerToken)), List.class);
        return (List<Map<String, Object>>) r.getBody();
    }

    private List<Object> packedOrderIds(Shop s) {
        return packedList(s).stream().map(r -> r.get("orderId")).toList();
    }

    private Map<String, Object> packedRow(Shop s, Order o) {
        return packedList(s).stream().filter(r -> o.id().toString().equals(r.get("orderId"))).findFirst().orElseThrow();
    }

    private String changeText(Shop s, Order o) {
        assertThat(packedRow(s, o).get("reason")).isEqualTo("repack");
        return (String) ((Map<?, ?>) packedRow(s, o).get("repackChange")).get("textEn");
    }

    private ResponseEntity<Map> call(String token, HttpMethod method, String path, Object body) {
        return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, headers(token)), Map.class);
    }

    private static HttpHeaders headers(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private String status(UUID orderId) {
        return jdbc.queryForObject("SELECT status::text FROM orders WHERE id = ?", String.class, orderId);
    }
}
