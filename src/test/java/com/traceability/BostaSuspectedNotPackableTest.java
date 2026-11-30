package com.traceability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaDelivery;
import com.traceability.integrations.bosta.BostaDeletionService;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.inventory.FulfillService;
import com.traceability.inventory.PackCompleter;
import com.traceability.inventory.PackSessionStore;
import com.traceability.inventory.ShipmentLinkService;
import com.traceability.inventory.WaybillResolver;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * S1 (ClickUp 123ru7v34j5) — a Bosta waybill SUSPECTED deleted (one "Delivery not found": provider_not_found_at set,
 * provider_deleted_at NULL, still 'created') is never packed, on every pack path. Each test refuses a suspected leg AND
 * packs a live, unsuspected Bosta leg of the SAME tenant (the positive control). Bare numeric 10-digit tracking numbers
 * (PackFixtures) — plus a hub-prefixed scan of one.
 *
 *   sp1 waybill session open: NOT_PACKABLE / SUSPECTED_IN_BOSTA with the S1 copy (bare and hub-prefixed scan); a live
 *       waybill of the same tenant opens; a confirmed one keeps its own sub-reason and copy
 *   sp2 queue mode scan: WAYBILL_SUSPECTED_IN_BOSTA (EN + AR), nothing reserved; the live order scans
 *   sp3 queue mode complete: 409 WAYBILL_SUSPECTED_IN_BOSTA, nothing packed; the live order completes
 *   sp4 queue mode link (packer scan): 409 WAYBILL_SUSPECTED_IN_BOSTA, not linked; the live order links
 *   sp5 mid-session: the open waybill turns suspected → the next piece scan sets the order aside (reason
 *       'deleted_in_bosta'), its pieces back on the shelf
 *   sp6 mid-session: suspected after the last piece was reserved → completeAndLink fails whole (CompleteFailed
 *       WAYBILL_SUSPECTED_IN_BOSTA), nothing packed or linked, the order still open
 *   sp7 guard (unchanged behaviour): linkAtMapTime (exchange mapping, not packing) still links on a suspected leg
 *   sp8 recovery: the suspect re-check finds the delivery → suspicion cleared → the waybill opens again
 *   sp9 internal exchange replacement order (internal:exchange:, Bosta type-30 leg) suspected: refused on session open,
 *       mid-session piece scan, complete, queue scan and queue complete; a live type-30 exchange of the same tenant packs
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BostaSuspectedNotPackableTest {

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

    static final String KEY = "bosta-key-sp";
    static final String SUSPECTED_EN = "Bosta may have deleted this waybill — put it to one side and give it to a manager.";
    static final String SUSPECTED_AR = "قد تكون Bosta حذفت هذه البوليصة — ضعها جانباً وسلّمها للمدير.";

    @LocalServerPort int port;
    @Autowired TestRestTemplate      rest;
    @Autowired JdbcTemplate          jdbc;
    @Autowired JwtService            jwt;
    @Autowired EncryptionService     encryption;
    @Autowired ObjectMapper          mapper;
    @Autowired BostaDeletionService  deletion;
    @Autowired FulfillService        fulfill;
    @Autowired WaybillResolver       resolver;
    @Autowired PackSessionStore      packStore;
    @Autowired PackCompleter         completer;
    @Autowired ShipmentLinkService   shipmentLink;
    @MockBean  BostaGateway          gateway;
    @MockBean  JobScheduler          jobScheduler;

    @BeforeEach void resetBosta() { reset(gateway); }
    @AfterEach  void clear()      { TenantContext.clear(); }

    /** A tenant with an active Bosta account, a packer and one variant. */
    final class Shop {
        final PackFixtures f;
        final UUID packer, variant;
        Shop(String name, String mode) {
            f = new PackFixtures(jdbc, name);
            jdbc.update("UPDATE tenants SET pick_pack_mode = ? WHERE id = ?", mode, f.tenant);
            jdbc.update("INSERT INTO courier_accounts (tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
                        "VALUES (?, 'bosta', ?, ?, 'active')", f.tenant, encryption.encrypt(KEY), "wh-" + f.tenant);
            packer = f.user("Mona", "worker");
            variant = f.variant("Linen shirt", "LS-" + name, null);
        }
        /** One unit, its piece on the shelf, a 'created' Bosta forward leg (bare numeric tracking number). */
        Order order(String number) {
            UUID id = f.order(number, 1);
            f.item(id, variant, 1);
            String tn = f.forward(id);
            String piece = f.piece(variant, packer);
            return new Order(id, number, tn, jdbc.queryForObject("SELECT id FROM shipments WHERE tracking_number = ?", UUID.class, tn), piece);
        }
        String token() { return jwt.issueAccessToken(packer, f.tenant, "worker"); }
    }

    record Order(UUID id, String number, String tracking, UUID shipment, String piece) {}

    // ── sp1 waybill session open ─────────────────────────────────────────────

    @Test
    void sp1_waybillSessionOpen_suspectedRefused_liveOpens() {
        Shop s = new Shop("SP1", "waybill_scan");
        Order sus = s.order("#5101");
        Order live = s.order("#5102");
        Order dead = s.order("#5103");
        suspect(sus.shipment(), 5);
        jdbc.update("UPDATE shipments SET provider_deleted_at = now(), provider_deleted_reason = 'deleted_in_bosta', " +
            "provider_not_found_at = LOCALTIMESTAMP WHERE id = ?", dead.shipment());
        TenantContext.set(s.f.tenant);

        for (String scan : new String[]{sus.tracking(), "D-07-" + sus.tracking()}) {
            WaybillResolver.Resolution r = resolver.resolve(scan, s.packer);
            assertThat(r.code()).as(scan).isEqualTo(WaybillResolver.Code.NOT_PACKABLE);
            assertThat(r.detail()).isEqualTo("SUSPECTED_IN_BOSTA");
            assertThat(r.messageEn()).isEqualTo(SUSPECTED_EN);
            assertThat(r.messageAr()).isEqualTo(SUSPECTED_AR);
            assertThat(r.orderId()).isEqualTo(sus.id());
        }
        WaybillResolver.Resolution d = resolver.resolve(dead.tracking(), s.packer);
        assertThat(d.detail()).as("confirmed keeps its own reason and copy").isEqualTo("DELETED_IN_BOSTA");
        assertThat(d.messageEn()).contains("was deleted in Bosta");

        assertThat(resolver.resolve(live.tracking(), s.packer).code()).as("positive control").isEqualTo(WaybillResolver.Code.OPEN);
        TenantContext.clear();

        // Through the session endpoint as well: rejected, nothing claimed; the live waybill opens.
        UUID session = startSession(s);
        Map<?, ?> refused = pack(s, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", sus.tracking())).getBody();
        assertThat(refused.get("result")).isEqualTo("rejected");
        assertThat(refused.get("subReason")).isEqualTo("SUSPECTED_IN_BOSTA");
        assertThat(pack(s, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", live.tracking())).getBody().get("result"))
            .isEqualTo("opened");
    }

    // ── sp2 / sp3 / sp4 queue mode ───────────────────────────────────────────

    @Test
    void sp2_queueScan_suspectedRefused_liveScans() {
        Shop s = new Shop("SP2", "order_queue");
        Order sus = s.order("#5201");
        Order live = s.order("#5202");
        suspect(sus.shipment(), 5);
        TenantContext.set(s.f.tenant);

        FulfillService.ScanResult r = fulfill.scan(sus.id(), sus.piece(), s.packer);
        assertThat(r.success()).isFalse();
        assertThat(r.code()).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(r.message()).isEqualTo(SUSPECTED_EN);
        assertThat(r.messageAr()).isEqualTo(SUSPECTED_AR);
        assertThat(pieceStatus(s, sus.piece())).isEqualTo("available");

        FulfillService.ScanResult ok = fulfill.scan(live.id(), live.piece(), s.packer);
        assertThat(ok.success()).as("positive control: " + ok.code()).isTrue();
        assertThat(pieceStatus(s, live.piece())).isEqualTo("reserved");
    }

    @Test
    void sp3_queueComplete_suspectedAfterTheScan_refused409_liveCompletes() {
        Shop s = new Shop("SP3", "order_queue");
        Order sus = s.order("#5301");
        Order live = s.order("#5302");
        TenantContext.set(s.f.tenant);
        assertThat(fulfill.scan(sus.id(), sus.piece(), s.packer).success()).isTrue();      // scanned while live
        assertThat(fulfill.scan(live.id(), live.piece(), s.packer).success()).isTrue();
        TenantContext.clear();
        suspect(sus.shipment(), 5);                                                         // then Bosta says not found

        ResponseEntity<Map> refused = fulfillApi(s, "/" + sus.id() + "/complete", null);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody().get("code")).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(refused.getBody().get("message_en")).isEqualTo(SUSPECTED_EN);
        assertThat(refused.getBody().get("message_ar")).isEqualTo(SUSPECTED_AR);
        assertThat(pieceStatus(s, sus.piece())).as("nothing packed").isEqualTo("reserved");
        assertThat(orderStatus(sus.id())).isNotEqualTo("packed");

        assertThat(fulfillApi(s, "/" + live.id() + "/complete", null).getStatusCode().is2xxSuccessful())
            .as("positive control").isTrue();
        assertThat(pieceStatus(s, live.piece())).isEqualTo("packed");
    }

    @Test
    void sp4_queueLink_suspectedRefused409_notLinked_liveLinks() {
        Shop s = new Shop("SP4", "order_queue");
        Order sus = s.order("#5401");
        Order live = s.order("#5402");
        TenantContext.set(s.f.tenant);
        for (Order o : new Order[]{sus, live}) {
            assertThat(fulfill.scan(o.id(), o.piece(), s.packer).success()).isTrue();
            assertThat(fulfill.complete(o.id(), s.packer)).isEqualTo(1);
        }
        TenantContext.clear();
        suspect(sus.shipment(), 5);                                                         // packed, then suspected

        ResponseEntity<Map> refused = fulfillApi(s, "/" + sus.id() + "/link", Map.of("trackingNumber", sus.tracking()));
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody().get("code")).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(orderStatus(sus.id())).isEqualTo("packed");
        assertThat(pieceStatus(s, sus.piece())).isEqualTo("packed");
        assertThat(count("SELECT COUNT(*) FROM piece_events WHERE order_id = ? AND event_type = 'tracking_linked'", sus.id())).isZero();

        ResponseEntity<Map> ok = fulfillApi(s, "/" + live.id() + "/link", Map.of("trackingNumber", live.tracking()));
        assertThat(ok.getStatusCode().is2xxSuccessful()).as("positive control: " + ok.getBody()).isTrue();
        assertThat(orderStatus(live.id())).isEqualTo("awaiting_pickup");
    }

    // ── sp5 / sp6 mid-session ────────────────────────────────────────────────

    @Test
    void sp5_midSession_suspectedAfterOpen_nextPieceScanSetsAside() {
        Shop s = new Shop("SP5", "waybill_scan");
        UUID variant2 = s.f.variant("Wide trousers", "WT-SP5", null);
        UUID o = s.f.order("#5501", 1);
        s.f.item(o, variant2, 2);
        String tn = s.f.forward(o);
        String p1 = s.f.piece(variant2, s.packer), p2 = s.f.piece(variant2, s.packer);
        UUID session = startSession(s);
        assertThat(pack(s, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", tn)).getBody().get("result")).isEqualTo("opened");
        assertThat(pack(s, HttpMethod.POST, "/" + session + "/orders/" + o + "/scan", Map.of("code", p1)).getBody().get("status"))
            .isEqualTo("scanned");

        suspect(jdbc.queryForObject("SELECT id FROM shipments WHERE tracking_number = ?", UUID.class, tn), 1);

        Map<?, ?> r = pack(s, HttpMethod.POST, "/" + session + "/orders/" + o + "/scan", Map.of("code", p2)).getBody();
        assertThat(r.get("status")).isEqualTo("rejected");
        assertThat(((Map<?, ?>) r.get("scan")).get("code")).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(r.get("order")).as("the order is no longer open").isNull();
        assertThat(jdbc.queryForObject("SELECT reason FROM pack_session_orders WHERE order_id = ? AND outcome = 'set_aside'",
            String.class, o)).isEqualTo("deleted_in_bosta");
        assertThat(jdbc.queryForList("SELECT status::text FROM pieces WHERE short_code IN (?, ?) AND tenant_id = ?",
            String.class, p1, p2, s.f.tenant)).containsOnly("available");

        // Positive control on the same tenant: a live waybill opens and packs in the same session.
        Order live = s.order("#5502");
        assertThat(pack(s, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", live.tracking())).getBody().get("result"))
            .isEqualTo("opened");
        assertThat(pack(s, HttpMethod.POST, "/" + session + "/orders/" + live.id() + "/scan", Map.of("code", live.piece()))
            .getBody().get("status")).isEqualTo("completed");
    }

    @Test
    void sp6_midSession_suspectedBeforeComplete_completeFailsWhole() {
        Shop s = new Shop("SP6", "waybill_scan");
        Order o = s.order("#5601");
        UUID session = startSession(s);
        assertThat(pack(s, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", o.tracking())).getBody().get("result"))
            .isEqualTo("opened");
        // The last piece is reserved (the store's own scan — no auto-complete), then Bosta says "not found".
        TenantContext.set(s.f.tenant);
        assertThat(packStore.scanPiece(session, o.id(), o.piece(), s.packer).success()).isTrue();
        TenantContext.clear();
        suspect(o.shipment(), 1);

        TenantContext.set(s.f.tenant);
        PackCompleter.CompleteFailed e = org.junit.jupiter.api.Assertions.assertThrows(PackCompleter.CompleteFailed.class,
            () -> completer.completeAndLink(session, o.id(), s.packer));
        assertThat(e.code()).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(e.getMessage()).isEqualTo(SUSPECTED_EN);
        TenantContext.clear();
        assertThat(pieceStatus(s, o.piece())).as("nothing packed").isEqualTo("reserved");
        assertThat(orderStatus(o.id())).isNotIn("packed", "awaiting_pickup");
        assertThat(count("SELECT COUNT(*) FROM piece_events WHERE order_id = ? AND event_type IN ('pack', 'tracking_linked')", o.id()))
            .isZero();
        assertThat(jdbc.queryForObject("SELECT current_order_id FROM pack_sessions WHERE id = ?", UUID.class, session))
            .as("the order stays open in the session").isEqualTo(o.id());
    }

    // ── sp7 mapping guard ────────────────────────────────────────────────────

    @Test
    void sp7_linkAtMapTime_stillLinksASuspectedLeg_asToday() throws Exception {
        Shop s = new Shop("SP7", "order_queue");
        Order o = s.order("#5701");
        suspect(o.shipment(), 5);
        java.lang.reflect.Method m = ShipmentLinkService.class.getDeclaredMethod("linkAtMapTime", UUID.class, String.class, UUID.class);
        m.setAccessible(true);
        TenantContext.set(s.f.tenant);
        Object out = m.invoke(shipmentLink, o.id(), o.tracking(), s.packer);
        TenantContext.clear();
        assertThat(out).as("linked (verify branch), no refusal").isNotNull();
        assertThat(count("SELECT COUNT(*) FROM shipments WHERE order_id = ?", o.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT provider_not_found_at IS NOT NULL FROM shipments WHERE id = ?", Boolean.class,
            o.shipment())).as("still suspected — mapping changes nothing about it").isTrue();
    }

    // ── sp8 recovery ─────────────────────────────────────────────────────────

    @Test
    void sp8_recovery_suspectFoundOnRecheck_packableAgain() {
        Shop s = new Shop("SP8", "waybill_scan");
        Order o = s.order("#5801");
        suspect(o.shipment(), 31);                                 // due for the 30-minute re-check
        TenantContext.set(s.f.tenant);
        assertThat(resolver.resolve(o.tracking(), s.packer).detail()).isEqualTo("SUSPECTED_IN_BOSTA");
        TenantContext.clear();

        when(gateway.fetchDelivery(eq(KEY), eq(o.tracking())))
            .thenReturn(new BostaDelivery(o.tracking(), 10, "SEND", 0, o.number(), null, mapper.createObjectNode()));
        TenantContext.runAs(s.f.tenant, () -> deletion.recheckSuspects(s.f.tenant, KEY));

        Map<String, Object> row = jdbc.queryForMap(
            "SELECT provider_not_found_at, last_not_found_at, not_found_count FROM shipments WHERE id = ?", o.shipment());
        assertThat(row.get("provider_not_found_at")).isNull();
        assertThat(row.get("last_not_found_at")).isNull();
        assertThat(row.get("not_found_count")).isEqualTo(0);
        TenantContext.set(s.f.tenant);
        assertThat(resolver.resolve(o.tracking(), s.packer).code()).isEqualTo(WaybillResolver.Code.OPEN);
        assertThat(fulfill.scan(o.id(), o.piece(), s.packer).success()).isTrue();
    }

    // ── sp9 internal exchange replacement (Bosta type 30) ────────────────────

    @Test
    void sp9_internalExchangeOrder_suspectedType30Leg_refusedOnEveryPackPath_liveExchangePacks() {
        // Waybill-scan tenant: session open, mid-session piece scan, complete.
        Shop w = new Shop("SP9W", "waybill_scan");
        Order openSus  = exchangeOrder(w, "#EX-9101");
        Order scanSus  = exchangeOrder(w, "#EX-9102");
        Order compSus  = exchangeOrder(w, "#EX-9103");
        Order wLive    = exchangeOrder(w, "#EX-9104");
        UUID variant2 = w.f.variant("Wide trousers", "WT-SP9", null);
        jdbc.update("UPDATE order_items SET quantity = 2, variant_id = ? WHERE order_id = ?", variant2, scanSus.id());
        String s1 = w.f.piece(variant2, w.packer), s2 = w.f.piece(variant2, w.packer);
        suspect(openSus.shipment(), 5);

        TenantContext.set(w.f.tenant);
        WaybillResolver.Resolution r = resolver.resolve(openSus.tracking(), w.packer);
        assertThat(r.code()).isEqualTo(WaybillResolver.Code.NOT_PACKABLE);
        assertThat(r.detail()).isEqualTo("SUSPECTED_IN_BOSTA");
        assertThat(r.messageEn()).isEqualTo(SUSPECTED_EN);
        TenantContext.clear();

        UUID session = startSession(w);
        Map<?, ?> refused = pack(w, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", openSus.tracking())).getBody();
        assertThat(refused.get("result")).isEqualTo("rejected");
        assertThat(refused.get("subReason")).isEqualTo("SUSPECTED_IN_BOSTA");

        // Mid-session piece scan: opened while live, then suspected → set aside.
        assertThat(pack(w, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", scanSus.tracking())).getBody().get("result"))
            .isEqualTo("opened");
        assertThat(pack(w, HttpMethod.POST, "/" + session + "/orders/" + scanSus.id() + "/scan", Map.of("code", s1)).getBody()
            .get("status")).isEqualTo("scanned");
        suspect(scanSus.shipment(), 1);
        Map<?, ?> scanned = pack(w, HttpMethod.POST, "/" + session + "/orders/" + scanSus.id() + "/scan", Map.of("code", s2)).getBody();
        assertThat(scanned.get("status")).isEqualTo("rejected");
        assertThat(((Map<?, ?>) scanned.get("scan")).get("code")).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(jdbc.queryForObject("SELECT reason FROM pack_session_orders WHERE order_id = ? AND outcome = 'set_aside'",
            String.class, scanSus.id())).isEqualTo("deleted_in_bosta");
        assertThat(jdbc.queryForList("SELECT status::text FROM pieces WHERE short_code IN (?, ?) AND tenant_id = ?",
            String.class, s1, s2, w.f.tenant)).containsOnly("available");

        // Positive control: a live type-30 exchange leg on the same tenant opens and packs.
        assertThat(pack(w, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", wLive.tracking())).getBody().get("result"))
            .as("positive control").isEqualTo("opened");
        assertThat(pack(w, HttpMethod.POST, "/" + session + "/orders/" + wLive.id() + "/scan", Map.of("code", wLive.piece()))
            .getBody().get("status")).isEqualTo("completed");

        // Complete: last piece reserved while live, then suspected → CompleteFailed, nothing packed.
        assertThat(pack(w, HttpMethod.POST, "/" + session + "/waybill", Map.of("code", compSus.tracking())).getBody().get("result"))
            .isEqualTo("opened");
        TenantContext.set(w.f.tenant);
        assertThat(packStore.scanPiece(session, compSus.id(), compSus.piece(), w.packer).success()).isTrue();
        TenantContext.clear();
        suspect(compSus.shipment(), 1);
        TenantContext.set(w.f.tenant);
        PackCompleter.CompleteFailed e = org.junit.jupiter.api.Assertions.assertThrows(PackCompleter.CompleteFailed.class,
            () -> completer.completeAndLink(session, compSus.id(), w.packer));
        assertThat(e.code()).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        TenantContext.clear();
        assertThat(pieceStatus(w, compSus.piece())).isEqualTo("reserved");
        assertThat(count("SELECT COUNT(*) FROM piece_events WHERE order_id = ? AND event_type IN ('pack', 'tracking_linked')",
            compSus.id())).isZero();

        // Queue-mode tenant: scan and complete.
        Shop q = new Shop("SP9Q", "order_queue");
        Order qScan = exchangeOrder(q, "#EX-9201");
        Order qComp = exchangeOrder(q, "#EX-9202");
        Order qLive = exchangeOrder(q, "#EX-9203");
        suspect(qScan.shipment(), 5);
        TenantContext.set(q.f.tenant);
        FulfillService.ScanResult sr = fulfill.scan(qScan.id(), qScan.piece(), q.packer);
        assertThat(sr.success()).isFalse();
        assertThat(sr.code()).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(sr.message()).isEqualTo(SUSPECTED_EN);
        assertThat(pieceStatus(q, qScan.piece())).isEqualTo("available");
        assertThat(fulfill.scan(qComp.id(), qComp.piece(), q.packer).success()).isTrue();     // scanned while live
        assertThat(fulfill.scan(qLive.id(), qLive.piece(), q.packer).success()).as("positive control").isTrue();
        TenantContext.clear();
        suspect(qComp.shipment(), 5);

        ResponseEntity<Map> comp = fulfillApi(q, "/" + qComp.id() + "/complete", null);
        assertThat(comp.getStatusCode().value()).isEqualTo(409);
        assertThat(comp.getBody().get("code")).isEqualTo("WAYBILL_SUSPECTED_IN_BOSTA");
        assertThat(pieceStatus(q, qComp.piece())).isEqualTo("reserved");
        assertThat(orderStatus(qComp.id())).isNotEqualTo("packed");
        assertThat(fulfillApi(q, "/" + qLive.id() + "/complete", null).getStatusCode().is2xxSuccessful())
            .as("positive control").isTrue();
        assertThat(pieceStatus(q, qLive.piece())).isEqualTo("packed");
    }

    /**
     * An internal exchange replacement order ({@code internal:exchange:<AWB>}) named by an exchanges row, its forward leg a
     * 'created' Bosta type-30 EXCHANGE waybill (bare numeric tracking number), one unit and its piece on the shelf.
     */
    private Order exchangeOrder(Shop s, String number) {
        String tn = PackFixtures.nextTracking();
        UUID id = s.f.orderWith(number, "new", 0, "internal:exchange:" + tn);
        s.f.item(id, s.variant, 1);
        UUID shipment = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, raw) " +
            "VALUES (?, ?, 'bosta', ?, 'created', 'forward', '{\"type\":{\"code\":30,\"value\":\"EXCHANGE\"}}'::jsonb) RETURNING id",
            UUID.class, s.f.tenant, id, tn);
        jdbc.update("INSERT INTO exchanges (tenant_id, tracking_number, status, outbound_order_id, raw) " +
                    "VALUES (?, ?, 'mapped', ?, '{}'::jsonb)", s.f.tenant, tn, id);
        return new Order(id, number, tn, shipment, s.f.piece(s.variant, s.packer));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** One fresh 400 seen {@code minutesAgo} minutes ago (count 1), not confirmed. */
    private void suspect(UUID shipment, int minutesAgo) {
        jdbc.update("UPDATE shipments SET provider_not_found_at = LOCALTIMESTAMP - (? * INTERVAL '1 minute'), " +
            "last_not_found_at = LOCALTIMESTAMP - (? * INTERVAL '1 minute'), not_found_count = 1, " +
            "last_polled_at = now() - (? * INTERVAL '1 minute'), provider_deleted_at = NULL WHERE id = ?",
            minutesAgo, minutesAgo, minutesAgo, shipment);
    }

    private String pieceStatus(Shop s, String shortCode) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE short_code = ? AND tenant_id = ?", String.class,
            shortCode, s.f.tenant);
    }

    private String orderStatus(UUID order) {
        return jdbc.queryForObject("SELECT status::text FROM orders WHERE id = ?", String.class, order);
    }

    private int count(String sql, Object... args) { return jdbc.queryForObject(sql, Integer.class, args); }

    private UUID startSession(Shop s) {
        return UUID.fromString((String) pack(s, HttpMethod.POST, "", null).getBody().get("id"));
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> pack(Shop s, HttpMethod method, String path, Object body) {
        return rest.exchange("http://localhost:" + port + "/api/v1/pack-sessions" + path, method,
            new HttpEntity<>(body, headers(s)), Map.class);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> fulfillApi(Shop s, String path, Object body) {
        return rest.exchange("http://localhost:" + port + "/api/v1/fulfill" + path, HttpMethod.POST,
            new HttpEntity<>(body, headers(s)), Map.class);
    }

    private HttpHeaders headers(Shop s) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(s.token());
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }
}
