package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaIngestionHelper;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.bosta.BostaWebhookJob;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import com.traceability.returncases.ReturnCaseService;
import com.traceability.inventory.*;
import com.traceability.portal.*;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.lambdas.IocJobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Merge exchange requests S1 / S2 + close fixes A / B / C (approved by Marawan 2026-12-01).
 *
 * M merge (Approve together: one waybill, one EXC order, COD, items moved, merged closed + events, no notification) ·
 * G guards (coded 409s) · P Pick &amp; Pack + Scan returns + Shopify −1 per piece · L portal (multi-line submit, add to
 * an existing request, combined reference) · A closing an exchange cancels its EXC order · B re-request after close ·
 * C the Bosta waybill notice · X cross-tenant on app_user with same-tenant positive controls.
 * Bosta is the same real local HTTP stub as PortalExchangeBookingTest.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MergeExchangeRequestsTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    // ── Bosta stub ────────────────────────────────────────────────────────────

    enum Create { CREATED, BAD_REQUEST, SERVER_ERROR, TIMEOUT, DROPPED }

    static final AtomicReference<Create> CREATE = new AtomicReference<>(Create.CREATED);
    static final AtomicReference<String> NEXT_TRACKING = new AtomicReference<>("7200000001");
    static final List<JsonNode> POSTS = new CopyOnWriteArrayList<>();
    static final List<String> POST_AUTH = new CopyOnWriteArrayList<>();
    static final Map<String, ObjectNode> DELIVERIES = new ConcurrentHashMap<>();
    static final ObjectMapper M = new ObjectMapper();
    static final HttpServer BOSTA = startBosta();

    static HttpServer startBosta() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.setExecutor(Executors.newCachedThreadPool());
            s.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                try {
                    if ("POST".equals(ex.getRequestMethod()) && path.equals("/api/v2/deliveries")) {
                        JsonNode body = M.readTree(ex.getRequestBody().readAllBytes());
                        POSTS.add(body);
                        POST_AUTH.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                        switch (CREATE.get()) {
                            case CREATED -> {
                                String tn = NEXT_TRACKING.get();
                                DELIVERIES.put(tn, stored(body, tn));
                                send(ex, 200, "{\"success\":true,\"data\":{\"_id\":\"del-" + tn + "\",\"trackingNumber\":\"" + tn +
                                    "\",\"state\":{\"code\":10,\"value\":\"Pickup requested\"},\"creationSrc\":\"API\"}}");
                            }
                            case BAD_REQUEST -> send(ex, 400, "{\"success\":false,\"message\":\"Invalid district for the given city\"}");
                            case SERVER_ERROR -> send(ex, 500, "{\"success\":false,\"message\":\"Internal Server Error\"}");
                            case TIMEOUT -> { Thread.sleep(2500); send(ex, 200, "{}"); }
                            case DROPPED -> { /* close without answering */ }
                        }
                        return;
                    }
                    if ("GET".equals(ex.getRequestMethod()) && path.startsWith("/api/v0/deliveries/")) {
                        ObjectNode d = DELIVERIES.get(path.substring("/api/v0/deliveries/".length()));
                        if (d == null) { send(ex, 404, "{}"); return; }
                        send(ex, 200, "{\"data\":" + d + "}");
                        return;
                    }
                    send(ex, 404, "{}");
                } catch (Exception e) {
                    // fall through to close
                } finally {
                    ex.close();
                }
            });
            s.start();
            return s;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static void send(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws java.io.IOException {
        byte[] out = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, out.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(out); }
    }

    /** What Bosta stores for an exchange created from {@code body}: customer on dropOffAddress, merchant on pickupAddress. */
    static ObjectNode stored(JsonNode body, String tn) {
        ObjectNode d = M.createObjectNode();
        d.put("_id", "del-" + tn);
        d.put("trackingNumber", tn);
        d.putObject("type").put("code", body.path("type").asInt()).put("value", body.path("type").asInt() == 30 ? "Exchange" : "Other");
        d.putObject("state").put("code", 10).put("value", "Pickup requested");
        d.put("businessReference", body.path("businessReference").asText());
        d.put("cod", body.path("cod").asInt());
        d.set("specs", body.path("specs").deepCopy());
        d.set("returnSpecs", body.path("returnSpecs").deepCopy());
        ObjectNode drop = d.putObject("dropOffAddress");
        drop.put("firstLine", body.path("dropOffAddress").path("firstLine").asText());
        drop.putObject("district").put("_id", body.path("dropOffAddress").path("districtId").asText()).put("name", "Nasr City");
        ObjectNode pickup = d.putObject("pickupAddress");
        pickup.put("firstLine", "Merchant warehouse street");
        pickup.put("businessLocationId", body.path("businessLocationId").asText());
        pickup.putObject("district").put("_id", "MERCHANT-DISTRICT");
        d.set("receiver", body.path("receiver").deepCopy());
        Instant now = Instant.now();
        d.put("createdAt", now.toString());
        d.put("updatedAt", now.toString());
        d.putArray("timeline").addObject().put("value", "new").put("done", true).put("date", now.toString());
        return d;
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("bosta.base-url", () -> "http://127.0.0.1:" + BOSTA.getAddress().getPort());
        r.add("bosta.create-read-timeout", () -> "1s");
    }

    static final String CAIRO = "FceDyHXwpSYYF9zGW", NASR = "Iy7-lFD0BE0", PICKUP_ONLY = "PickupOnly01";
    static final String KEY_A = "bosta-raw-key-5c-a", KEY_B = "bosta-raw-key-5c-b";
    static final String TRACED_GID = "gid://shopify/Location/5500";
    static final String ITEM_GID = "gid://shopify/InventoryItem/5501";

    @Autowired JdbcTemplate jdbc;
    @Autowired EncryptionService encryption;
    @Autowired ReturnPickupBookingService booking;
    @Autowired ReturnRequestService requests;
    @Autowired ExceptionService exceptions;
    @Autowired BostaV2Client bostaV2;
    @Autowired BostaGateway gateway;
    @Autowired PickupBookingScheduler scheduler;
    @Autowired PlatformTransactionManager txm;
    @Autowired FulfillService fulfill;
    @Autowired PickupSessionService pickups;
    @Autowired ReturnSessionService returnSessions;
    @Autowired PortalService portal;
    @Autowired PortalTokenService tokens;
    @Autowired ReturnCaseService cases;
    @Autowired ExchangeService exchangeService;
    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway email;

    record Tenant(UUID id, UUID store, UUID original, UUID original2, UUID replacement, UUID replacement2, UUID owner,
                  UUID location, String slug) {}
    record Order(UUID id, String number, List<String> pieces) {}
    record Req(UUID id, String reference, UUID orderId, String piece) {}

    Tenant a, b;

    @BeforeAll
    void setup() {
        a = tenant("Storm Denim M", "storm-m", KEY_A);
        b = tenant("Other M", "other-m", KEY_B);
        jdbc.update("INSERT INTO bosta_districts (district_id, city_id, city_name, city_name_ar, zone_id, zone_name, zone_name_ar, " +
                    "district_name, district_name_ar, pickup_available, dropoff_available) VALUES " +
                    "(?, ?, 'Cairo', 'القاهرة', 'z1', 'Nasr City', 'مدينة نصر', 'Nasr City - 7th District', 'مدينة نصر - الحي السابع', true, true), " +
                    "(?, ?, 'Cairo', 'القاهرة', 'z1', 'Nasr City', 'مدينة نصر', 'Pickup Only', 'استلام فقط', true, false) " +
                    "ON CONFLICT (district_id) DO NOTHING",
                    NASR, CAIRO, PICKUP_ONLY, CAIRO);
    }

    @BeforeEach
    void resetStub() {
        CREATE.set(Create.CREATED);
        NEXT_TRACKING.set(String.valueOf(ThreadLocalRandom.current().nextLong(7_000_000_000L, 7_999_999_999L)));
        POSTS.clear();
        POST_AUTH.clear();
        DELIVERIES.clear();
        clearInvocations(jobScheduler);
        Mockito.reset(shopifyGateway, tokenProvider, email);
        when(tokenProvider.getValidToken(any())).thenReturn("shpat-test");
        when(shopifyGateway.resolveInventoryItemId(anyString(), anyString(), anyString())).thenReturn(ITEM_GID);
        booking.setPortalFeesEnabled(true);
    }

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        booking.setPortalFeesEnabled(false);
        for (Tenant t : List.of(a, b)) {
            jdbc.update("DELETE FROM exception_resolutions WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM shopify_inventory_adjustments WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM portal_lookup_attempts WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_session_items WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_session_shipments WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_sessions WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM pickup_shipments WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM pickups WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM exchange_items WHERE tenant_id = ?", t.id());
            jdbc.update("UPDATE exchanges SET outbound_order_id = NULL, matched_order_id = NULL, return_request_id = NULL WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM exchanges WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM shopify_returns WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_request_photos WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_request_amounts WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_request_events WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_request_items WHERE tenant_id = ?", t.id());
            jdbc.update("UPDATE return_requests SET merged_into_request_id = NULL, close_reason = NULL, replacement_order_id = NULL WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM return_requests WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM piece_events WHERE tenant_id = ?", t.id());
            jdbc.update("UPDATE pieces SET current_order_id = NULL WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM allocations WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM pieces WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM shipment_status_history WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM shipments WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM unlinked_bosta_deliveries WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM webhook_events WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM order_items WHERE tenant_id = ?", t.id());
            jdbc.update("DELETE FROM orders WHERE tenant_id = ?", t.id());
            jdbc.update("UPDATE courier_accounts SET status = 'active', return_business_location_id = ? WHERE tenant_id = ?",
                "loc-" + t.slug(), t.id());
        }
    }

    // ── M: Approve together ───────────────────────────────────────────────────

    /** The Storm Denim #3613 shape: two requested exchanges on one order, one item each, COD 90 each (no fee). */
    @Test
    void m1_twoRequests_oneWaybill_oneExcOrder_codSum_itemsMoved_mergedClosed_events_noNotification() {
        Order o = deliveredOrder(a, "#3613", 2, 2);
        Req r1 = requested(a, o, 0, a.replacement());
        Req r2 = requested(a, o, 1, a.replacement2());
        amounts(r1, "0", "90", false);
        amounts(r2, "0", "90", false);
        String tn = NEXT_TRACKING.get();

        Map<String, Object> out = TenantContext.runAs(a.id(), () -> requests.approveTogether(r1.id(), List.of(r2.id()), a.owner()));
        assertThat(out).containsEntry("requestId", r1.id().toString()).containsEntry("reference", r1.reference());
        assertThat(out.get("mergedReferences")).isEqualTo(List.of(r2.reference()));
        assertEnqueuedFor(r1.id(), a.id());
        booking.book(r1.id(), a.id());

        // ONE waybill, N items each way, COD = Σ.
        assertThat(POSTS).hasSize(1);
        JsonNode p = POSTS.get(0);
        assertThat(p.path("type").asInt()).isEqualTo(30);
        assertThat(p.path("specs").path("packageDetails").path("itemsCount").asInt()).isEqualTo(2);
        assertThat(p.path("returnSpecs").path("packageDetails").path("itemsCount").asInt()).isEqualTo(2);
        assertThat(p.path("cod").asInt()).isEqualTo(180);
        assertThat(p.path("specs").path("packageDetails").path("description").asText())
            .isEqualTo(r1.reference() + ": Raw Denim / 38, Raw Denim / 40");
        assertThat(p.path("returnSpecs").path("packageDetails").path("description").asText())
            .isEqualTo("Raw Denim / 34 × 2");
        Map<String, Object> s = row(r1.id());
        assertThat(s).containsEntry("status", "pickup_booked").containsEntry("booking_status", "booked");
        assertThat(s.get("booking_verified_at")).as("read-back expects N").isNotNull();

        // ONE exchanges row, ONE EXC order holding both replacements, exchange_items both ways (system).
        assertThat(count("SELECT COUNT(*) FROM exchanges WHERE tenant_id = ?", a.id())).isEqualTo(1);
        UUID exc = jdbc.queryForObject("SELECT outbound_order_id FROM exchanges WHERE tracking_number = ?", UUID.class, tn);
        assertThat(count("SELECT COUNT(*) FROM orders WHERE tenant_id = ? AND external_id LIKE 'internal:exchange:%'", a.id())).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT variant_id FROM order_items WHERE order_id = ? ORDER BY variant_id", UUID.class, exc))
            .containsExactlyInAnyOrder(a.replacement(), a.replacement2());
        assertThat(count("SELECT COUNT(*) FROM exchange_items WHERE exchange_id = (SELECT id FROM exchanges WHERE tracking_number = ?) " +
            "AND direction = 'out' AND mapped_by IS NULL AND order_item_id IS NOT NULL", tn)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT SUM(quantity) FROM exchange_items WHERE direction = 'in' AND exchange_id = " +
            "(SELECT id FROM exchanges WHERE tracking_number = ?)", Long.class, tn)).isEqualTo(2L);

        // Items moved; the other request closed as merged; events on both; nothing sent to anyone.
        assertThat(count("SELECT COUNT(*) FROM return_request_items WHERE request_id = ?", r1.id())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM return_request_items WHERE request_id = ?", r2.id())).isZero();
        assertThat(jdbc.queryForMap("SELECT status::text AS status, close_reason, merged_into_request_id, decided_at FROM return_requests WHERE id = ?", r2.id()))
            .containsEntry("status", "closed").containsEntry("close_reason", "merged")
            .containsEntry("merged_into_request_id", r1.id()).containsEntry("decided_at", null);
        assertThat(eventTypes(r1.id())).contains("merged_from", "approved");
        assertThat(eventTypes(r2.id())).containsExactly("merged_into");
        assertThat(jdbc.queryForObject("SELECT collect_cod FROM return_request_amounts WHERE request_id = ?", java.math.BigDecimal.class, r1.id()))
            .isEqualByComparingTo("180");
        verifyNoInteractions(email);
    }

    /** Decision 3: both requests carry a fee — charged ONCE (the larger), differences summed. */
    @Test
    void m2_feeChargedOnce_maxOfFrozenFees_differencesSummed_neverMoreThanQuoted() {
        Order o = deliveredOrder(a, "#3614", 2, 2);
        Req r1 = requested(a, o, 0, a.replacement());
        Req r2 = requested(a, o, 1, a.replacement2());
        amounts(r1, "50", "40", false);   // quoted 90
        amounts(r2, "60", "30", false);   // quoted 90
        TenantContext.runAs(a.id(), () -> requests.approveTogether(r1.id(), List.of(r2.id()), a.owner()));
        Map<String, Object> m = jdbc.queryForMap("SELECT fee_amount, price_difference, collect_cod, item_value, lines::text AS lines, " +
            "original_unit_price FROM return_request_amounts WHERE request_id = ?", r1.id());
        assertThat((java.math.BigDecimal) m.get("fee_amount")).isEqualByComparingTo("60");
        assertThat((java.math.BigDecimal) m.get("price_difference")).isEqualByComparingTo("70");
        assertThat((java.math.BigDecimal) m.get("collect_cod")).isEqualByComparingTo("130").isLessThanOrEqualTo(new java.math.BigDecimal("180"));
        assertThat((java.math.BigDecimal) m.get("item_value")).isEqualByComparingTo("200");
        assertThat((String) m.get("lines")).as("per-line detail kept").contains("line-" + r1.reference()).contains("line-" + r2.reference());
        assertThat(m.get("original_unit_price")).as("single-item column cleared once two items").isNull();
    }

    @Test
    void m3_preview_listsRequests_survivorAndSummedCod_andListRowsCarryTheBadge() {
        Order o = deliveredOrder(a, "#3615", 2, 2);
        Req r1 = requested(a, o, 0, a.replacement());
        Req r2 = requested(a, o, 1, a.replacement2());
        amounts(r1, "0", "90", false);
        amounts(r2, "0", "90", false);
        Map<String, Object> pv = TenantContext.runAs(a.id(), () -> requests.approveTogetherPreview(r2.id()));
        assertThat(pv).containsEntry("count", 2).containsEntry("canApproveTogether", true)
            .containsEntry("survivorReference", r1.reference());
        assertThat(((Map<?, ?>) pv.get("amounts")).get("collect")).isEqualTo("180.00");

        List<Map<String, Object>> rows = caseRows(a);
        Map<String, Object> row = rows.stream().filter(x -> r2.reference().equals(x.get("reference"))).findFirst().orElseThrow();
        assertThat((Map<String, Object>) (Map) row.get("sameOrderRequests")).containsEntry("count", 2).containsEntry("canApproveTogether", true);
        Map<String, Object> d = TenantContext.runAs(a.id(), () -> requests.detail(r1.id()));
        assertThat(d).containsKey("sameOrderRequests");

        // A lone request: no key at all (every other row unchanged).
        Order lone = deliveredOrder(a, "#3616", 1, 1);
        Req r3 = requested(a, lone, 0, a.replacement());
        assertThat(caseRows(a).stream().filter(x -> r3.reference().equals(x.get("reference"))).findFirst().orElseThrow())
            .doesNotContainKeys("sameOrderRequests", "sameOrderBooked");
        assertThat(TenantContext.runAs(a.id(), () -> requests.detail(r3.id())))
            .doesNotContainKeys("sameOrderRequests", "sameOrderBooked", "mergedInto", "mergedFrom", "replacementToCancel", "bostaWaybillToCancel");
    }

    // ── G: guards ─────────────────────────────────────────────────────────────

    @Test
    void g1_guards_codedConflicts_nothingWritten() {
        // Mixed return + exchange.
        Order o1 = deliveredOrder(a, "#3701", 2, 2);
        Req x1 = requested(a, o1, 0, a.replacement());
        Req refund = requested(a, o1, 1, null);
        assertMergeRefused(x1, refund, RequestMergeException.MIXED_TYPES);
        assertThat((Map<String, Object>) (Map) caseRows(a).stream().filter(x -> x1.reference().equals(x.get("reference"))).findFirst()
            .orElseThrow().get("sameOrderRequests")).containsEntry("canApproveTogether", false)
            .containsEntry("blockedReason", RequestMergeException.MIXED_TYPES);

        // Different pickup district.
        Order o2 = deliveredOrder(a, "#3702", 2, 2);
        Req y1 = requested(a, o2, 0, a.replacement());
        Req y2 = requested(a, o2, 1, a.replacement2());
        jdbc.update("UPDATE return_requests SET pickup_district_id = ? WHERE id = ?", PICKUP_ONLY, y2.id());
        assertMergeRefused(y1, y2, RequestMergeException.DIFFERENT_ADDRESS);

        // A non-survivor holding refund details (never re-encrypted).
        Order o3 = deliveredOrder(a, "#3703", 2, 2);
        Req z1 = requested(a, o3, 0, a.replacement());
        Req z2 = requested(a, o3, 1, a.replacement2());
        jdbc.update("UPDATE return_requests SET refund_method = 'instapay', refund_details_encrypted = 'v2:AAAA' WHERE id = ?", z2.id());
        assertMergeRefused(z1, z2, RequestMergeException.REFUND_DETAILS);

        // Shipped with another courier (G4b): badge only.
        Order o4 = deliveredOrder(a, "#3704", 2, 2);
        Req w1 = requested(a, o4, 0, a.replacement());
        Req w2 = requested(a, o4, 1, a.replacement2());
        jdbc.update("UPDATE shipments SET provider = 'generic', tracking_key = tracking_number WHERE order_id = ?", o4.id());
        assertMergeRefused(w1, w2, RequestMergeException.OTHER_COURIER);

        // Not requested any more.
        Order o5 = deliveredOrder(a, "#3705", 2, 2);
        Req v1 = requested(a, o5, 0, a.replacement());
        Req v2 = requested(a, o5, 1, a.replacement2());
        jdbc.update("UPDATE return_requests SET status = 'approved', decided_at = now() WHERE id = ?", v2.id());
        assertMergeRefused(v1, v2, RequestMergeException.NOT_REQUESTED);

        assertThat(count("SELECT COUNT(*) FROM return_requests WHERE tenant_id = ? AND close_reason = 'merged'", a.id())).isZero();
        assertThat(POSTS).isEmpty();
    }

    // ── P: Pick & Pack, Scan returns, Shopify −1 ─────────────────────────────

    @Test
    void p1_pickAndPack_acceptsBothOutbound_scanReturnsExpectsBothInbound_shopifyMinusOneExactlyOncePerPiece() throws Exception {
        Order o = deliveredOrder(a, "#3801", 2, 2);
        Req r1 = requested(a, o, 0, a.replacement());
        Req r2 = requested(a, o, 1, a.replacement2());
        String tn = NEXT_TRACKING.get();
        TenantContext.runAs(a.id(), () -> requests.approveTogether(r1.id(), List.of(r2.id()), a.owner()));
        booking.book(r1.id(), a.id());
        UUID exc = jdbc.queryForObject("SELECT outbound_order_id FROM exchanges WHERE tracking_number = ?", UUID.class, tn);

        // Pick & Pack accepts both replacement pieces, completes, the pickup hands both over.
        String p1 = availablePiece(a.replacement()), p2 = availablePiece(a.replacement2());
        TenantContext.set(a.id());
        try {
            assertThat(fulfill.scan(exc, "PC-" + p1, a.owner()).success()).isTrue();
            assertThat(fulfill.scan(exc, "PC-" + p2, a.owner()).success()).isTrue();
            fulfill.complete(exc, a.owner());
        } finally {
            TenantContext.clear();
        }
        UUID pickup = pickups.openSession(a.id(), a.owner(), LocalDate.now(), null, null);
        assertThat(pickups.scan(a.id(), pickup, a.owner(), tn).outcome()).isEqualTo(PickupSessionService.ScanOutcome.ACCEPTED);
        pickups.closeSession(a.id(), pickup, a.owner());
        awaitTrigger("exchange_dispatch", p1);
        awaitTrigger("exchange_dispatch", p2);
        assertThat(count("SELECT COUNT(*) FROM shopify_inventory_adjustments WHERE trigger_type = 'exchange_dispatch' AND tenant_id = ?", a.id()))
            .as("one claim per replacement piece").isEqualTo(2);
        verify(shopifyGateway, times(2)).pushExchangeDispatch(anyString(), anyString(), anyString(), eq(TRACED_GID), eq(-1), anyString(), anyString());

        // Scan returns: the exchange AWB expects BOTH inbound pieces (the survivor request's items).
        TenantContext.set(a.id());
        try {
            UUID session = returnSessions.createSession(null, a.owner());
            Map<String, Object> scan = returnSessions.scan(session, tn, a.location(), a.owner());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> expected = (List<Map<String, Object>>) scan.get("expectedPieces");
            assertThat(expected).extracting(e -> e.get("id")).containsExactlyInAnyOrder(o.pieces().get(0), o.pieces().get(1));
        } finally {
            TenantContext.clear();
        }
        // A duplicate pickup / webhook never decrements again.
        verify(shopifyGateway, times(2)).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), anyInt(), anyString(), anyString());
    }

    // ── L: portal ─────────────────────────────────────────────────────────────

    @Test
    void l1_multiLineSubmit_oneRequest_oneBookingWithItemsCountN() {
        Order o = deliveredOrder(a, "#3901", 2, 2);
        String token = tokens.issue(a.id(), o.id());
        PortalService.SubmitRequest req = new PortalService.SubmitRequest(List.of(
                new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement()),
                new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement2())),
            null, null, NASR, "exchange", null, false, null, null);
        PortalService.SubmitResult res = portal.submit(a.slug(), token, req).orElseThrow();
        assertThat(res.outcome()).isEqualTo(PortalService.SubmitOutcome.CREATED);
        String ref = (String) res.body().get("reference");
        UUID id = jdbc.queryForObject("SELECT id FROM return_requests WHERE reference = ? AND tenant_id = ?", UUID.class, ref, a.id());
        assertThat(count("SELECT COUNT(*) FROM return_requests WHERE tenant_id = ? AND order_id = ?", a.id(), o.id())).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT replacement_variant_id FROM return_request_items WHERE request_id = ?", UUID.class, id))
            .containsExactlyInAnyOrder(a.replacement(), a.replacement2());

        TenantContext.runAs(a.id(), () -> { requests.approve(id, a.owner()); return null; });
        booking.book(id, a.id());
        assertThat(POSTS).hasSize(1);
        assertThat(POSTS.get(0).path("specs").path("packageDetails").path("itemsCount").asInt()).isEqualTo(2);
        assertThat(row(id).get("booking_verified_at")).isNotNull();

        // Eleven lines: refused (cap 10).
        Order big = deliveredOrder(a, "#3902", 11, 11);
        List<PortalService.SubmitLine> eleven = new ArrayList<>();
        for (int i = 0; i < 11; i++) eleven.add(new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement()));
        assertThat(portal.submit(a.slug(), tokens.issue(a.id(), big.id()), new PortalService.SubmitRequest(eleven,
            null, null, NASR, "exchange", null, false, null, null)).orElseThrow().outcome()).isEqualTo(PortalService.SubmitOutcome.INVALID);
    }

    @Test
    void l2_addToExisting_appendsItem_noNewReference_itemAddedEvent_refusedOnceDecided_lookupShowsOpenExchange() {
        Order o = deliveredOrder(a, "#3903", 2, 2);
        Req r1 = requested(a, o, 0, a.replacement());
        Map<String, Object> look = lookup(a, o);
        assertThat((Map<String, Object>) (Map) look.get("openExchange")).containsEntry("reference", r1.reference());
        assertThat(look.get("exchangeMaxItems")).isEqualTo(10);

        String token = tokens.issue(a.id(), o.id());
        PortalService.SubmitRequest add = new PortalService.SubmitRequest(List.of(
                new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement2())),
            null, null, null, null, null, null, null, null);
        PortalService.AddItemsResult res = portal.addItems(a.slug(), token, r1.reference(), add).orElseThrow();
        assertThat(res.outcome()).isEqualTo(PortalService.AddItemsOutcome.OK);
        assertThat(res.body()).containsEntry("reference", r1.reference()).containsEntry("itemsCount", 2);
        assertThat(count("SELECT COUNT(*) FROM return_requests WHERE tenant_id = ? AND order_id = ?", a.id(), o.id())).isEqualTo(1);
        assertThat(eventTypes(r1.id())).contains("item_added");

        jdbc.update("UPDATE return_requests SET status = 'approved', decided_at = now() WHERE id = ?", r1.id());
        assertThat(portal.addItems(a.slug(), token, r1.reference(), add).orElseThrow().outcome())
            .isEqualTo(PortalService.AddItemsOutcome.ALREADY_DECIDED);
        assertThat(lookup(a, o)).doesNotContainKey("openExchange");
    }

    @Test
    void l3_lookupOfAMergedReference_saysCombinedWith() {
        Order o = deliveredOrder(a, "#3904", 2, 2);
        Req r1 = requested(a, o, 0, a.replacement());
        Req r2 = requested(a, o, 1, a.replacement2());
        assertThat(lookup(a, o)).doesNotContainKey("combinedRequests");
        TenantContext.runAs(a.id(), () -> requests.approveTogether(r1.id(), List.of(r2.id()), a.owner()));
        assertThat(lookup(a, o).get("combinedRequests"))
            .isEqualTo(List.of(Map.of("reference", r2.reference(), "combinedWith", r1.reference())));
        assertThat(TenantContext.runAs(a.id(), () -> requests.detail(r2.id())).get("mergedInto"))
            .isEqualTo(Map.of("id", r1.id().toString(), "reference", r1.reference()));
    }

    // ── A: closing a booked exchange cancels its EXC order ───────────────────

    @Test
    void a1_closeEachReason_excCancelled_goneFromQueue_reservedPieceReleased_noShopifyWrite() {
        for (String reason : List.of("exchange_failed", "no_refund", "other", "rest_not_coming")) {
            Order o = deliveredOrder(a, "#40" + reason.length(), 1, 1);
            Req r = requested(a, o, 0, a.replacement());
            String tn = NEXT_TRACKING.get();
            TenantContext.runAs(a.id(), () -> { requests.approve(r.id(), a.owner()); return null; });
            booking.book(r.id(), a.id());
            UUID exc = jdbc.queryForObject("SELECT outbound_order_id FROM exchanges WHERE tracking_number = ?", UUID.class, tn);
            assertThat(queueOrderIds(a)).as(reason + ": pickable before").contains(exc);
            String piece = availablePiece(a.replacement());
            if ("other".equals(reason)) {   // picked (reserved) before the close
                TenantContext.set(a.id());
                try { assertThat(fulfill.scan(exc, "PC-" + piece, a.owner()).success()).isTrue(); } finally { TenantContext.clear(); }
            }
            TenantContext.set(a.id());
            try {
                if ("rest_not_coming".equals(reason)) requests.restNotComing(r.id(), a.owner());
                else requests.close(r.id(), reason, null, a.owner());
            } finally {
                TenantContext.clear();
            }
            assertThat(jdbc.queryForMap("SELECT status::text AS status, is_cancelled FROM orders WHERE id = ?", exc))
                .as(reason).containsEntry("status", "cancelled").containsEntry("is_cancelled", true);
            assertThat(queueOrderIds(a)).as(reason + ": gone from Pick & Pack").doesNotContain(exc);
            assertThat(jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, piece)).as(reason).isEqualTo("available");
            assertThat(eventTypes(r.id())).as(reason).contains("replacement_cancelled");
            NEXT_TRACKING.set(String.valueOf(ThreadLocalRandom.current().nextLong(7_000_000_000L, 7_999_999_999L)));
        }
        verify(shopifyGateway, never()).pushExchangeDispatch(anyString(), anyString(), anyString(), anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void a2_closeAfterPacking_notCancelled_alertRaised_cancelAfterUnpackOnly_bostaNotice() {
        Order o = deliveredOrder(a, "#4101", 1, 1);
        Req r = requested(a, o, 0, a.replacement());
        String tn = NEXT_TRACKING.get();
        TenantContext.runAs(a.id(), () -> { requests.approve(r.id(), a.owner()); return null; });
        booking.book(r.id(), a.id());
        UUID exc = jdbc.queryForObject("SELECT outbound_order_id FROM exchanges WHERE tracking_number = ?", UUID.class, tn);
        String piece = availablePiece(a.replacement());
        TenantContext.set(a.id());
        try {
            assertThat(fulfill.scan(exc, "PC-" + piece, a.owner()).success()).isTrue();
            fulfill.complete(exc, a.owner());
            requests.close(r.id(), "exchange_failed", null, a.owner());
        } finally {
            TenantContext.clear();
        }
        assertThat(jdbc.queryForObject("SELECT status::text FROM orders WHERE id = ?", String.class, exc)).isNotEqualTo("cancelled");
        assertThat(jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, piece)).isIn("packed", "awaiting_pickup");
        assertThat(eventTypes(r.id())).contains("replacement_not_cancelled");
        assertThat(problems(a, "closed_exchange_replacement_live")).extracting(e -> String.valueOf(e.get("reference")))
            .containsExactly(r.reference());
        Map<String, Object> d = TenantContext.runAs(a.id(), () -> requests.detail(r.id()));
        assertThat((Map<String, Object>) (Map) d.get("replacementToCancel")).containsEntry("orderId", exc.toString());
        assertThat(d).containsEntry("bostaWaybillToCancel", tn);
        // Still packed → "Cancel replacement order" refuses; nothing moves.
        TenantContext.set(a.id());
        try {
            assertThatThrownBy(() -> requests.cancelReplacement(r.id(), a.owner())).isInstanceOf(LookupExchangeException.class);
        } finally {
            TenantContext.clear();
        }
        assertThat(jdbc.queryForObject("SELECT status::text FROM orders WHERE id = ?", String.class, exc)).isNotEqualTo("cancelled");
    }

    // ── B: re-request after closing ──────────────────────────────────────────

    @Test
    void b1_closeThenResubmitSamePiece_accepted_noDuplicateFromTheClosedOne() {
        Order o = deliveredOrder(a, "#4201", 1, 1);
        Req r = requested(a, o, 0, a.replacement());
        jdbc.update("UPDATE return_requests SET status = 'approved', decided_at = now() WHERE id = ?", r.id());
        TenantContext.set(a.id());
        try { requests.close(r.id(), "other", null, a.owner()); } finally { TenantContext.clear(); }
        assertThat(jdbc.queryForMap("SELECT active, item_status FROM return_request_items WHERE request_id = ?", r.id()))
            .containsEntry("active", false).containsEntry("item_status", "not_coming");
        // A live Shopify return on the order: only a LIVE Traced request would make the pair a Duplicate.
        jdbc.update("INSERT INTO shopify_returns (tenant_id, store_id, return_gid, order_id, order_gid, status, raw) " +
                    "VALUES (?, ?, 'gid://shopify/Return/1', ?, 'gid://shopify/Order/1', 'OPEN', '{}'::jsonb)", a.id(), a.store(), o.id());

        PortalService.SubmitResult res = portal.submit(a.slug(), tokens.issue(a.id(), o.id()), new PortalService.SubmitRequest(List.of(
                new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement())),
            null, null, NASR, "exchange", null, false, null, null)).orElseThrow();
        assertThat(res.outcome()).isEqualTo(PortalService.SubmitOutcome.CREATED);
        assertThat(count("SELECT COUNT(*) FROM return_request_items WHERE piece_id = ? AND active", o.pieces().get(0))).isEqualTo(1);

        // The closed request never carries the Duplicate chip.
        Map<String, Object> closedRow = caseRows(a).stream().filter(x -> r.reference().equals(x.get("reference"))).findFirst().orElseThrow();
        assertThat(closedRow).doesNotContainKey("duplicate");
    }

    /**
     * Closed requests no longer block (B), but the portal still offers only pieces WITH the customer: a piece that came
     * back (return_pending_inspection) or is back in stock (available) is never offered or bound, even though its request
     * was closed and the piece still carries the order id. Positive control: the order's other, delivered piece.
     */
    @Test
    void b2_closedRequest_pieceBackInTheWarehouse_neverOfferedOrBound_deliveredSiblingStillIs() {
        int n = 0;
        for (String back : List.of("return_pending_inspection", "available")) {
            Order o = deliveredOrder(a, "#43" + (n++), 2, 1);
            Req r = requested(a, o, 0, a.replacement());
            jdbc.update("UPDATE return_requests SET status = 'approved', decided_at = now() WHERE id = ?", r.id());
            TenantContext.set(a.id());
            try { requests.close(r.id(), "other", null, a.owner()); } finally { TenantContext.clear(); }
            jdbc.update("UPDATE pieces SET status = ?::piece_status WHERE id = ?", back, o.pieces().get(0));

            Map<String, Object> line = ((List<Map<String, Object>>) lookup(a, o).get("lines")).get(0);
            assertThat(line).as(back).containsEntry("deliveredQuantity", 1).containsEntry("returnableQuantity", 1);

            String token = tokens.issue(a.id(), o.id());
            PortalService.SubmitRequest both = new PortalService.SubmitRequest(List.of(
                    new PortalService.SubmitLine(a.original(), 2, "wrong_size", null, List.of(), null)),
                null, null, NASR, "refund", null, false, null, null);
            assertThat(portal.submit(a.slug(), token, both).orElseThrow().outcome()).as(back)
                .isEqualTo(PortalService.SubmitOutcome.INVALID);

            PortalService.SubmitResult one = portal.submit(a.slug(), token, new PortalService.SubmitRequest(List.of(
                    new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement())),
                null, null, NASR, "exchange", null, false, null, null)).orElseThrow();
            assertThat(one.outcome()).as(back).isEqualTo(PortalService.SubmitOutcome.CREATED);
            assertThat(jdbc.queryForList("SELECT piece_id FROM return_request_items WHERE active AND tenant_id = ? AND piece_id IN (?, ?)",
                String.class, a.id(), o.pieces().get(0), o.pieces().get(1))).as(back).containsExactly(o.pieces().get(1));
        }
    }

    /**
     * A generic-courier (non-Bosta) order: exchanges are offered, but the lookup carries NO exchangeMaxItems (nor
     * openExchange) and a submission stays single-item. Positive control: one line is accepted.
     */
    @Test
    void l4_genericCourierOrder_noExchangeMaxItems_singleItemOnly() {
        Order o = deliveredOrder(a, "#3905", 2, 2);
        jdbc.update("UPDATE shipments SET provider = 'generic', tracking_key = tracking_number, carrier_name = 'Aramex' " +
                    "WHERE order_id = ?", o.id());
        jdbc.update("UPDATE tenants SET portal_generic_returns_enabled = true WHERE id = ?", a.id());
        try {
            requested(a, o, 0, a.replacement());
            Map<String, Object> look = lookup(a, o);
            assertThat(((List<Map<String, Object>>) look.get("lines")).get(0)).containsKey("exchangeOptions");
            assertThat(look).doesNotContainKey("exchangeMaxItems").doesNotContainKey("openExchange");

            Order o2 = deliveredOrder(a, "#3906", 2, 2);
            jdbc.update("UPDATE shipments SET provider = 'generic', tracking_key = tracking_number, carrier_name = 'Aramex' " +
                        "WHERE order_id = ?", o2.id());
            String token = tokens.issue(a.id(), o2.id());
            PortalService.SubmitRequest two = new PortalService.SubmitRequest(List.of(
                    new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement()),
                    new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement2())),
                null, null, null, "exchange", null, false, null, null);
            assertThat(portal.submit(a.slug(), token, two).orElseThrow().outcome()).isEqualTo(PortalService.SubmitOutcome.INVALID);
            PortalService.SubmitResult one = portal.submit(a.slug(), token, new PortalService.SubmitRequest(List.of(
                    new PortalService.SubmitLine(a.original(), 1, "wrong_size", null, List.of(), a.replacement())),
                null, null, null, "exchange", null, false, null, null)).orElseThrow();
            assertThat(one.outcome()).as(String.valueOf(one.body())).isEqualTo(PortalService.SubmitOutcome.CREATED);
        } finally {
            jdbc.update("UPDATE tenants SET portal_generic_returns_enabled = false WHERE id = ?", a.id());
        }
    }

    // ── X: cross-tenant on app_user, same-tenant positive control ────────────

    @Test
    void x1_appUser_mergeAcrossTenants_404_sameTenant_merges() {
        DataSource ds = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        JdbcTemplate appJdbc = new JdbcTemplate(ds);
        TransactionTemplate appTx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        Order oa = deliveredOrder(a, "#4301", 2, 2);
        Req mine1 = requested(a, oa, 0, a.replacement());
        Req mine2 = requested(a, oa, 1, a.replacement2());
        Order ob = deliveredOrder(b, "#4301", 1, 1);
        Req theirs = requested(b, ob, 0, b.replacement());

        assertThatThrownBy(() -> TenantContext.runAs(a.id(), () -> appTx.execute(s ->
                new RequestMerge(appJdbc).merge(a.id(), List.of(mine1.id(), theirs.id()), a.owner()))))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
        assertThat(count("SELECT COUNT(*) FROM return_request_items WHERE request_id = ?", theirs.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status::text FROM return_requests WHERE id = ?", String.class, theirs.id())).isEqualTo("requested");
        // The other tenant's request never appears in A's same-order facts either.
        Map<UUID, RequestMerge.SameOrder> crossFacts = TenantContext.runAs(a.id(), () -> appTx.execute(s ->
            new RequestMerge(appJdbc).sameOrder(a.id(), List.of(theirs.id()))));
        assertThat(crossFacts).isEmpty();

        UUID survivor = TenantContext.runAs(a.id(), () -> appTx.execute(s ->
            new RequestMerge(appJdbc).merge(a.id(), List.of(mine1.id(), mine2.id()), a.owner())));
        assertThat(survivor).isEqualTo(mine1.id());
        assertThat(count("SELECT COUNT(*) FROM return_request_items WHERE request_id = ?", mine1.id())).isEqualTo(2);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Tenant tenant(String name, String slug, String key) {
        UUID id = UUID.randomUUID(), store = UUID.randomUUID(), owner = UUID.randomUUID(), location = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled, portal_pickup_booking, portal_pickup_booking_since, " +
                    "    portal_exchanges_enabled, portal_exchanges_since) " +
                    "VALUES (?, ?, ?, true, true, now() - interval '2 days', true, now() - interval '1 day')", id, name, slug);
        jdbc.update("INSERT INTO stores (id, tenant_id, shop_domain, status, import_status, access_token_scopes) " +
                    "VALUES (?, ?, ?, 'connected', 'idle', 'read_orders,write_inventory,read_products,write_locations,read_locations')",
            store, id, slug + ".myshopify.com");
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) VALUES (?, ?, 'Owner', ?, 'h', 'owner', true)",
            owner, id, "owner-" + owner + "@test.local");
        jdbc.update("INSERT INTO courier_accounts (id, tenant_id, provider, api_key_encrypted, webhook_secret, status, " +
                    "    return_business_location_id, return_business_location_name) " +
                    "VALUES (gen_random_uuid(), ?, 'bosta', ?, ?, 'active', ?, 'Maadi Warehouse')",
            id, encryption.encrypt(key), "hash-" + slug, "loc-" + slug);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, shopify_location_id, shopify_sync_status, is_fulfillment) " +
                    "VALUES (?, ?, 'Main Warehouse', ?, 'linked', true)", location, id,
            "storm-m".equals(slug) ? TRACED_GID : TRACED_GID + slug.length());
        UUID product = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Raw Denim', 'active')",
            product, id, store, "gid://shopify/Product/" + slug);
        UUID original = variant(id, product, "34", "300");
        UUID original2 = variant(id, product, "36", "300");
        UUID replacement = variant(id, product, "38", "390");
        UUID replacement2 = variant(id, product, "40", "390");
        return new Tenant(id, store, original, original2, replacement, replacement2, owner, location, slug);
    }

    private UUID variant(UUID tenant, UUID product, String title, String price) {
        UUID v = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, price) VALUES (?, ?, ?, ?, ?, ?, ?::numeric)",
            v, tenant, product, "gid://shopify/ProductVariant/" + v, title, "SKU-" + v.toString().substring(0, 6), price);
        return v;
    }

    /** Delivered order with {@code pieces} delivered pieces of the original variant, plus replacement stock of both replacements. */
    private Order deliveredOrder(Tenant t, String number, int pieces, int replacementStock) {
        UUID order = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at, " +
            "    customer_name, customer_phone, pii_source) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, 'cod'::order_payment_method, now(), 'Mona Placeholder', '01000000001', 'bosta') RETURNING id",
            UUID.class, t.id(), t.store(), "gid://shopify/Order/" + UUID.randomUUID(), number);
        String raw = "{\"type\":{\"code\":10,\"value\":\"Send\"}," +
            "\"dropOffAddress\":{\"firstLine\":\"12 Placeholder Street, Block 4\",\"secondLine\":\"Near the pharmacy\"," +
            "\"buildingNumber\":\"12\",\"floor\":\"3\",\"apartment\":\"7\",\"city\":{\"_id\":\"" + CAIRO + "\",\"name\":\"Cairo\"}," +
            "\"district\":{\"_id\":\"" + NASR + "\",\"name\":\"Nasr City\"}}," +
            "\"receiver\":{\"firstName\":\"Mona\",\"lastName\":\"Placeholder\",\"fullName\":\"Mona Placeholder\",\"phone\":\"+201000000001\"}}";
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, delivered_at, raw) " +
                    "VALUES (?, ?, 'bosta', ?, 'delivered'::shipment_internal_state, 'forward', now() - interval '2 days', ?::jsonb)",
            t.id(), order, String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 1_999_999_999L)), raw);
        UUID item = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, ?)",
                    item, t.id(), order, t.original(), pieces);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < pieces; i++) {
            String piece = UlidGenerator.generate();
            jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, last_event_at, created_at) " +
                        "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'delivered'::piece_status, ?, now(), " +
                        "        now() + make_interval(secs => ?))",
                        piece, t.id(), t.original(), "PC-" + piece, piece, order, i);
            jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')", t.id(), item, piece);
            ids.add(piece);
        }
        for (UUID v : List.of(t.replacement(), t.replacement2())) {
            for (int i = 0; i < replacementStock; i++) {
                String s = UlidGenerator.generate();
                jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'available'::piece_status, ?)",
                            s, t.id(), v, "PC-" + s, s, t.location());
            }
        }
        return new Order(order, number, ids);
    }

    /** A requested request on piece {@code idx} of the order: an exchange to {@code replacement}, or a refund (null). */
    private Req requested(Tenant t, Order o, int idx, UUID replacement) {
        String reference = "RR-" + ref();
        UUID id = jdbc.queryForObject(
            "INSERT INTO return_requests (tenant_id, order_id, type, status, reference, pickup_city_id, pickup_city_name, " +
            "    pickup_district_id, pickup_district_name, refund_fallback_ok, created_at) " +
            "VALUES (?, ?, ?, 'requested'::return_request_status, ?, ?, 'Cairo', ?, 'Nasr City - 7th District', true, " +
            "        now() + make_interval(secs => ?)) RETURNING id",
            UUID.class, t.id(), o.id(), replacement == null ? "refund" : "exchange", reference, CAIRO, NASR, idx);
        jdbc.update("INSERT INTO return_request_items (tenant_id, request_id, piece_id, variant_id, reason_code, replacement_variant_id) " +
                    "VALUES (?, ?, ?, ?, 'wrong_size', ?)",
            t.id(), id, o.pieces().get(idx), t.original(), replacement);
        return new Req(id, reference, o.id(), o.pieces().get(idx));
    }

    /** Frozen exchange amounts: fee + difference (value 100). */
    private void amounts(Req r, String fee, String diff, boolean waived) {
        java.math.BigDecimal net = new java.math.BigDecimal(fee).add(new java.math.BigDecimal(diff));
        jdbc.update("INSERT INTO return_request_amounts (request_id, tenant_id, currency, original_unit_price, original_price_source, " +
                    "    item_value, fee_kind, fee_amount, fee_rule_snapshot, fee_waived, collect_cod, customer_owed, lines, " +
                    "    replacement_unit_price, price_difference) " +
                    "VALUES (?, (SELECT tenant_id FROM return_requests WHERE id = ?), 'EGP', 100, 'stored', 100, 'exchange', ?::numeric, " +
                    "    '{}'::jsonb, ?, ?, 0, ?::jsonb, 140, ?::numeric)",
            r.id(), r.id(), fee, waived, net, "[{\"key\":\"line-" + r.reference() + "\"}]", diff);
    }

    private void assertMergeRefused(Req first, Req second, String code) {
        TenantContext.set(a.id());
        try {
            assertThatThrownBy(() -> requests.approveTogether(first.id(), List.of(second.id()), a.owner()))
                .isInstanceOfSatisfying(RequestMergeException.class, e -> assertThat(e.errorCode()).isEqualTo(code));
        } finally {
            TenantContext.clear();
        }
        assertThat(count("SELECT COUNT(*) FROM return_request_items WHERE request_id = ?", second.id())).as(code).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> caseRows(Tenant t) {
        return TenantContext.runAs(t.id(), () -> new TransactionTemplate(txm).execute(s ->
            (List<Map<String, Object>>) cases.list(new ReturnCaseService.Filter(null, null, null, null), null, 50).get("items")));
    }

    private List<UUID> queueOrderIds(Tenant t) {
        List<Map<String, Object>> q = TenantContext.runAs(t.id(), () -> new TransactionTemplate(txm).execute(s -> fulfill.getQueue()));
        List<UUID> ids = new ArrayList<>();
        for (Map<String, Object> row : q) {
            Object id = row.containsKey("orderId") ? row.get("orderId") : row.get("id");
            if (id != null) ids.add(UUID.fromString(id.toString()));
        }
        return ids;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lookup(Tenant t, Order o) {
        PortalService.LookupResult r = portal.lookup(t.slug(), o.number(), "01000000001").orElseThrow();
        assertThat(r.outcome()).isEqualTo(PortalService.Outcome.SUCCESS);
        return r.body();
    }

    private String availablePiece(UUID variant) {
        return jdbc.queryForObject("SELECT id FROM pieces WHERE variant_id = ? AND status = 'available' ORDER BY id LIMIT 1",
            String.class, variant);
    }

    private static String ref() {
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(ThreadLocalRandom.current().nextInt(alphabet.length())));
        return sb.toString();
    }

    private void awaitTrigger(String triggerType, String piece) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Integer done = jdbc.queryForObject("SELECT COUNT(*) FROM shopify_inventory_adjustments " +
                "WHERE trigger_type = ? AND split_part(trigger_id, ':', 1) = ? AND status <> 'pending'", Integer.class, triggerType, piece);
            if (done != null && done >= 1) return;
            Thread.sleep(50);
        }
        throw new AssertionError("timed out waiting for " + triggerType + " on " + piece);
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.queryForMap("SELECT status::text AS status, booking_status, booking_error, bosta_tracking_number, " +
            "booking_verified_at FROM return_requests WHERE id = ?", id);
    }

    private List<String> eventTypes(UUID requestId) {
        return jdbc.queryForList("SELECT event_type FROM return_request_events WHERE request_id = ? ORDER BY occurred_at, id",
            String.class, requestId);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    @SuppressWarnings("unchecked")
    private void assertEnqueuedFor(UUID requestId, UUID tenantId) {
        ArgumentCaptor<IocJobLambda> captor = ArgumentCaptor.forClass(IocJobLambda.class);
        verify(jobScheduler, times(1)).enqueue(captor.capture());
        ReturnPickupBookingJob job = mock(ReturnPickupBookingJob.class);
        try {
            captor.getValue().accept(job);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        verify(job).book(requestId, tenantId);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> problems(Tenant t, String type) {
        return TenantContext.runAs(t.id(), () -> new TransactionTemplate(txm).execute(s ->
            (List<Map<String, Object>>) exceptions.listExceptions(type, null, 0, 100).get("items")));
    }
}
