package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.inventory.CodFrozenException;
import com.traceability.inventory.ExceptionService;
import com.traceability.inventory.FulfillService;
import com.traceability.inventory.PackListService;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Order status follows the waybill (ClickUp 123ru7v3w2k, 2026-12-06) — orders.status is the warehouse pipeline field
 * and never follows the courier, so an order packed / shipped outside Traced keeps its stored 'new' while Bosta
 * delivers it. Each reader fixed here decides by the waybill instead:
 * <ul>
 *   <li>L1 pack_set_aside: closed once the NEWEST LIVE forward leg moved past 'created';</li>
 *   <li>L2 print-batch progress: such an order (or a frozen one) counts as done ('packed'), not waiting;</li>
 *   <li>L3 COD edit: refused 409 COD_FROZEN_WITH_COURIER once the waybill moved (the Hold / Cancel rule);</li>
 *   <li>L4 awaiting-waybill hint: an order fulfilled in Shopify or with another carrier is not waiting for one.</li>
 * </ul>
 * Realistic fixtures: bare numeric tracking numbers, and the prod rebook shape — an OLD waybill that moved, then was
 * cancelled and deleted in Bosta (provider_deleted_at), and a NEWER live waybill. Revert-checked: L1–L4 are RED on the
 * pre-fix code (the stored status alone decided) and GREEN after.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderStatusFollowsWaybillTest {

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
    @Autowired JdbcTemplate     jdbc;
    @Autowired JwtService       jwt;
    @Autowired ExceptionService exceptions;
    @Autowired PackListService  lists;
    @Autowired FulfillService   fulfill;
    @MockBean  BostaGateway     bostaGateway;
    @MockBean  JobScheduler     jobScheduler;
    @MockBean  EmailGateway     emailGateway;

    final ObjectMapper json = new ObjectMapper();
    RestTemplate rest;

    @BeforeAll
    void setup() {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        rest = new RestTemplate(new JdkClientHttpRequestFactory(client));
        rest.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override public boolean hasError(ClientHttpResponse r) { return false; }
        });
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── fixtures ──────────────────────────────────────────────────────────────

    final class Shop {
        final PackFixtures f;
        final UUID manager, packer;
        Shop(String name) {
            f = new PackFixtures(jdbc, name);
            manager = f.user("Mona", "manager");
            packer = f.user("Ahmed", "worker");
        }

        /** A forward leg created {@code minutesAgo}, in {@code state}, with history rows for each given state. */
        UUID leg(UUID order, int minutesAgo, String state, String... history) {
            UUID sid = jdbc.queryForObject(
                "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, " +
                "                       created_at) " +
                "VALUES (?, ?, 'bosta', ?, ?::shipment_internal_state, 'forward', now() - (? * interval '1 minute')) " +
                "RETURNING id",
                UUID.class, f.tenant, order, PackFixtures.nextTracking(), state, minutesAgo);
            int at = minutesAgo;
            for (String h : history) {
                jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state, occurred_at) " +
                            "VALUES (?, ?, ?::shipment_internal_state, now() - (? * interval '1 minute'))",
                            f.tenant, sid, h, --at);
            }
            return sid;
        }

        /** The prod rebook shape: an old waybill that moved, then was cancelled and deleted in Bosta. */
        UUID deletedOldLeg(UUID order) {
            UUID sid = leg(order, 600, "cancelled", "created", "with_courier", "cancelled");
            jdbc.update("UPDATE shipments SET provider_deleted_at = now() - interval '5 hours', " +
                        "provider_deleted_reason = 'deleted_in_bosta' WHERE id = ?", sid);
            return sid;
        }

        UUID batch(int no) {
            return jdbc.queryForObject(
                "INSERT INTO pack_print_batches (tenant_id, batch_no, printed_by, paper, sort, scope, waybill_count, " +
                "order_guaranteed) VALUES (?, ?, ?, 'A6', 'oldest', 'new', 1, true) RETURNING id",
                UUID.class, f.tenant, no, manager);
        }

        void addToBatch(UUID batch, UUID order, UUID sid, int position) {
            String tn = jdbc.queryForObject("SELECT tracking_number FROM shipments WHERE id = ?", String.class, sid);
            jdbc.update("INSERT INTO pack_print_batch_items (batch_id, tenant_id, order_id, shipment_id, tracking_number, position) " +
                        "VALUES (?, ?, ?, ?, ?, ?)", batch, f.tenant, order, sid, tn, position);
        }

        private UUID session;
        void setAside(UUID order) {
            if (session == null) session = jdbc.queryForObject(
                "INSERT INTO pack_sessions (tenant_id, user_id, mode) VALUES (?, ?, 'waybill_scan') RETURNING id",
                UUID.class, f.tenant, packer);
            jdbc.update("INSERT INTO pack_session_orders (tenant_id, session_id, order_id, raw_scan, outcome, reason) " +
                        "VALUES (?, ?, ?, 'x', 'set_aside', 'piece_missing')", f.tenant, session, order);
        }

        List<String> openSetAsideNumbers() {
            return TenantContext.runAs(f.tenant, () -> exceptions.detectAllOpen()).stream()
                .filter(e -> "pack_set_aside".equals(e.get("type")))
                .map(e -> (String) e.get("order_number")).sorted().toList();
        }

        /** An allocation on the order whose piece already left custody (delivered) — the order is frozen. */
        void deliveredPiece(UUID order) {
            UUID variant = f.variant("Tee", "SKU-" + UUID.randomUUID(), null);
            UUID item = jdbc.queryForObject(
                "INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 1) RETURNING id",
                UUID.class, f.tenant, order, variant);
            String pieceId = f.pieceId(f.piece(variant, packer));
            jdbc.update("UPDATE pieces SET status = 'delivered'::piece_status WHERE id = ?", pieceId);
            jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) " +
                        "VALUES (?, ?, ?, 'packed'::allocation_status)", f.tenant, item, pieceId);
        }
    }

    // ── L1 — pack_set_aside follows the newest live waybill ───────────────────

    @Test
    void l1_setAside_closesOnceTheNewestLiveWaybillMoved_deletedOldWaybillIgnored() {
        Shop s = new Shop("L1");

        // Shipped outside Traced: still 'new', the newest live waybill delivered → no alert.
        UUID shipped = s.f.order("#L1-SHIPPED", 1);
        s.deletedOldLeg(shipped);
        s.leg(shipped, 120, "delivered", "created", "with_courier", "delivered");
        s.setAside(shipped);

        // Control: the OLD (deleted) waybill moved, the newest live one is still 'created' → the alert stays open.
        UUID waiting = s.f.order("#L1-WAITING", 1);
        s.deletedOldLeg(waiting);
        s.leg(waiting, 120, "created", "created");
        s.setAside(waiting);

        // Control: never shipped at all → open.
        UUID plain = s.f.order("#L1-PLAIN", 1);
        s.leg(plain, 60, "created");
        s.setAside(plain);

        assertThat(s.openSetAsideNumbers()).containsExactly("#L1-PLAIN", "#L1-WAITING");

        // The waiting order's live waybill now moves → its alert auto-closes (computed on read, no write).
        UUID live = jdbc.queryForObject(
            "SELECT id FROM shipments WHERE order_id = ? AND provider_deleted_at IS NULL", UUID.class, waiting);
        jdbc.update("UPDATE shipments SET internal_state = 'with_courier' WHERE id = ?", live);
        jdbc.update("INSERT INTO shipment_status_history (tenant_id, shipment_id, internal_state) VALUES (?, ?, 'with_courier')",
                    s.f.tenant, live);
        assertThat(s.openSetAsideNumbers()).containsExactly("#L1-PLAIN");
    }

    // ── L2 — print-batch progress ─────────────────────────────────────────────

    @Test
    void l2_batchProgress_movedOrFrozenOrderCountsAsDone_notWaiting() {
        Shop s = new Shop("L2");
        UUID batch = s.batch(1);

        // Printed on the old waybill, rebooked, the new live waybill delivered; still 'new' in Traced.
        UUID moved = s.f.order("#L2-MOVED", 1);
        UUID printedLeg = s.deletedOldLeg(moved);
        s.leg(moved, 120, "delivered", "created", "with_courier", "delivered");
        s.addToBatch(batch, moved, printedLeg, 1);

        // Frozen: a piece of the order already delivered, the waybill row itself never updated.
        UUID frozen = s.f.order("#L2-FROZEN", 1);
        UUID frozenLeg = s.leg(frozen, 90, "created", "created");
        s.deliveredPiece(frozen);
        s.addToBatch(batch, frozen, frozenLeg, 2);

        // Control: printed, the waybill still 'created' → waiting.
        UUID waiting = s.f.order("#L2-WAITING", 1);
        s.addToBatch(batch, waiting, s.leg(waiting, 60, "created", "created"), 3);

        List<PackListService.BatchToday> batches = TenantContext.runAs(s.f.tenant, () -> lists.batchesToday());
        assertThat(batches).singleElement().satisfies(b -> {
            assertThat(b.packed()).isEqualTo(2);
            assertThat(b.waiting()).isEqualTo(1);
            assertThat(b.setAside()).isZero();
            assertThat(b.cancelled()).isZero();
        });
    }

    // ── L3 — COD edit refused once the waybill moved ──────────────────────────

    @Test
    void l3_codEdit_refused409OnceTheWaybillMoved_allowedWhileCreated() throws Exception {
        Shop s = new Shop("L3");
        String token = jwt.issueAccessToken(s.manager, s.f.tenant, "manager");

        // Still 'new' in Traced, Bosta already carries it.
        UUID moved = s.f.order("#L3-MOVED", 1);
        s.leg(moved, 120, "with_courier", "created", "with_courier");
        ResponseEntity<String> r = patchCod(token, moved, "900");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode body = json.readTree(r.getBody());
        assertThat(body.get("code").asText()).isEqualTo(CodFrozenException.CODE);
        assertThat(body.get("message_en").asText()).isEqualTo(CodFrozenException.MESSAGE_EN);
        assertThat(body.get("message_ar").asText()).isEqualTo(CodFrozenException.MESSAGE_AR);
        assertThat(jdbc.queryForObject("SELECT cod_amount FROM orders WHERE id = ?", BigDecimal.class, moved))
            .isEqualByComparingTo("1250.00");

        // Service path too (same rule, same exception).
        TenantContext.set(s.f.tenant);
        assertThatThrownBy(() -> fulfill.updateCod(moved, s.manager, new BigDecimal("900")))
            .isInstanceOf(CodFrozenException.class);
        TenantContext.clear();

        // Control: the waybill is still 'created' → the edit goes through.
        UUID created = s.f.order("#L3-CREATED", 1);
        s.leg(created, 60, "created", "created");
        assertThat(patchCod(token, created, "900").getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(jdbc.queryForObject("SELECT cod_amount FROM orders WHERE id = ?", BigDecimal.class, created))
            .isEqualByComparingTo("900");
    }

    private ResponseEntity<String> patchCod(String token, UUID order, String amount) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange("http://localhost:" + port + "/api/v1/fulfill/" + order + "/cod",
            HttpMethod.PATCH, new HttpEntity<>(Map.of("amount", new BigDecimal(amount)), h), String.class);
    }

    // ── L4 — awaiting-waybill hint ────────────────────────────────────────────

    @Test
    void l4_awaitingWaybill_excludesShopifyFulfilledAndOtherCarriers() {
        Shop s = new Shop("L4");
        // Counted: no waybill yet, no fulfillment (class NULL) and a Bosta-classed one.
        s.f.order("#L4-NONE", 1);
        UUID bosta = s.f.order("#L4-BOSTA", 1);
        jdbc.update("UPDATE orders SET shipping_carrier_class = 'bosta' WHERE id = ?", bosta);
        // Not counted: fulfilled in Shopify; another known carrier; an unknown carrier.
        UUID fulfilled = s.f.order("#L4-FULFILLED", 1);
        // shopify_fulfilled is generated from raw (V149): a successful Shopify fulfillment.
        jdbc.update("UPDATE orders SET raw = '{\"fulfillments\": [{\"status\": \"success\"}]}'::jsonb, " +
                    "shipping_carrier_class = 'bosta' WHERE id = ?", fulfilled);
        assertThat(jdbc.queryForObject("SELECT shopify_fulfilled FROM orders WHERE id = ?", Boolean.class, fulfilled)).isTrue();
        UUID other = s.f.order("#L4-OTHER", 1);
        jdbc.update("UPDATE orders SET shipping_carrier_class = 'other_known', shipping_carrier_name = 'Aramex' WHERE id = ?", other);
        UUID unknown = s.f.order("#L4-UNKNOWN", 1);
        jdbc.update("UPDATE orders SET shipping_carrier_class = 'unknown' WHERE id = ?", unknown);

        assertThat(TenantContext.runAs(s.f.tenant, () -> fulfill.getAwaitingWaybillCount())).isEqualTo(2);
    }
}
